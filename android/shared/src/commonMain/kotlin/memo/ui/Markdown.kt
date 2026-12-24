package memo.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** What a rendered body needs from the memo it belongs to. */
class RenderContext(
    val app: AppState,
    val memoId: String,
    val attachments: List<AttachmentView>,
    /** Null when the body is read-only (or not the memo's current one). */
    val onToggle: ((Int) -> Unit)?,
    /** Called with a UTF-16 character offset in the Markdown body and root Y tap coordinate when non-link content is tapped. */
    val onEdit: ((Int, Float) -> Unit)? = null,
    /** Loaded images by id, for those that scroll out of the screen and back. */
    val images: MutableMap<String, ImageBitmap> = mutableMapOf(),
)

/** What is laid out in one go: a block, one item of a list, or some lines of a paragraph. */
class Part(val block: Block, val item: Int? = null, val gap: Dp = 10.dp)

private fun parts(block: Block): List<Part> =
    when (block) {
        is Block.ListBlock ->
            block.items.indices.map { Part(block, it, if (it < block.items.lastIndex) 4.dp else 10.dp) }
        is Block.Paragraph -> lines(block)
        else -> listOf(Part(block))
    }

/** Cuts a long paragraph at line breaks, which look the same between two parts without a gap. */
private fun lines(paragraph: Block.Paragraph): List<Part> {
    val parts = mutableListOf<Part>()
    var from = 0
    val all = paragraph.content
    for ((i, inline) in all.withIndex()) {
        if (inline is Inline.Break && i - from >= 40 && i < all.lastIndex) {
            val image = all[i - 1] is Inline.Image || all[i + 1] is Inline.Image
            parts.add(Part(paragraph.copy(content = all.subList(from, i)), gap = if (image) 6.dp else 0.dp))
            from = i + 1
        }
    }
    return parts + Part(paragraph.copy(content = all.subList(from, all.size)))
}

/** The parts of a body; none until it is rendered. */
@Composable
fun rememberParts(app: AppState, body: String): List<Part> {
    var parts by remember { mutableStateOf<List<Part>>(emptyList()) }
    LaunchedEffect(body) {
        val blocks =
            try {
                app.backend.render(body)
            } catch (e: BackendException) {
                listOf(Block.Code(body, from = 0, to = body.length))
            }
        parts = blocks.flatMap { parts(it) }
    }
    return parts
}

/** Lays out only the parts on the screen: a body can have a hundred thousand of them. */
fun LazyListScope.markdown(ctx: RenderContext, parts: List<Part>) {
    items(parts) { Part(ctx, it) }
}

private const val STEP = 200

/** A body outside a lazy list, a step at a time. */
@Composable
fun Markdown(ctx: RenderContext, body: String, modifier: Modifier = Modifier) {
    val parts = rememberParts(ctx.app, body)
    var shown by remember(body) { mutableIntStateOf(STEP) }
    Column(modifier) {
        for (i in 0 until minOf(shown, parts.size)) Part(ctx, parts[i])
        if (parts.size > shown) TextButton({ shown += STEP }) { Text("Show more") }
    }
}

@Composable
private fun Part(ctx: RenderContext, part: Part) {
    Box(Modifier.padding(bottom = part.gap)) {
        if (part.block is Block.ListBlock && part.item != null) {
            Item(ctx, part.block, part.item)
        } else {
            Block(ctx, part.block)
        }
    }
}

@Composable
private fun Block(ctx: RenderContext, block: Block) {
    val type = MaterialTheme.typography
    when (block) {
        is Block.Paragraph -> Inlines(ctx, block.content, type.bodyLarge)
        is Block.Heading ->
            Inlines(
                ctx,
                block.content,
                when (block.level) {
                    1 -> type.headlineSmall
                    2 -> type.titleLarge
                    3 -> type.titleMedium
                    else -> type.titleSmall
                },
            )
        is Block.Quote -> {
            val bar = MaterialTheme.colorScheme.outlineVariant
            // Drawn, not laid out: a layout as high as the quote fails for long ones.
            val line =
                Modifier.drawBehind {
                    val width = 3.dp.toPx()
                    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
                    drawRect(bar, Offset(left, 0f), Size(width, size.height))
                }
            Column(Modifier.fillMaxWidth().then(line).padding(start = 15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                block.blocks.forEach { Block(ctx, it) }
            }
        }
        is Block.ListBlock ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                block.items.indices.forEach { Item(ctx, block, it) }
            }
        is Block.Code -> {
            val onEdit = ctx.onEdit
            val padPx = with(LocalDensity.current) { 10.dp.toPx() }
            var layout by remember(block) { mutableStateOf<TextLayoutResult?>(null) }
            var boxTop by remember { mutableFloatStateOf(0f) }
            var textTop by remember { mutableFloatStateOf(0f) }
            val boxTap =
                if (onEdit != null) {
                    Modifier.onGloballyPositioned { boxTop = it.positionInRoot().y }
                        .pointerInput(block, onEdit) {
                            detectTapGestures { pos ->
                                val result = layout
                                val offset =
                                    if (result != null) {
                                        codeOffset(block, result, Offset(Float.MAX_VALUE, (pos.y - padPx).coerceAtLeast(0f)))
                                    } else {
                                        block.to
                                    }
                                onEdit(offset, boxTop + pos.y)
                            }
                        }
                } else {
                    Modifier
                }
            val textTap =
                if (onEdit != null) {
                    Modifier.onGloballyPositioned { textTop = it.positionInRoot().y }
                        .pointerInput(block, onEdit) {
                            detectTapGestures { pos ->
                                val result = layout
                                onEdit(if (result != null) codeOffset(block, result, pos) else block.to, textTop + pos.y)
                            }
                        }
                } else {
                    Modifier
                }
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .then(boxTap)
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                Text(
                    highlighted(block),
                    style = type.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    onTextLayout = { layout = it },
                    modifier = textTap,
                    softWrap = false,
                )
            }
        }
        is Block.Table ->
            Column(
                Modifier.horizontalScroll(rememberScrollState())
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)),
            ) {
                val bold = type.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                val width = 140.dp
                Row { block.head.forEach { Inlines(ctx, it, bold, Modifier.width(width).padding(8.dp)) } }
                for (row in block.rows) {
                    // Content that scrolls has no width to fill, so a line needs the table's.
                    HorizontalDivider(Modifier.width(width * block.head.size))
                    Row { row.forEach { Inlines(ctx, it, type.bodyMedium, Modifier.width(width).padding(8.dp)) } }
                }
            }
        is Block.Rule -> {
            val onEdit = ctx.onEdit
            if (onEdit != null) {
                var ruleTop by remember { mutableFloatStateOf(0f) }
                Box(
                    Modifier.fillMaxWidth()
                        .onGloballyPositioned { ruleTop = it.positionInRoot().y }
                        .pointerInput(block, onEdit) { detectTapGestures { pos -> onEdit(block.to, ruleTop + pos.y) } }
                        .padding(vertical = 4.dp),
                ) { HorizontalDivider() }
            } else {
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun Item(ctx: RenderContext, list: Block.ListBlock, index: Int) {
    val item = list.items[index]
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        val task = item.task
        if (task != null) {
            Checkbox(
                task.checked,
                onCheckedChange = ctx.onToggle?.let { toggle -> { toggle(task.offset) } },
                modifier = Modifier.size(28.dp).padding(end = 6.dp),
            )
        } else {
            Text(
                list.start?.let { "${it + index}." } ?: "•",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.widthIn(min = 22.dp).padding(end = 4.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item.blocks.forEach { Block(ctx, it) }
        }
    }
}

private class MappedText(val text: AnnotatedString, val offsets: IntArray)

private fun codeOffset(block: Block.Code, layout: TextLayoutResult, pos: Offset): Int {
    if (block.lines.isEmpty()) return block.to
    val line = layout.getLineForVerticalPosition(pos.y)
    val charIdx =
        if (pos.x > layout.getLineRight(line)) {
            layout.getLineEnd(line, visibleEnd = true)
        } else {
            layout.getOffsetForPosition(pos)
        }
    val clamped = charIdx.coerceIn(0, block.text.length)
    val prefix = block.text.substring(0, clamped)
    val lineIdx = prefix.count { it == '\n' }.coerceAtMost(block.lines.lastIndex)
    val lastNl = prefix.lastIndexOf('\n')
    val col = if (lastNl < 0) clamped else clamped - lastNl - 1
    return block.lines[lineIdx] + col
}

private fun isHitOnLink(text: AnnotatedString, layout: TextLayoutResult, pos: Offset): Boolean {
    val line = layout.getLineForVerticalPosition(pos.y)
    if (pos.x < layout.getLineLeft(line) || pos.x > layout.getLineRight(line)) return false
    val offset = layout.getOffsetForPosition(pos)
    val start = (offset - 1).coerceAtLeast(0)
    val end = offset.coerceAtMost(text.length)
    return text.getLinkAnnotations(start, end).any { ann ->
        (ann.start until ann.end).any { i -> i < text.length && layout.getBoundingBox(i).contains(pos) }
    }
}

/** Text runs, with images on their own lines in between. */
@Composable
private fun Inlines(ctx: RenderContext, content: List<Inline>, style: TextStyle, modifier: Modifier = Modifier) {
    val runs = mutableListOf<MutableList<Inline>>(mutableListOf())
    val images = mutableListOf<Inline.Image?>(null)
    for (inline in content) {
        if (inline is Inline.Image) {
            images.add(inline)
            runs.add(mutableListOf())
        } else {
            runs.last().add(inline)
        }
    }
    val onEdit = ctx.onEdit
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        runs.forEachIndexed { i, run ->
            images[i]?.let { AttachmentImage(ctx, it) }
            val trimmed = run.dropWhile { it is Inline.Break || (it is Inline.Text && it.text.isBlank()) }
            val mapped = annotated(ctx, trimmed)
            if (mapped.text.isNotEmpty()) {
                var layout by remember(mapped.text) { mutableStateOf<TextLayoutResult?>(null) }
                var textTop by remember { mutableFloatStateOf(0f) }
                val latestMapped by rememberUpdatedState(mapped)
                val tapModifier =
                    if (onEdit != null) {
                        Modifier.fillMaxWidth()
                            .onGloballyPositioned { textTop = it.positionInRoot().y }
                            .pointerInput(trimmed, onEdit) {
                                detectTapGestures { pos ->
                                    val result = layout ?: return@detectTapGestures
                                    val current = latestMapped
                                    val line = result.getLineForVerticalPosition(pos.y)
                                    val pastEnd = pos.x > result.getLineRight(line)
                                    if (!pastEnd && isHitOnLink(current.text, result, pos)) return@detectTapGestures
                                    val charIdx =
                                        if (pastEnd) {
                                            result.getLineEnd(line, visibleEnd = true)
                                        } else {
                                            result.getOffsetForPosition(pos)
                                        }
                                    onEdit(current.offsets[charIdx.coerceIn(0, current.offsets.lastIndex)], textTop + pos.y)
                                }
                            }
                    } else {
                        Modifier
                    }
                Text(mapped.text, style = style, onTextLayout = { layout = it }, modifier = tapModifier)
            }
        }
    }
}

@Composable
private fun annotated(ctx: RenderContext, run: List<Inline>): MappedText {
    val colors = MaterialTheme.colorScheme
    val linkStyle = TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline))
    val map = mutableListOf<Int>()
    var tail = 0
    val text =
        buildAnnotatedString {
            for (inline in run) {
                when (inline) {
                    is Inline.Text -> {
                        val len = inline.text.length
                        val span = (inline.to - inline.from).coerceAtLeast(0)
                        for (i in 0 until len) {
                            map.add(if (span == len) inline.from + i else inline.from + (i * span) / len)
                        }
                        tail = inline.to
                        val spanStyle =
                            SpanStyle(
                                fontWeight = if (inline.bold) FontWeight.Bold else null,
                                fontStyle = if (inline.italic) FontStyle.Italic else null,
                                textDecoration = if (inline.strike) TextDecoration.LineThrough else null,
                                fontFamily = if (inline.code) FontFamily.Monospace else null,
                                background = if (inline.code) colors.surfaceContainerHigh else Color.Unspecified,
                            )
                        // Styles make a long text slow to lay out, so plain text gets none.
                        val plain = spanStyle == SpanStyle()
                        fun add() = if (plain) append(inline.text) else withStyle(spanStyle) { append(inline.text) }
                        val link = inline.link
                        if (link != null && link.startsWith("memo:")) {
                            val target = link.removePrefix("memo:")
                            withLink(LinkAnnotation.Clickable(link, linkStyle) { ctx.app.go(Screen.Memo(target)) }) { add() }
                        } else if (link != null) {
                            withLink(LinkAnnotation.Url(link, linkStyle)) { add() }
                        } else {
                            add()
                        }
                    }
                    is Inline.Tag -> {
                        val display = "#${inline.name}"
                        val len = display.length
                        val span = (inline.to - inline.from).coerceAtLeast(0)
                        for (i in 0 until len) {
                            map.add(if (span == len) inline.from + i else inline.from + (i * span) / len)
                        }
                        tail = inline.to
                        withLink(
                            LinkAnnotation.Clickable(inline.tag, TextLinkStyles(SpanStyle(color = colors.primary))) {
                                ctx.app.filter = MemoFilter(tag = inline.tag)
                                ctx.app.home()
                            },
                        ) { append(display) }
                    }
                    is Inline.Break -> {
                        map.add(inline.from)
                        tail = inline.to
                        append("\n")
                    }
                    is Inline.Image -> {}
                }
            }
        }
    map.add(tail)
    return MappedText(text, map.toIntArray())
}

/** Code with its highlight tokens coloured, in the web app's palette (web/src/app.css). */
@Composable
private fun highlighted(block: Block.Code): AnnotatedString {
    if (block.spans.isEmpty()) return AnnotatedString(block.text)
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    fun color(light: Long, night: Long) = Color(if (dark) night else light)
    return buildAnnotatedString {
        for (span in block.spans) {
            val style =
                when (span.token) {
                    "comment" -> SpanStyle(color = color(0xFF6B716D, 0xFF868E89), fontStyle = FontStyle.Italic)
                    "string" -> SpanStyle(color = color(0xFF2F7A3B, 0xFF9FD39A))
                    "number", "constant" -> SpanStyle(color = color(0xFFA3501F, 0xFFF0A878))
                    "keyword" -> SpanStyle(color = color(0xFF7A3E9D, 0xFFCFA2EE))
                    "function" -> SpanStyle(color = color(0xFF245F9E, 0xFF8CC0F2))
                    "type" -> SpanStyle(color = color(0xFF8A5A00, 0xFFF0C878))
                    else -> null
                }
            if (style != null) withStyle(style) { append(span.text) } else append(span.text)
        }
    }
}

@Composable
private fun AttachmentImage(ctx: RenderContext, image: Inline.Image) {
    val view = ctx.attachments.find { it.id == image.attachment }
    if (view == null) {
        Text("[image not found]", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val version by ctx.app.backend.version.collectAsState()
    var bitmap by remember(view.id) { mutableStateOf(ctx.images[view.id]) }
    var failed by remember(view.id) { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf(false) }
    val kind = if (view.thumb != null) "thumbnail" else "original"
    LaunchedEffect(view.id, version) {
        if (bitmap != null) return@LaunchedEffect
        try {
            bitmap = ctx.app.backend.image(ctx.memoId, view.id, kind)?.also { ctx.images[view.id] = it }
            failed = null
        } catch (e: BackendException) {
            failed = errorText(e)
        }
    }
    val ratio = if (view.width > 0 && view.height > 0) view.width.toFloat() / view.height else 1.5f
    Box(
        Modifier.widthIn(max = 520.dp).fillMaxWidth().aspectRatio(ratio).clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(bitmap != null) { open = true },
        contentAlignment = Alignment.Center,
    ) {
        val b = bitmap
        if (b != null) {
            Image(b, image.alt, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            Text(
                failed ?: if (view.thumbAvailable || view.available) "Loading…" else "Not uploaded yet",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (open) Lightbox(ctx, view, image.alt) { open = false }
}

@Composable
private fun Lightbox(ctx: RenderContext, view: AttachmentView, alt: String, onClose: () -> Unit) {
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(view.id) {
        try {
            bitmap = ctx.app.backend.image(ctx.memoId, view.id, "original")
            if (bitmap == null) failed = "The full image is not available yet."
        } catch (e: BackendException) {
            failed = errorText(e)
        }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { _, zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 8f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
            val b = bitmap
            if (b != null) {
                Image(
                    b,
                    alt,
                    Modifier.fillMaxSize().transformable(transform).graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(failed ?: "Loading…", color = Color.White)
            }
            Text(
                "${view.width} × ${view.height}",
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp),
            )
        }
    }
}
