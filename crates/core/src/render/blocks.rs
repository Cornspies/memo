//! Markdown-to-block-tree renderer for native widgets (same sanitization rules as [`to_html`](super::to_html)).
//! Links to other memos keep `memo:<id>` in [`Style::link`].
//! `from`/`to` fields and `Block::Code::lines` are UTF-16 code unit offsets into the Markdown body.

use std::{collections::VecDeque, ops::Range};

use pulldown_cmark::{CodeBlockKind, Event, HeadingLevel, Parser, Tag, TagEnd};
use serde::Serialize;
use uuid::Uuid;

use super::{
    OPTIONS, Token, Utf16Map, code_span_range,
    highlight::{BUDGET, highlight},
    is_safe_url, language, memo_link, plain, push_code_chunk, too_deep,
};
use crate::text::{ATTACHMENT_SCHEME, find_tags};

/// Like [`super::MAX_DEPTH`]. Deeper levels would not fit on a phone.
const MAX_DEPTH: usize = 10;
/// The [`cost`] of what a phone lays out in one go ([`largest`]), and the blocks and inlines of a body, which
/// it keeps in memory. More is shown as its source text.
const MAX_COST: usize = 5_000;
const MAX_SIZE: usize = 100_000;
/// Longer code becomes several blocks, and longer lines (in characters) several lines.
const MAX_LINES: usize = 500;
const MAX_LINE: usize = 2_000;
/// Highlighted pieces of code in a body. A block with more than what is left of them stays plain.
const MAX_SPANS: usize = 30_000;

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

impl Block {
    fn span(&self) -> (usize, usize) {
        match *self {
            Block::Paragraph { from, to, .. }
            | Block::Heading { from, to, .. }
            | Block::Quote { from, to, .. }
            | Block::List { from, to, .. }
            | Block::Code { from, to, .. }
            | Block::Table { from, to, .. }
            | Block::Rule { from, to } => (from, to),
        }
    }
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
    let source = |range: Range<usize>| {
        let buf = plain(body, range, &utf16);
        code_blocks(buf.text, Vec::new(), buf.lines, buf.from, buf.to)
    };
    if too_deep(body) {
        return source(0..body.len());
    }
    let mut b = Builder {
        stack: vec![Frame::Blocks { blocks: Vec::new(), from: 0, to: 0 }],
        budget: BUDGET,
        spans: MAX_SPANS,
        ..Builder::default()
    };
    for (event, range) in Parser::new_ext(body, OPTIONS).into_offset_iter() {
        if b.size > MAX_SIZE {
            return source(0..body.len());
        }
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
                let style = b.style();
                b.text(&text, style, from, to);
            }
            Event::Code(text) => {
                b.boundary = false;
                let (from, to) = b.link_range().unwrap_or_else(|| {
                    let inner = code_span_range(body, range);
                    utf16.range(&inner)
                });
                let style = Style { code: true, ..b.style() };
                b.text(&text, style, from, to);
            }
            Event::Html(text) if b.in_code => b.code_text(&text, &range, &utf16),
            Event::Html(text) | Event::InlineHtml(text) => {
                let (from, to) = b.link_range().unwrap_or_else(|| utf16.range(&range));
                let style = b.style();
                b.text(&text, style, from, to);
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
    let blocks = b.finish();
    let mut shown = Vec::with_capacity(blocks.len());
    for block in blocks {
        let (from, to) = block.span();
        match block {
            Block::Code { text, spans, lines, .. } => shown.extend(code_blocks(text, spans, lines, from, to)),
            block if largest(&block) > MAX_COST => shown.extend(source(utf16.byte(from)..utf16.byte(to))),
            block => shown.push(block),
        }
    }
    shown
}

/// The cost of the largest part of a block that is laid out on its own: an item of a list, a line of a
/// paragraph, or all of it.
fn largest(block: &Block) -> usize {
    let parts = match block {
        Block::List { items, .. } => items.iter().map(item_cost).max(),
        Block::Paragraph { content, .. } => {
            content.split(|inline| matches!(inline, Inline::Break { .. })).map(inline_cost).max()
        }
        block => Some(cost(block)),
    };
    parts.unwrap_or(0)
}

/// About how much work it is to lay out a block: 1 for every text run or cell, and more for long texts and
/// for many links in the same one.
fn cost(block: &Block) -> usize {
    1 + match block {
        Block::Paragraph { content, .. } | Block::Heading { content, .. } => inline_cost(content),
        Block::Quote { blocks, .. } => blocks.iter().map(cost).sum(),
        Block::List { items, .. } => items.iter().map(item_cost).sum(),
        Block::Code { text, spans, lines, .. } => spans.len() + lines.len() / 10 + text.len() / 40,
        Block::Table { head, rows, .. } => {
            head.iter().chain(rows.iter().flatten()).map(|cell| inline_cost(cell).max(1)).sum()
        }
        Block::Rule { .. } => 0,
    }
}

fn item_cost(item: &ListItem) -> usize {
    1 + item.blocks.iter().map(cost).sum::<usize>()
}

fn inline_cost(content: &[Inline]) -> usize {
    let (mut links, mut len) = (0, 0);
    for inline in content {
        match inline {
            Inline::Text { text, style, .. } => {
                links += usize::from(style.link.is_some());
                len += text.len();
            }
            Inline::Tag { .. } => links += 1,
            Inline::Break { .. } | Inline::Image { .. } => {}
        }
    }
    content.len() + links.saturating_mul(links) / 20 + len / 40
}

/// Code in blocks and lines that are not too long to lay out.
fn code_blocks(
    mut text: String,
    mut spans: Vec<CodeSpan>,
    mut lines: Vec<usize>,
    from: usize,
    to: usize,
) -> Vec<Block> {
    if text.split('\n').any(|line| line.chars().nth(MAX_LINE).is_some()) {
        (text, lines) = wrap(&text, &lines);
        spans.clear();
    }
    if lines.len() <= MAX_LINES {
        return vec![Block::Code { text, spans, lines, from, to }];
    }
    let mut spans = VecDeque::from(spans);
    let mut rest = text.as_str();
    let blocks = lines.chunks(MAX_LINES).enumerate().map(|(i, part)| {
        let end = rest.match_indices('\n').nth(part.len() - 1).map_or(rest.len(), |(at, _)| at);
        let text = rest[..end].to_owned();
        rest = rest.get(end + 1..).unwrap_or_default();
        let shown = take_spans(&mut spans, end);
        take_spans(&mut spans, 1); // the line break
        let from = if i == 0 { from } else { part[0] };
        let to = lines.get((i + 1) * MAX_LINES).map_or(to, |next| next - 1);
        Block::Code { text, spans: shown, lines: part.to_vec(), from, to }
    });
    blocks.collect()
}

/// Takes the spans of the next `len` bytes.
fn take_spans(spans: &mut VecDeque<CodeSpan>, mut len: usize) -> Vec<CodeSpan> {
    let mut taken = Vec::new();
    while len > 0
        && let Some(mut span) = spans.pop_front()
    {
        if span.text.len() > len {
            spans.push_front(CodeSpan { text: span.text.split_off(len), token: span.token });
        }
        len -= span.text.len();
        taken.push(span);
    }
    taken
}

/// Cuts lines after [`MAX_LINE`] characters.
fn wrap(text: &str, lines: &[usize]) -> (String, Vec<usize>) {
    let mut wrapped = String::with_capacity(text.len());
    let mut starts = Vec::with_capacity(lines.len());
    for (mut line, &start) in text.split('\n').zip(lines) {
        let mut start = start;
        loop {
            let end = line.char_indices().nth(MAX_LINE).map_or(line.len(), |(at, _)| at);
            if !starts.is_empty() {
                wrapped.push('\n');
            }
            wrapped.push_str(&line[..end]);
            starts.push(start);
            start += line[..end].encode_utf16().count();
            line = &line[end..];
            if line.is_empty() {
                break;
            }
        }
    }
    (wrapped, starts)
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

/// Every piece of text in a link carries the URL. After this many bytes of them, links keep only their text.
const MAX_LINK_BYTES: usize = 4 * 1024 * 1024;

#[derive(Debug, Default)]
struct Builder {
    stack: Vec<Frame>,
    /// Blocks and inlines so far.
    size: usize,
    /// Open quotes and lists.
    depth: usize,
    bold: usize,
    italic: usize,
    strike: usize,
    /// Open links: `(url, from, to)` for each safe one; unsafe ones keep only their text.
    links: Vec<Option<(String, usize, usize)>>,
    link_bytes: usize,
    image: Option<(String, String, usize, usize)>,
    /// For [`highlight`].
    budget: usize,
    /// What is left of [`MAX_SPANS`].
    spans: usize,
    in_code: bool,
    in_head: bool,
    boundary: bool,
    /// The last inline is text exactly as in the body, so text right after it can join it.
    exact: bool,
}

impl Builder {
    fn link_range(&self) -> Option<(usize, usize)> {
        self.links.iter().rev().find_map(|l| l.as_ref().map(|&(_, from, to)| (from, to)))
    }

    fn style(&mut self) -> Style {
        let url = self.links.iter().rev().find_map(|l| l.as_ref().map(|(url, _, _)| url));
        self.link_bytes = self.link_bytes.saturating_add(url.map_or(0, String::len));
        Style {
            bold: self.bold > 0,
            italic: self.italic > 0,
            strike: self.strike > 0,
            code: false,
            link: url.filter(|_| self.link_bytes <= MAX_LINK_BYTES).cloned(),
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
            Tag::BlockQuote(_) => {
                self.depth += 1;
                if self.depth <= MAX_DEPTH {
                    self.stack.push(Frame::Blocks { blocks: Vec::new(), from, to });
                }
            }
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
            Tag::List(start) => {
                self.depth += 1;
                if self.depth <= MAX_DEPTH {
                    self.stack.push(Frame::List { start, items: Vec::new(), from, to });
                }
            }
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
                self.depth -= 1;
                if self.depth < MAX_DEPTH
                    && let Some(Frame::Blocks { blocks, from, to }) = self.stack.pop()
                {
                    self.block(Block::Quote { blocks, from, to });
                }
            }
            TagEnd::CodeBlock | TagEnd::HtmlBlock => {
                self.in_code = false;
                if let Some(Frame::Code { mut text, language, lines, from, to, .. }) = self.stack.pop() {
                    if text.ends_with('\n') {
                        text.pop();
                    }
                    let runs = language.and_then(|l| highlight(&text, &l, &mut self.budget)).unwrap_or_default();
                    let mut spans = Vec::new();
                    if runs.len() <= self.spans {
                        self.spans -= runs.len();
                        spans.extend(runs.into_iter().map(|(token, text)| CodeSpan { text: text.to_owned(), token }));
                    }
                    self.block(Block::Code { text, spans, lines, from, to });
                }
            }
            TagEnd::List(_) => {
                self.depth -= 1;
                if self.depth < MAX_DEPTH
                    && let Some(Frame::List { start, items, from, to }) = self.stack.pop()
                {
                    self.block(Block::List { start, items, from, to });
                }
            }
            TagEnd::Item => {
                if let Some(Frame::Item(mut item)) = self.stack.pop() {
                    flush_item(&mut item);
                    if self.depth > MAX_DEPTH {
                        item.blocks.into_iter().for_each(|block| self.block(block));
                    } else if let Some(Frame::List { items, .. }) = self.stack.last_mut() {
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
        self.size += 1;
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
        let exact = matches!(&inline, Inline::Text { text, from, to, .. } if to - from == text.encode_utf16().count());
        if std::mem::replace(&mut self.exact, exact)
            && exact
            && let (
                Some(Inline::Text { text, style, to, .. }),
                Inline::Text { text: more, style: next, from: next_from, to: next_to },
            ) = (content.last_mut(), &inline)
            && style == next
            && *to == *next_from
        {
            text.push_str(more);
            *to = *next_to;
            return;
        }
        content.push(inline);
        self.size += 1;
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
        let style = Style { link: is_safe_url(url).then(|| url.to_owned()), ..self.style() };
        self.text(&label, style, from, to);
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
    fn deep_nesting_is_flattened() {
        fn depth(blocks: &[Block]) -> usize {
            let below = blocks.iter().map(|block| match block {
                Block::Quote { blocks, .. } => 1 + depth(blocks),
                Block::List { items, .. } => 1 + items.iter().map(|item| depth(&item.blocks)).max().unwrap_or(0),
                _ => 0,
            });
            below.max().unwrap_or(0)
        }
        for (open, shown) in [("> ", MAX_DEPTH), ("1. ", MAX_DEPTH), (">", MAX_DEPTH), ("> 1. ", MAX_DEPTH), ("> ", 3)]
        {
            let count = if shown < MAX_DEPTH { shown } else { 5_000 };
            let blocks = to_blocks(&format!("{}deep\n\nafter", open.repeat(count)));
            assert_eq!(depth(&blocks), shown, "{open}");
            let json = serde_json::to_string(&blocks).unwrap();
            assert!(json.contains("\"deep\"") && json.contains("\"after\""), "{open}");
        }
    }

    fn code(block: &Block) -> (&str, &[CodeSpan], &[usize]) {
        let Block::Code { text, spans, lines, .. } = block else { panic!("{block:?}") };
        (text, spans, lines)
    }

    #[test]
    fn long_code_is_cut() {
        let source: String = (0..1_200).map(|i| format!("let x{i} = \"ä\"; /* a\n")).collect();
        let body = format!("```rust\n{source}```\n\nafter");
        let blocks = to_blocks(&body);
        assert_eq!(blocks.len(), 4);
        let parts: Vec<_> = blocks[..3].iter().map(code).collect();
        assert_eq!(parts.iter().map(|(_, _, lines)| lines.len()).collect::<Vec<_>>(), [500, 500, 200]);
        assert_eq!(parts.iter().map(|(text, _, _)| *text).collect::<Vec<_>>().join("\n") + "\n", source);
        let utf16: Vec<u16> = body.encode_utf16().collect();
        for (text, spans, lines) in parts {
            assert_eq!(spans.iter().map(|s| s.text.as_str()).collect::<String>(), text);
            for (line, &at) in text.split('\n').zip(lines) {
                let line: Vec<u16> = line.encode_utf16().collect();
                assert_eq!(utf16[at..at + line.len()], line);
            }
        }
        // The comment goes on in the next block.
        assert_eq!(code(&blocks[1]).1[0].token, Some(Token::Comment));
        assert_eq!((blocks[0].span().0, blocks[2].span().1), (0, utf16.len() - 7));
    }

    #[test]
    fn long_lines_of_code_are_cut() {
        let body = format!("```rust\nlet a = 1;\n{}\nend\n```", "ä🎉".repeat(1_500));
        let blocks = to_blocks(&body);
        let (text, spans, lines) = code(&blocks[0]);
        assert_eq!(text, format!("let a = 1;\n{}\n{}\nend", "ä🎉".repeat(1_000), "ä🎉".repeat(500)));
        assert_eq!((blocks.len(), spans.len(), lines), (1, 0, [8, 19, 3_019, 4_520].as_slice()));
    }

    #[test]
    fn what_is_too_much_to_lay_out_is_source_text() {
        for (many, times) in [
            ("> a\n>\n", 3_000),
            ("- a\n  - b\n", 1),
            ("[a](https://example.org) ", 400),
            ("#tag ", 400),
            ("**a** b ", 3_000),
        ] {
            let mut large = many.repeat(times).trim_end().to_owned();
            if times == 1 {
                large += &"  - b\n".repeat(2_000);
            }
            let body = format!("# ä🎉\n\n{}\n\n*after*", large.trim_end());
            let blocks = to_blocks(&body);
            assert!(matches!(&blocks[0], Block::Heading { .. }), "{many}");
            assert!(matches!(blocks.last(), Some(Block::Paragraph { .. })), "{many}");
            let shown: Vec<_> = blocks[1..blocks.len() - 1].iter().map(|b| code(b).0.replace('\n', "")).collect();
            assert_eq!(shown.concat(), large.replace('\n', ""), "{many}");
        }

        // Long, but each part is small.
        let blocks = to_blocks(&"- [ ] a **b** [c](https://example.org)\n".repeat(2_000));
        assert!(matches!(&blocks[..], [Block::List { items, .. }] if items.len() == 2_000));
        let blocks = to_blocks(&"a [b](https://example.org)\n".repeat(2_000));
        assert!(matches!(&blocks[..], [Block::Paragraph { content, .. }] if content.len() == 5_999));

        // Too much in all.
        let blocks = to_blocks(&"a\n\n".repeat(60_000));
        assert_eq!(blocks.len(), 240);
        assert_eq!(blocks.iter().map(|b| code(b).2.len()).sum::<usize>(), 120_000);
    }

    // These would take minutes if the time grew with the square of the length.
    #[test]
    fn long_texts_stay_fast() {
        let body = "[".repeat(150_000);
        assert_eq!(to_blocks(&body), vec![paragraph(vec![text(&body, 0, 150_000)], 0, 150_000)]);

        // The parser itself needs too long for many lines below many open lists.
        let body = "1. ".repeat(100_000) + &"a\n".repeat(100_000);
        let blocks = to_blocks(&body);
        let shown: String = blocks.iter().map(|b| code(b).0.replace('\n', "")).collect();
        assert_eq!(shown, body.replace('\n', ""));
        assert_eq!(blocks.last().unwrap().span().1, 500_000);
    }

    #[test]
    fn long_urls_are_not_copied_without_end() {
        let url = format!("https://example.org/{}", "x".repeat(100_000));
        let blocks = to_blocks(&format!("[{}]({url})", "*a*b".repeat(100)));
        let [Block::Paragraph { content, .. }] = blocks.as_slice() else { panic!("{}", blocks.len()) };
        let linked: Vec<bool> = content
            .iter()
            .map(|inline| match inline {
                Inline::Text { style, .. } => style.link.as_ref().is_some_and(|link| *link == url),
                _ => panic!("{inline:?}"),
            })
            .collect();
        assert_eq!(linked.len(), 200);
        assert_eq!(linked.iter().filter(|&&l| l).count(), MAX_LINK_BYTES / url.len());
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
