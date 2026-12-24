//! Safe Markdown-to-HTML renderer (see [`to_blocks`] for native widgets).
//! Escapes raw HTML, restricts links to `http`/`https`/`mailto`, and loads images only from `attachment:` URLs.
//!
//! Client hooks:
//! - `<img class="attachment" data-attachment="<id>" alt="…">` (populated with a `blob:` URL)
//! - `<input type="checkbox" data-task="<offset>">` (toggled via [`text::toggle_task`](crate::text::toggle_task))
//! - `<span class="tag" data-tag="<lowercased>">#Tag</span>`
//! - `<a class="memo-link" data-memo="<id>" href="#/memo/<id>">`
//! - `<span class="hl-*">` classes from [`Token`]
//! - `data-r="<from>:<to>"` (UTF-16 source range) and `data-lines="<l0>,<l1>,…"` on code blocks

use std::ops::Range;

use pulldown_cmark::{CodeBlockKind, CowStr, Event, HeadingLevel, Options, Parser, Tag, TagEnd, html};
use uuid::Uuid;

use crate::text::{ATTACHMENT_SCHEME, MEMO_SCHEME, find_tags};

pub mod blocks;
pub mod highlight;
pub use blocks::to_blocks;
pub use highlight::Token;

const SAFE_SCHEMES: [&str; 3] = ["http", "https", "mailto"];
const OPTIONS: Options = Options::ENABLE_TABLES.union(Options::ENABLE_STRIKETHROUGH).union(Options::ENABLE_TASKLISTS);
/// Quotes and lists nested deeper lose their frame and keep their text, so the result stays safe to recurse into.
const MAX_DEPTH: usize = 32;
/// About 0.2 s. See [`too_deep`].
const MAX_STEPS: usize = 100_000_000;

/// Maps UTF-8 byte indices in a Markdown document to UTF-16 code unit indices (for JS/Kotlin editors).
pub(crate) struct Utf16Map {
    offsets: Vec<usize>,
}

impl Utf16Map {
    pub(crate) fn new(body: &str) -> Self {
        let mut offsets = vec![0; body.len() + 1];
        let mut utf16 = 0;
        for (byte_idx, ch) in body.char_indices() {
            for slot in &mut offsets[byte_idx..byte_idx + ch.len_utf8()] {
                *slot = utf16;
            }
            utf16 += ch.len_utf16();
        }
        offsets[body.len()] = utf16;
        Self { offsets }
    }

    pub(crate) fn at(&self, byte_idx: usize) -> usize {
        self.offsets[byte_idx.min(self.offsets.len() - 1)]
    }

    /// The byte index of a UTF-16 offset.
    pub(crate) fn byte(&self, offset: usize) -> usize {
        self.offsets.partition_point(|&at| at < offset)
    }

    pub(crate) fn range(&self, range: &Range<usize>) -> (usize, usize) {
        (self.at(range.start), self.at(range.end))
    }

    pub(crate) fn block_range(&self, body: &str, range: &Range<usize>) -> (usize, usize) {
        let end = range.start + body[range.start..range.end].trim_end_matches(['\n', '\r']).len();
        (self.at(range.start), self.at(end))
    }
}

/// Whether parsing would take too long: the parser goes through all open quotes and lists for each line.
/// The longest run of characters that can open or continue them limits how many there are.
fn too_deep(body: &str) -> bool {
    let opens =
        |c: char| c.is_ascii_whitespace() || c.is_ascii_digit() || matches!(c, '>' | '-' | '+' | '*' | '.' | ')');
    let (mut lines, mut depth) = (0, 0);
    for line in body.split(['\n', '\r']) {
        lines += 1;
        depth = depth.max(line.len() - line.trim_start_matches(opens).len());
    }
    depth.saturating_mul(lines) > MAX_STEPS
}

/// The source text of `range` as one block, for what takes too long to show otherwise.
fn plain(body: &str, range: Range<usize>, utf16: &Utf16Map) -> CodeBuf {
    let mut buf = CodeBuf::new(None, true, utf16.range(&range));
    push_code_chunk(&mut buf.text, &mut buf.lines, &mut buf.at_line_start, &body[range.clone()], &range, utf16);
    buf
}

/// Strips CommonMark backtick delimiters and optional padding spaces from an inline code span range.
pub(crate) fn code_span_range(body: &str, range: Range<usize>) -> Range<usize> {
    let raw = &body[range.clone()];
    let ticks = raw.bytes().take_while(|&b| b == b'`').count();
    let mut start = range.start + ticks;
    let mut end = range.end.saturating_sub(ticks).max(start);
    if start < end && end <= body.len() {
        let inner = &body[start..end];
        if inner.len() >= 2 && inner.starts_with(' ') && inner.ends_with(' ') && inner.bytes().any(|b| b != b' ') {
            start += 1;
            end -= 1;
        }
        return start..end;
    }
    range
}

pub(crate) fn push_code_chunk(
    text: &mut String,
    lines: &mut Vec<usize>,
    at_line_start: &mut bool,
    chunk: &str,
    range: &Range<usize>,
    utf16: &Utf16Map,
) {
    let mut pos = 0;
    while pos < chunk.len() {
        if *at_line_start {
            lines.push(utf16.at(range.start + pos));
            *at_line_start = false;
        }
        match chunk[pos..].find('\n') {
            Some(nl) => {
                pos += nl + 1;
                *at_line_start = true;
            }
            None => break,
        }
    }
    text.push_str(chunk);
}

struct CodeBuf {
    language: Option<String>,
    html_block: bool,
    text: String,
    lines: Vec<usize>,
    at_line_start: bool,
    from: usize,
    to: usize,
}

impl CodeBuf {
    fn new(language: Option<String>, html_block: bool, (from, to): (usize, usize)) -> Self {
        Self { language, html_block, text: String::new(), lines: Vec::new(), at_line_start: true, from, to }
    }
}

pub fn to_html(body: &str) -> String {
    let utf16 = Utf16Map::new(body);
    let mut budget = highlight::BUDGET;
    if too_deep(body) {
        return code_html(&plain(body, 0..body.len(), &utf16), &mut budget);
    }
    let mut events: Vec<Event> = Vec::new();
    let mut links: Vec<bool> = Vec::new();
    let mut image: Option<(CowStr, String, usize, usize)> = None;
    let mut boundary = true;
    let mut code: Option<CodeBuf> = None;
    let mut depth = 0;
    for (event, range) in Parser::new_ext(body, OPTIONS).into_offset_iter() {
        if let Some(buf) = &mut code {
            match event {
                Event::Text(t) | Event::Html(t) => {
                    push_code_chunk(&mut buf.text, &mut buf.lines, &mut buf.at_line_start, &t, &range, &utf16);
                }
                Event::End(TagEnd::CodeBlock | TagEnd::HtmlBlock) => {
                    let buf = code.take().expect("inside a code block");
                    events.push(Event::Html(code_html(&buf, &mut budget).into()));
                }
                _ => {}
            }
            continue;
        }
        if let Some((_, alt, _, _)) = &mut image {
            match event {
                Event::Text(t) | Event::Code(t) => alt.push_str(&t),
                Event::End(TagEnd::Image) => {
                    let (url, alt, from, to) = image.take().expect("inside an image");
                    events.push(Event::InlineHtml(image_html(&url, &alt, from, to).into()));
                }
                _ => {}
            }
            continue;
        }
        let in_safe_link = links.iter().any(|&safe| safe);
        match event {
            Event::Start(Tag::Image { dest_url, .. }) => {
                let (from, to) = utf16.range(&range);
                image = Some((dest_url, String::new(), from, to));
            }
            Event::Start(Tag::Link { dest_url, .. }) => {
                let (from, to) = utf16.range(&range);
                let safe = is_safe_url(&dest_url);
                if let Some(id) = memo_link(&dest_url) {
                    events.push(Event::InlineHtml(
                        format!(r##"<a class="memo-link" data-memo="{id}" data-r="{from}:{to}" href="#/memo/{id}">"##)
                            .into(),
                    ));
                } else if safe {
                    let href = escape(&dest_url);
                    events.push(Event::InlineHtml(
                        format!(
                            r#"<a href="{href}" data-r="{from}:{to}" rel="noopener noreferrer nofollow" target="_blank">"#
                        )
                        .into(),
                    ));
                }
                links.push(safe || memo_link(&dest_url).is_some());
            }
            Event::End(TagEnd::Link) => {
                if links.pop() == Some(true) {
                    events.push(Event::InlineHtml("</a>".into()));
                }
            }
            Event::Start(Tag::CodeBlock(kind)) => {
                let language = match kind {
                    CodeBlockKind::Fenced(ref info) => {
                        let lang = language(info);
                        (!lang.is_empty()).then(|| lang.to_owned())
                    }
                    CodeBlockKind::Indented => None,
                };
                code = Some(CodeBuf::new(language, false, utf16.block_range(body, &range)));
            }
            Event::Start(Tag::HtmlBlock) => {
                code = Some(CodeBuf::new(None, true, utf16.block_range(body, &range)));
            }
            Event::Html(text) | Event::InlineHtml(text) => {
                if in_safe_link {
                    events.push(Event::Text(text));
                } else {
                    let (from, to) = utf16.range(&range);
                    events.push(Event::InlineHtml(
                        format!(r#"<span data-r="{from}:{to}">{}</span>"#, escape(&text)).into(),
                    ));
                }
            }
            // Treat single newlines as line breaks.
            Event::SoftBreak => {
                events.push(Event::HardBreak);
                boundary = true;
            }
            Event::TaskListMarker(checked) => {
                let checked = if checked { " checked" } else { "" };
                events.push(Event::InlineHtml(
                    format!(r#"<input type="checkbox" data-task="{}"{checked}>"#, range.start).into(),
                ));
                boundary = true;
            }
            Event::Text(text) if links.is_empty() => {
                push_text_with_tags(&mut events, body, &text, &range, &utf16, boundary);
                boundary = text.ends_with(|c: char| c.is_whitespace() || c == '(');
            }
            Event::Text(text) => {
                boundary = false;
                if in_safe_link {
                    events.push(Event::Text(text));
                } else {
                    let (from, to) = utf16.range(&range);
                    events.push(Event::InlineHtml(
                        format!(r#"<span data-r="{from}:{to}">{}</span>"#, escape(&text)).into(),
                    ));
                }
            }
            Event::Code(text) => {
                boundary = false;
                if in_safe_link {
                    events.push(Event::Code(text));
                } else {
                    let inner = code_span_range(body, range);
                    let (from, to) = utf16.range(&inner);
                    events.push(Event::InlineHtml(
                        format!(r#"<code data-r="{from}:{to}">{}</code>"#, escape(&text)).into(),
                    ));
                }
            }
            Event::Start(Tag::Paragraph) => {
                boundary = true;
                let (from, to) = utf16.block_range(body, &range);
                events.push(Event::Html(format!(r#"<p data-r="{from}:{to}">"#).into()));
            }
            Event::End(TagEnd::Paragraph) => events.push(Event::Html("</p>\n".into())),
            Event::Start(Tag::Heading { level, .. }) => {
                boundary = true;
                let (from, to) = utf16.block_range(body, &range);
                let n = heading_num(level);
                events.push(Event::Html(format!(r#"<h{n} data-r="{from}:{to}">"#).into()));
            }
            Event::End(TagEnd::Heading(level)) => {
                let n = heading_num(level);
                events.push(Event::Html(format!("</h{n}>\n").into()));
            }
            Event::Start(Tag::BlockQuote(_) | Tag::List(_)) if depth >= MAX_DEPTH => {
                boundary = true;
                depth += 1;
            }
            Event::End(TagEnd::BlockQuote(_) | TagEnd::List(_)) if depth > MAX_DEPTH => depth -= 1,
            Event::Start(Tag::Item) if depth > MAX_DEPTH => boundary = true,
            Event::End(TagEnd::Item) if depth > MAX_DEPTH => {
                if !matches!(events.last(), Some(Event::HardBreak)) {
                    events.push(Event::HardBreak);
                }
            }
            Event::Start(Tag::List(_)) => {
                depth += 1;
                events.push(event);
            }
            Event::End(TagEnd::List(_)) => {
                depth -= 1;
                events.push(event);
            }
            Event::Start(Tag::BlockQuote(_)) => {
                boundary = true;
                depth += 1;
                let (from, to) = utf16.block_range(body, &range);
                events.push(Event::Html(format!(r#"<blockquote data-r="{from}:{to}">"#).into()));
            }
            Event::End(TagEnd::BlockQuote(_)) => {
                depth -= 1;
                events.push(Event::Html("</blockquote>\n".into()));
            }
            Event::Start(Tag::Item) => {
                boundary = true;
                let (from, to) = utf16.block_range(body, &range);
                events.push(Event::Html(format!(r#"<li data-r="{from}:{to}">"#).into()));
            }
            Event::End(TagEnd::Item) => events.push(Event::Html("</li>\n".into())),
            Event::Start(Tag::TableCell) => {
                boundary = true;
                events.push(event);
            }
            Event::Rule => {
                let (from, to) = utf16.block_range(body, &range);
                events.push(Event::Html(format!(r#"<hr data-r="{from}:{to}" />"#).into()));
            }
            _ => events.push(event),
        }
    }
    let mut out = String::with_capacity(body.len() * 2);
    html::push_html(&mut out, events.into_iter());
    out
}

fn heading_num(level: HeadingLevel) -> u8 {
    match level {
        HeadingLevel::H1 => 1,
        HeadingLevel::H2 => 2,
        HeadingLevel::H3 => 3,
        HeadingLevel::H4 => 4,
        HeadingLevel::H5 => 5,
        HeadingLevel::H6 => 6,
    }
}

fn push_text_with_tags<'a>(
    events: &mut Vec<Event<'a>>,
    body: &str,
    text: &str,
    range: &Range<usize>,
    utf16: &Utf16Map,
    boundary: bool,
) {
    let exact = body.get(range.clone()) == Some(text);
    let mut last = 0;
    for tag in find_tags(text, boundary) {
        if tag.start > last {
            let slice = &text[last..tag.start];
            let (from, to) = if exact {
                (utf16.at(range.start + last), utf16.at(range.start + tag.start))
            } else {
                utf16.range(range)
            };
            events.push(Event::InlineHtml(format!(r#"<span data-r="{from}:{to}">{}</span>"#, escape(slice)).into()));
        }
        let name = &text[tag.start + 1..tag.end];
        let (from, to) = if exact {
            (utf16.at(range.start + tag.start), utf16.at(range.start + tag.end))
        } else {
            utf16.range(range)
        };
        let html = format!(
            r#"<span class="tag" data-tag="{}" data-r="{from}:{to}">#{}</span>"#,
            escape(&name.to_lowercase()),
            escape(name)
        );
        events.push(Event::InlineHtml(html.into()));
        last = tag.end;
    }
    if last < text.len() {
        let slice = &text[last..];
        let (from, to) =
            if exact { (utf16.at(range.start + last), utf16.at(range.start + text.len())) } else { utf16.range(range) };
        events.push(Event::InlineHtml(format!(r#"<span data-r="{from}:{to}">{}</span>"#, escape(slice)).into()));
    }
}

fn language(info: &str) -> &str {
    info.split_whitespace().next().unwrap_or("")
}

fn memo_link(url: &str) -> Option<Uuid> {
    url.strip_prefix(MEMO_SCHEME).and_then(|id| Uuid::try_parse(id).ok())
}

fn code_html(buf: &CodeBuf, budget: &mut usize) -> String {
    let lines: String = buf.lines.iter().map(usize::to_string).collect::<Vec<_>>().join(",");
    if buf.html_block {
        return format!(
            r#"<pre class="html" data-r="{}:{}" data-lines="{lines}">{}</pre>"#,
            buf.from,
            buf.to,
            escape(&buf.text)
        );
    }
    let mut out = format!(r#"<pre data-r="{}:{}" data-lines="{lines}"><code"#, buf.from, buf.to);
    if let Some(language) = &buf.language {
        out.push_str(&format!(r#" class="language-{}""#, escape(language)));
    }
    out.push('>');
    match buf.language.as_deref().and_then(|lang| highlight::highlight(&buf.text, lang, budget)) {
        Some(runs) => {
            for (token, text) in runs {
                match token {
                    Some(token) => out.push_str(&format!(r#"<span class="{}">{}</span>"#, token.class(), escape(text))),
                    None => out.push_str(&escape(text)),
                }
            }
        }
        None => out.push_str(&escape(&buf.text)),
    }
    out.push_str("</code></pre>\n");
    out
}

fn image_html(url: &str, alt: &str, from: usize, to: usize) -> String {
    let alt_attr = escape(alt);
    if let Some(id) = url.strip_prefix(ATTACHMENT_SCHEME).and_then(|id| Uuid::try_parse(id).ok()) {
        return format!(r#"<img class="attachment" data-attachment="{id}" data-r="{from}:{to}" alt="{alt_attr}">"#);
    }
    let label = if alt.is_empty() { escape(url) } else { alt_attr };
    if is_safe_url(url) {
        let href = escape(url);
        format!(
            r#"<a class="remote-image" href="{href}" data-r="{from}:{to}" rel="noopener noreferrer nofollow" target="_blank">{label}</a>"#
        )
    } else {
        format!(r#"<span data-r="{from}:{to}">{label}</span>"#)
    }
}

fn is_safe_url(url: &str) -> bool {
    if url.chars().any(|c| c.is_control() || c.is_whitespace()) {
        return false;
    }
    match url.split_once(':') {
        Some((scheme, _)) => SAFE_SCHEMES.iter().any(|s| s.eq_ignore_ascii_case(scheme)),
        None => false,
    }
}

fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            c => out.push(c),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::text::toggle_task;

    #[test]
    fn raw_html_is_shown_as_text() {
        let html = to_html("<script>alert(1)</script>\n\nhi <b onclick=x>there</b>");
        assert!(!html.contains("<script") && !html.contains("<b "), "{html}");
        assert!(html.contains("&lt;script&gt;") && html.contains("&lt;b onclick=x&gt;"), "{html}");
    }

    #[test]
    fn only_safe_links_are_kept() {
        let html =
            to_html("[a](javascript:alert(1)) [b](https://example.org/?q=\"x\") [c](/relative) <mailto:me@x.org>");
        assert!(!html.contains("javascript"), "{html}");
        assert!(
            html.contains(
                r#"<a href="https://example.org/?q=&quot;x&quot;" data-r="25:56" rel="noopener noreferrer nofollow" target="_blank">b</a>"#
            ),
            "{html}"
        );
        assert!(!html.contains("/relative"), "{html}");
        assert!(html.contains(r#"href="mailto:me@x.org""#), "{html}");
    }

    #[test]
    fn images_load_only_from_attachments() {
        let id = "0192f3c4-7a1b-7c2d-9e8f-0a1b2c3d4e5f";
        let html = to_html(&format!(
            "![a \"cat\"](attachment:{id}) ![tracker](https://evil.example/p.gif) ![x](data:image/png;base64,AA)"
        ));
        assert!(
            html.contains(&format!(
                r#"<img class="attachment" data-attachment="{id}" data-r="0:59" alt="a &quot;cat&quot;">"#
            )),
            "{html}"
        );
        assert!(html.contains(r#"<a class="remote-image" href="https://evil.example/p.gif""#), "{html}");
        assert!(!html.contains("<img src") && !html.contains("data:image"), "{html}");
    }

    #[test]
    fn memo_links_and_code() {
        let id = "0192f3c4-7a1b-7c2d-9e8f-0a1b2c3d4e5f";
        let body = format!(
            "[Groceries](memo:{id}) [bad](memo:nope)\n\n```rust title\nlet s = \"<b>\";\n```\n\n```\nplain <i>\n```"
        );
        let html = to_html(&body);
        assert!(
            html.contains(&format!(
                r##"<a class="memo-link" data-memo="{id}" data-r="0:54" href="#/memo/{id}">Groceries</a>"##
            )),
            "{html}"
        );
        assert!(!html.contains("memo:nope"), "{html}");
        assert!(html.contains(r#"<code class="language-rust"><span class="hl-keyword">let</span>"#), "{html}");
        assert!(html.contains(r#"<span class="hl-string">&quot;&lt;b&gt;&quot;</span>"#), "{html}");
        assert!(html.contains("<code>plain &lt;i&gt;\n</code></pre>"), "{html}");
        let let_line = body.find("let s").unwrap();
        let plain_line = body.find("plain").unwrap();
        assert!(html.contains(&format!(r#"data-lines="{let_line}""#)), "{html}");
        assert!(html.contains(&format!(r#"data-lines="{plain_line}""#)), "{html}");
        let unknown = to_html("```nosuchlang\n<x>\n```");
        assert!(unknown.contains("<code class=\"language-nosuchlang\">&lt;x&gt;\n</code></pre>"), "{unknown}");
    }

    #[test]
    fn tasks_tags_and_line_breaks() {
        let body = "- [ ] milk #shopping\n- [x] eggs\n\nline one\nline two `#notag`";
        let html = to_html(body);
        let first = body.find("[ ]").unwrap();
        let second = body.find("[x]").unwrap();
        assert!(html.contains(&format!(r#"<input type="checkbox" data-task="{first}">"#)), "{html}");
        assert!(html.contains(&format!(r#"<input type="checkbox" data-task="{second}" checked>"#)), "{html}");
        assert!(html.contains(r#"<span class="tag" data-tag="shopping" data-r="11:20">#shopping</span>"#), "{html}");
        assert!(html.contains(r#"<span data-r="33:41">line one</span><br />"#), "{html}");
        assert!(html.contains(r#"<code data-r="52:58">#notag</code>"#), "{html}");
        let toggled = toggle_task(body, first).unwrap();
        assert!(toggled.starts_with("- [x] milk"));
        assert_eq!(toggle_task(&toggled, second).unwrap().matches("[ ]").count(), 1);
        assert_eq!(toggle_task(body, 0), None);
    }

    #[test]
    fn deep_nesting_is_flattened() {
        let html = to_html(&format!("{}deep\n\nafter", ">".repeat(5_000)));
        assert_eq!(html.matches("<blockquote").count(), MAX_DEPTH);
        assert_eq!(html.matches("</blockquote>").count(), MAX_DEPTH);
        assert!(html.contains(">deep</span>") && html.contains(">after</span>"), "{html}");

        let html = to_html(&format!("{}one\n{}2. two\n\nafter", "1. ".repeat(40), "   ".repeat(39)));
        for tag in ["<ol>", "</ol>", "<li", "</li>"] {
            assert_eq!(html.matches(tag).count(), MAX_DEPTH, "{tag} in {html}");
        }
        assert!(html.contains(">one</span><br />\n<span"), "{html}");
        assert!(html.contains(">two</span><br />\n</li>"), "{html}");
    }

    #[test]
    fn text_that_takes_too_long_to_parse_is_shown_as_it_is() {
        let html = to_html(&("> ".repeat(100_000) + &"<b>\n=\n".repeat(50_000)));
        assert!(html.starts_with(r#"<pre class="html" data-r="0:500000" data-lines="0,200004,200006,"#));
        assert!(html.ends_with("&lt;b&gt;\n=\n</pre>"), "{}", &html[html.len() - 100..]);
    }

    #[test]
    fn source_offsets_use_utf16_for_unicode() {
        // 🎉 is 4 UTF-8 bytes and 2 UTF-16 code units.
        let body = "# 🎉 **hi**\n\n```\nα\nβ\n```";
        let html = to_html(body);
        let hi_utf16 = body[..body.find("hi").unwrap()].encode_utf16().count();
        assert!(html.contains(&format!(r#"<span data-r="{hi_utf16}:{}">hi</span>"#, hi_utf16 + 2)), "{html}");
        let alpha = body[..body.find('α').unwrap()].encode_utf16().count();
        let beta = body[..body.find('β').unwrap()].encode_utf16().count();
        assert!(html.contains(&format!(r#"data-lines="{alpha},{beta}""#)), "{html}");
    }
}
