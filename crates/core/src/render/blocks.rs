//! Markdown-to-block-tree renderer for native widgets (same sanitization rules as [`to_html`](super::to_html)).
//! Links to other memos keep `memo:<id>` in [`Style::link`].
//! `from`/`to` fields and `Block::Code::lines` are UTF-16 code unit offsets into the Markdown body.

use std::ops::Range;

use pulldown_cmark::{CodeBlockKind, Event, HeadingLevel, Parser, Tag, TagEnd};
use serde::Serialize;
use uuid::Uuid;

use super::{
    OPTIONS, Token, Utf16Map, code_span_range, highlight::highlight, is_safe_url, language, memo_link, push_code_chunk,
};
use crate::text::{ATTACHMENT_SCHEME, find_tags};

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Block {
    Paragraph {
        content: Vec<Inline>,
        from: usize,
        to: usize,
    },
    Heading {
        level: u8,
        content: Vec<Inline>,
        from: usize,
        to: usize,
    },
    Quote {
        blocks: Vec<Block>,
        from: usize,
        to: usize,
    },
    /// Ordered list starting index.
    List {
        start: Option<u64>,
        items: Vec<ListItem>,
        from: usize,
        to: usize,
    },
    /// Code or raw HTML block; `spans` holds highlighted tokens if language is recognized.
    Code {
        text: String,
        #[serde(skip_serializing_if = "Vec::is_empty")]
        spans: Vec<CodeSpan>,
        #[serde(skip_serializing_if = "Vec::is_empty")]
        lines: Vec<usize>,
        from: usize,
        to: usize,
    },
    Table {
        head: Vec<Vec<Inline>>,
        rows: Vec<Vec<Vec<Inline>>>,
        from: usize,
        to: usize,
    },
    Rule {
        from: usize,
        to: usize,
    },
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct CodeSpan {
    pub text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub token: Option<Token>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct ListItem {
    pub task: Option<Task>,
    pub blocks: Vec<Block>,
}

/// A task box. `offset` goes to [`text::toggle_task`](crate::text::toggle_task).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct Task {
    pub checked: bool,
    pub offset: usize,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Inline {
    Text {
        text: String,
        #[serde(flatten)]
        style: Style,
        from: usize,
        to: usize,
    },
    /// `#Name` as written and its lowercased filter key.
    Tag {
        name: String,
        tag: String,
        from: usize,
        to: usize,
    },
    Break {
        from: usize,
        to: usize,
    },
    Image {
        attachment: Uuid,
        alt: String,
        from: usize,
        to: usize,
    },
}

impl Inline {
    fn span(&self) -> (usize, usize) {
        match *self {
            Inline::Text { from, to, .. }
            | Inline::Tag { from, to, .. }
            | Inline::Break { from, to }
            | Inline::Image { from, to, .. } => (from, to),
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize)]
pub struct Style {
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub bold: bool,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub italic: bool,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub strike: bool,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub code: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub link: Option<String>,
}

pub fn to_blocks(body: &str) -> Vec<Block> {
    let utf16 = Utf16Map::new(body);
    let mut b = Builder { stack: vec![Frame::Blocks { blocks: Vec::new(), from: 0, to: 0 }], ..Builder::default() };
    for (event, range) in Parser::new_ext(body, OPTIONS).into_offset_iter() {
        if let Some((_, alt, _, _)) = &mut b.image {
            match event {
                Event::Text(t) | Event::Code(t) => alt.push_str(&t),
                Event::End(TagEnd::Image) => {
                    let (url, alt, from, to) = b.image.take().expect("inside an image");
                    b.image(&url, alt, from, to);
                }
                _ => {}
            }
            continue;
        }
        match event {
            Event::Start(tag) => b.start(tag, body, &range, &utf16),
            Event::End(tag) => b.end(tag),
            Event::Text(text) if b.in_code => b.code_text(&text, &range, &utf16),
            Event::Text(text) if b.links.is_empty() => {
                b.text_with_tags(body, &text, &range, &utf16);
                b.boundary = text.ends_with(|c: char| c.is_whitespace() || c == '(');
            }
            Event::Text(text) => {
                b.boundary = false;
                let (from, to) = b.link_range().unwrap_or_else(|| utf16.range(&range));
                b.text(&text, b.style(), from, to);
            }
            Event::Code(text) => {
                b.boundary = false;
                let (from, to) = b.link_range().unwrap_or_else(|| {
                    let inner = code_span_range(body, range);
                    utf16.range(&inner)
                });
                b.text(&text, Style { code: true, ..b.style() }, from, to);
            }
            Event::Html(text) if b.in_code => b.code_text(&text, &range, &utf16),
            Event::Html(text) | Event::InlineHtml(text) => {
                let (from, to) = b.link_range().unwrap_or_else(|| utf16.range(&range));
                b.text(&text, b.style(), from, to);
            }
            Event::SoftBreak | Event::HardBreak => {
                let (from, to) = utf16.range(&range);
                b.inline(Inline::Break { from, to });
                b.boundary = true;
            }
            Event::TaskListMarker(checked) => {
                if let Some(Frame::Item(item)) = b.stack.last_mut() {
                    item.task = Some(Task { checked, offset: range.start });
                }
                b.boundary = true;
            }
            Event::Rule => {
                let (from, to) = utf16.block_range(body, &range);
                b.block(Block::Rule { from, to });
            }
            _ => {}
        }
    }
    b.finish()
}

#[derive(Debug)]
enum Frame {
    /// The document, or a quote.
    Blocks {
        blocks: Vec<Block>,
        from: usize,
        to: usize,
    },
    List {
        start: Option<u64>,
        items: Vec<ListItem>,
        from: usize,
        to: usize,
    },
    /// `inlines` holds the text of a tight list item until a block or the end flushes it.
    Item(ItemFrame),
    Inlines {
        heading: Option<u8>,
        content: Vec<Inline>,
        from: usize,
        to: usize,
    },
    Code {
        text: String,
        language: Option<String>,
        lines: Vec<usize>,
        at_line_start: bool,
        from: usize,
        to: usize,
    },
    Table {
        head: Vec<Vec<Inline>>,
        rows: Vec<Vec<Vec<Inline>>>,
        from: usize,
        to: usize,
    },
    Row(Vec<Vec<Inline>>),
    Cell(Vec<Inline>),
}

#[derive(Debug, Default)]
struct ItemFrame {
    task: Option<Task>,
    blocks: Vec<Block>,
    inlines: Vec<Inline>,
}

#[derive(Debug, Default)]
struct Builder {
    stack: Vec<Frame>,
    bold: usize,
    italic: usize,
    strike: usize,
    /// Open links: `(url, from, to)` for each safe one; unsafe ones keep only their text.
    links: Vec<Option<(String, usize, usize)>>,
    image: Option<(String, String, usize, usize)>,
    in_code: bool,
    in_head: bool,
    boundary: bool,
}

impl Builder {
    fn link_range(&self) -> Option<(usize, usize)> {
        self.links.iter().rev().find_map(|l| l.as_ref().map(|&(_, from, to)| (from, to)))
    }

    fn style(&self) -> Style {
        Style {
            bold: self.bold > 0,
            italic: self.italic > 0,
            strike: self.strike > 0,
            code: false,
            link: self.links.iter().rev().find_map(|l| l.as_ref().map(|(url, _, _)| url.clone())),
        }
    }

    fn start(&mut self, tag: Tag, body: &str, range: &Range<usize>, utf16: &Utf16Map) {
        if matches!(tag, Tag::Paragraph | Tag::Item | Tag::Heading { .. } | Tag::TableCell | Tag::BlockQuote(_)) {
            self.boundary = true;
        }
        let (from, to) = match &tag {
            Tag::Link { .. } | Tag::Image { .. } => utf16.range(range),
            _ => utf16.block_range(body, range),
        };
        match tag {
            Tag::Paragraph => self.stack.push(Frame::Inlines { heading: None, content: Vec::new(), from, to }),
            Tag::Heading { level, .. } => {
                self.stack.push(Frame::Inlines { heading: Some(heading_level(level)), content: Vec::new(), from, to })
            }
            Tag::BlockQuote(_) => self.stack.push(Frame::Blocks { blocks: Vec::new(), from, to }),
            Tag::CodeBlock(kind) => {
                self.in_code = true;
                let language = match kind {
                    CodeBlockKind::Fenced(info) => Some(language(&info).to_owned()).filter(|l| !l.is_empty()),
                    CodeBlockKind::Indented => None,
                };
                self.stack.push(Frame::Code {
                    text: String::new(),
                    language,
                    lines: Vec::new(),
                    at_line_start: true,
                    from,
                    to,
                });
            }
            Tag::HtmlBlock => {
                self.in_code = true;
                self.stack.push(Frame::Code {
                    text: String::new(),
                    language: None,
                    lines: Vec::new(),
                    at_line_start: true,
                    from,
                    to,
                });
            }
            Tag::List(start) => self.stack.push(Frame::List { start, items: Vec::new(), from, to }),
            Tag::Item => self.stack.push(Frame::Item(ItemFrame::default())),
            Tag::Table(_) => self.stack.push(Frame::Table { head: Vec::new(), rows: Vec::new(), from, to }),
            Tag::TableHead => {
                self.in_head = true;
                self.stack.push(Frame::Row(Vec::new()));
            }
            Tag::TableRow => self.stack.push(Frame::Row(Vec::new())),
            Tag::TableCell => self.stack.push(Frame::Cell(Vec::new())),
            Tag::Emphasis => self.italic += 1,
            Tag::Strong => self.bold += 1,
            Tag::Strikethrough => self.strike += 1,
            Tag::Link { dest_url, .. } => {
                let url = dest_url.into_string();
                self.links.push((is_safe_url(&url) || memo_link(&url).is_some()).then_some((url, from, to)));
            }
            Tag::Image { dest_url, .. } => self.image = Some((dest_url.into_string(), String::new(), from, to)),
            _ => {}
        }
    }

    fn end(&mut self, tag: TagEnd) {
        match tag {
            TagEnd::Paragraph | TagEnd::Heading(_) => {
                if let Some(Frame::Inlines { heading, content, from, to }) = self.stack.pop() {
                    self.block(match heading {
                        Some(level) => Block::Heading { level, content, from, to },
                        None => Block::Paragraph { content, from, to },
                    });
                }
            }
            TagEnd::BlockQuote(_) => {
                if let Some(Frame::Blocks { blocks, from, to }) = self.stack.pop() {
                    self.block(Block::Quote { blocks, from, to });
                }
            }
            TagEnd::CodeBlock | TagEnd::HtmlBlock => {
                self.in_code = false;
                if let Some(Frame::Code { mut text, language, lines, from, to, .. }) = self.stack.pop() {
                    if text.ends_with('\n') {
                        text.pop();
                    }
                    let spans = language
                        .and_then(|l| highlight(&text, &l))
                        .map(|runs| {
                            runs.into_iter().map(|(token, text)| CodeSpan { text: text.to_owned(), token }).collect()
                        })
                        .unwrap_or_default();
                    self.block(Block::Code { text, spans, lines, from, to });
                }
            }
            TagEnd::List(_) => {
                if let Some(Frame::List { start, items, from, to }) = self.stack.pop() {
                    self.block(Block::List { start, items, from, to });
                }
            }
            TagEnd::Item => {
                if let Some(Frame::Item(mut item)) = self.stack.pop() {
                    flush_item(&mut item);
                    if let Some(Frame::List { items, .. }) = self.stack.last_mut() {
                        items.push(ListItem { task: item.task, blocks: item.blocks });
                    }
                }
            }
            TagEnd::TableHead => {
                self.in_head = false;
                if let Some(Frame::Row(cells)) = self.stack.pop()
                    && let Some(Frame::Table { head, .. }) = self.stack.last_mut()
                {
                    *head = cells;
                }
            }
            TagEnd::TableRow => {
                if let Some(Frame::Row(cells)) = self.stack.pop()
                    && let Some(Frame::Table { rows, .. }) = self.stack.last_mut()
                {
                    rows.push(cells);
                }
            }
            TagEnd::TableCell => {
                if let Some(Frame::Cell(content)) = self.stack.pop()
                    && let Some(Frame::Row(cells)) = self.stack.last_mut()
                {
                    cells.push(content);
                }
            }
            TagEnd::Table => {
                if let Some(Frame::Table { head, rows, from, to }) = self.stack.pop() {
                    self.block(Block::Table { head, rows, from, to });
                }
            }
            TagEnd::Emphasis => self.italic = self.italic.saturating_sub(1),
            TagEnd::Strong => self.bold = self.bold.saturating_sub(1),
            TagEnd::Strikethrough => self.strike = self.strike.saturating_sub(1),
            TagEnd::Link => {
                self.links.pop();
            }
            _ => {}
        }
    }

    fn block(&mut self, block: Block) {
        match self.stack.last_mut() {
            Some(Frame::Blocks { blocks, .. }) => blocks.push(block),
            Some(Frame::Item(item)) => {
                flush_item(item);
                item.blocks.push(block);
            }
            _ => {}
        }
    }

    fn inline(&mut self, inline: Inline) {
        let content = match self.stack.last_mut() {
            Some(Frame::Inlines { content, .. } | Frame::Cell(content)) => content,
            Some(Frame::Item(item)) => &mut item.inlines,
            _ => return,
        };
        if let (
            Some(Inline::Text { text, style, from, to }),
            Inline::Text { text: more, style: next, from: next_from, to: next_to },
        ) = (content.last_mut(), &inline)
            && style == next
            && *to == *next_from
            && (*to - *from) == text.encode_utf16().count()
            && (*next_to - *next_from) == more.encode_utf16().count()
        {
            text.push_str(more);
            *to = *next_to;
            return;
        }
        content.push(inline);
    }

    fn text(&mut self, text: &str, style: Style, from: usize, to: usize) {
        if !text.is_empty() {
            self.inline(Inline::Text { text: text.into(), style, from, to });
        }
    }

    fn code_text(&mut self, chunk: &str, range: &Range<usize>, utf16: &Utf16Map) {
        if let Some(Frame::Code { text, lines, at_line_start, .. }) = self.stack.last_mut() {
            push_code_chunk(text, lines, at_line_start, chunk, range, utf16);
        }
    }

    fn text_with_tags(&mut self, body: &str, text: &str, range: &Range<usize>, utf16: &Utf16Map) {
        let style = self.style();
        let exact = body.get(range.clone()) == Some(text);
        let mut last = 0;
        for tag in find_tags(text, self.boundary) {
            if tag.start > last {
                let (from, to) = if exact {
                    (utf16.at(range.start + last), utf16.at(range.start + tag.start))
                } else {
                    utf16.range(range)
                };
                self.text(&text[last..tag.start], style.clone(), from, to);
            }
            let name = &text[tag.start + 1..tag.end];
            let (from, to) = if exact {
                (utf16.at(range.start + tag.start), utf16.at(range.start + tag.end))
            } else {
                utf16.range(range)
            };
            self.inline(Inline::Tag { name: name.into(), tag: name.to_lowercase(), from, to });
            last = tag.end;
        }
        if last < text.len() {
            let (from, to) = if exact {
                (utf16.at(range.start + last), utf16.at(range.start + text.len()))
            } else {
                utf16.range(range)
            };
            self.text(&text[last..], style, from, to);
        }
    }

    fn image(&mut self, url: &str, alt: String, from: usize, to: usize) {
        if let Some(id) = url.strip_prefix(ATTACHMENT_SCHEME).and_then(|id| Uuid::try_parse(id).ok()) {
            return self.inline(Inline::Image { attachment: id, alt, from, to });
        }
        let label = if alt.is_empty() { url.to_owned() } else { alt };
        let link = is_safe_url(url).then(|| url.to_owned());
        self.text(&label, Style { link, ..self.style() }, from, to);
    }

    fn finish(mut self) -> Vec<Block> {
        match self.stack.swap_remove(0) {
            Frame::Blocks { blocks, .. } => blocks,
            _ => Vec::new(),
        }
    }
}

fn flush_item(item: &mut ItemFrame) {
    if !item.inlines.is_empty() {
        let content = std::mem::take(&mut item.inlines);
        let from = content.first().map_or(0, |i| i.span().0);
        let to = content.last().map_or(from, |i| i.span().1);
        item.blocks.push(Block::Paragraph { content, from, to });
    }
}

fn heading_level(level: HeadingLevel) -> u8 {
    match level {
        HeadingLevel::H1 => 1,
        HeadingLevel::H2 => 2,
        HeadingLevel::H3 => 3,
        HeadingLevel::H4 => 4,
        HeadingLevel::H5 => 5,
        HeadingLevel::H6 => 6,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text(text: &str, from: usize, to: usize) -> Inline {
        Inline::Text { text: text.into(), style: Style::default(), from, to }
    }

    fn styled(text: &str, style: Style, from: usize, to: usize) -> Inline {
        Inline::Text { text: text.into(), style, from, to }
    }

    fn paragraph(content: Vec<Inline>, from: usize, to: usize) -> Block {
        Block::Paragraph { content, from, to }
    }

    #[test]
    fn raw_html_is_text() {
        let body = "<script>alert(1)</script>\n\nhi <b onclick=x>there</b>";
        assert_eq!(
            to_blocks(body),
            vec![
                Block::Code {
                    text: "<script>alert(1)</script>".into(),
                    spans: vec![],
                    lines: vec![0],
                    from: 0,
                    to: 25,
                },
                paragraph(vec![text("hi <b onclick=x>there</b>", 27, 52)], 27, 52),
            ]
        );
    }

    #[test]
    fn only_safe_links_are_kept() {
        let body = "[a](javascript:alert(1)) [**b**](https://example.org) [c](/relative) <mailto:me@x.org>";
        let link = |url: &str| Style { link: Some(url.into()), ..Style::default() };
        assert_eq!(
            to_blocks(body),
            vec![paragraph(
                vec![
                    text("a", 1, 2),
                    text(" ", 24, 25),
                    styled("b", Style { bold: true, ..link("https://example.org") }, 25, 53),
                    text(" ", 53, 54),
                    text("c", 55, 56),
                    text(" ", 68, 69),
                    styled("mailto:me@x.org", link("mailto:me@x.org"), 69, 86),
                ],
                0,
                86,
            )]
        );
    }

    #[test]
    fn images_come_only_from_attachments() {
        let id: Uuid = "0192f3c4-7a1b-7c2d-9e8f-0a1b2c3d4e5f".parse().unwrap();
        let body = format!(
            "![a `cat`](attachment:{id}) ![tracker](https://evil.example/p.gif) ![x](data:image/png;base64,AA)"
        );
        let blocks = to_blocks(&body);
        assert_eq!(
            blocks,
            vec![paragraph(
                vec![
                    Inline::Image { attachment: id, alt: "a cat".into(), from: 0, to: 59 },
                    text(" ", 59, 60),
                    styled(
                        "tracker",
                        Style { link: Some("https://evil.example/p.gif".into()), ..Style::default() },
                        60,
                        98
                    ),
                    text(" ", 98, 99),
                    text("x", 99, 129),
                ],
                0,
                129,
            )]
        );
    }

    #[test]
    fn tasks_tags_breaks_and_lists() {
        let body = "- [ ] milk #Shopping\n- [x] eggs\n  1. nested\n\nline one\nline two `#notag`";
        let first = body.find("[ ]").unwrap();
        let second = body.find("[x]").unwrap();
        assert_eq!(
            to_blocks(body),
            vec![
                Block::List {
                    start: None,
                    items: vec![
                        ListItem {
                            task: Some(Task { checked: false, offset: first }),
                            blocks: vec![paragraph(
                                vec![
                                    text("milk ", 6, 11),
                                    Inline::Tag { name: "Shopping".into(), tag: "shopping".into(), from: 11, to: 20 },
                                ],
                                6,
                                20,
                            )],
                        },
                        ListItem {
                            task: Some(Task { checked: true, offset: second }),
                            blocks: vec![
                                paragraph(vec![text("eggs", 27, 31)], 27, 31),
                                Block::List {
                                    start: Some(1),
                                    items: vec![ListItem {
                                        task: None,
                                        blocks: vec![paragraph(vec![text("nested", 37, 43)], 37, 43)],
                                    }],
                                    from: 34,
                                    to: 43,
                                },
                            ],
                        },
                    ],
                    from: 0,
                    to: 43,
                },
                paragraph(
                    vec![
                        text("line one", 45, 53),
                        Inline::Break { from: 53, to: 54 },
                        text("line two ", 54, 63),
                        styled("#notag", Style { code: true, ..Style::default() }, 64, 70),
                    ],
                    45,
                    71,
                ),
            ]
        );
    }

    #[test]
    fn headings_quotes_code_and_tables() {
        let body = "# Title *x*\n\n> quoted\n> # inner\n\n```\nfn main() {}\n```\n\n| a | b |\n|---|---|\n| 1 | ~~2~~ |\n\n---";
        assert_eq!(
            to_blocks(body),
            vec![
                Block::Heading {
                    level: 1,
                    content: vec![text("Title ", 2, 8), styled("x", Style { italic: true, ..Style::default() }, 9, 10)],
                    from: 0,
                    to: 11,
                },
                Block::Quote {
                    blocks: vec![
                        paragraph(vec![text("quoted", 15, 21)], 15, 21),
                        Block::Heading { level: 1, content: vec![text("inner", 26, 31)], from: 24, to: 31 },
                    ],
                    from: 13,
                    to: 31,
                },
                Block::Code { text: "fn main() {}".into(), spans: vec![], lines: vec![37], from: 33, to: 53 },
                Block::Table {
                    head: vec![vec![text("a", 57, 58)], vec![text("b", 61, 62)]],
                    rows: vec![vec![
                        vec![text("1", 77, 78)],
                        vec![styled("2", Style { strike: true, ..Style::default() }, 83, 84)],
                    ]],
                    from: 55,
                    to: 88,
                },
                Block::Rule { from: 90, to: 93 },
            ]
        );
    }

    #[test]
    fn memo_links_and_highlighted_code() {
        let id = "0192f3c4-7a1b-7c2d-9e8f-0a1b2c3d4e5f";
        let body = format!("[Groceries](memo:{id})\n\n```py\nx = 1\n```");
        let blocks = to_blocks(&body);
        assert_eq!(
            blocks[0],
            paragraph(
                vec![styled("Groceries", Style { link: Some(format!("memo:{id}")), ..Style::default() }, 0, 54)],
                0,
                54,
            )
        );
        let Block::Code { text, spans, lines, .. } = &blocks[1] else { panic!("{blocks:?}") };
        assert_eq!(text, "x = 1");
        assert_eq!(lines, &[body.find("x = 1").unwrap()]);
        assert_eq!(spans.iter().map(|s| s.text.as_str()).collect::<String>(), "x = 1");
        assert!(spans.iter().any(|s| s.text == "1" && s.token == Some(Token::Number)), "{spans:?}");
    }

    #[test]
    fn json_shape() {
        let json = serde_json::to_string(&to_blocks("**hi** #t")).unwrap();
        assert_eq!(
            json,
            r#"[{"type":"paragraph","content":[{"type":"text","text":"hi","bold":true,"from":2,"to":4},{"type":"text","text":" ","from":6,"to":7},{"type":"tag","name":"t","tag":"t","from":7,"to":9}],"from":0,"to":9}]"#
        );
    }
}
