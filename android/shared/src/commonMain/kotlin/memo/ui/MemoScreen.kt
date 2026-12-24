package memo.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val SAVE_DELAY = 400L

/** How many lines above and below the cursor [follow] compares. */
private const val CONTEXT = 20

/** Editor state scoped to the screen; `finish` runs on [AppState.scope] when closed. */
private class Editor(val app: AppState, val id: String) {
    var memo by mutableStateOf<MemoDetail?>(null)
    var missing by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var text by mutableStateOf(TextFieldValue(""))

    /** The text the editor started from: the body last saved (or loaded). */
    var saved = ""
    var saveJob: Job? = null

    /** What the text field still shows and edits after [adopt], until it is drawn again. */
    var shown: String? = null

    /** Loads and saves run one at a time: each needs the [saved] of the one before. */
    private val turn = Mutex()

    suspend fun refresh() {
        turn.withLock {
            saveNow()
            val next =
                try {
                    app.backend.memo(id)
                } catch (e: BackendException) {
                    if (e.code == "not_found") missing = true else app.error(e)
                    return
                }
            // Text typed while this loaded is merged by its own save.
            if (text.text == saved && next.body != saved) adopt(next.body)
            memo = next
            missing = false
            if (next.conflictWith != null || !next.summary.writable) editing = false
        }
    }

    fun adopt(body: String) {
        val old = text
        fun moved(offset: Int) = if (editing) follow(old.text, body, offset) else 0
        text = TextFieldValue(body, TextRange(moved(old.selection.start), moved(old.selection.end)))
        shown = old.text
        saved = body
    }

    /** An edit in the text field. */
    fun typed(value: TextFieldValue) {
        val old = shown ?: return changed(value)
        // Made in the text from before [adopt]: go back to it, and merge again.
        shown = null
        saved = old
        text = value
        app.scope.launch { refresh() }
    }

    fun changed(value: TextFieldValue) {
        val edited = value.text != text.text
        text = value
        if (!edited) return
        saveJob?.cancel()
        saveJob = app.scope.launch {
            delay(SAVE_DELAY)
            saveJob = null // Or save() would cancel the job it runs in.
            save()
        }
    }

    suspend fun save(prune: Boolean = false) {
        saveJob?.cancel()
        turn.withLock { saveNow(prune) }
    }

    /** Never stops halfway: [saved] must match what is stored. */
    private suspend fun saveNow(prune: Boolean = false) = withContext(NonCancellable) {
        val body = text.text
        if (body == saved && !prune) return@withContext
        try {
            val conflict = app.backend.edit(id, saved, body, prune)
            saved = body
            if (conflict) {
                editing = false
                app.notify(Notice(Tone.Warning, "This memo was edited elsewhere. Resolve the conflict first."))
            }
        } catch (e: BackendException) {
            app.error(e)
            if (!editing) text = TextFieldValue(saved)
        }
    }

    /** Exits edit mode, saves, prunes unused images, and discards empty new memos. */
    suspend fun finish(stay: Boolean) {
        editing = false
        save(prune = true)
        val m = memo
        if (m != null && m.own && text.text.isBlank() && m.serverVersion == 0L && m.attachments.isEmpty()) {
            runCatching { app.backend.remove(id) }
            if (stay) app.back()
            return
        }
        if (stay) refresh()
    }

    fun startEditing(cursor: Int = text.text.length) {
        val pos = cursor.coerceIn(0, text.text.length)
        text = text.copy(selection = TextRange(pos))
        editing = true
    }

    fun insert(snippet: String) {
        val value = text
        val start = value.selection.min
        val before = value.text.substring(0, start)
        val prefix = if (before.isNotEmpty() && !before.endsWith("\n")) "\n" else ""
        val body = before + prefix + snippet + value.text.substring(value.selection.max)
        changed(TextFieldValue(body, TextRange(start + prefix.length + snippet.length)))
    }

    /** Inserts `[title](memo:<id>)` at the cursor. */
    fun link(target: MemoSummary) {
        val label = target.title.ifEmpty { "Untitled" }.replace(Regex("[\\\\\\[\\]]")) { "\\${it.value}" }
        val snippet = "[$label](memo:${target.id})"
        val value = text
        val body = value.text.substring(0, value.selection.min) + snippet + value.text.substring(value.selection.max)
        changed(TextFieldValue(body, TextRange(value.selection.min + snippet.length)))
    }
}

/**
 * Where a cursor at [offset] in [before] belongs in [after], the same text with other lines changed: in the
 * same line, and if there are several, in the one with the most of the same lines around it.
 */
private fun follow(before: String, after: String, offset: Int): Int {
    val old = before.split('\n')
    val now = after.split('\n')
    val above = before.substring(0, offset).split('\n')
    val row = above.lastIndex
    val column = above[row].length
    fun fit(at: Int): Int {
        val up = (1..minOf(CONTEXT, row, at)).takeWhile { old[row - it] == now[at - it] }.size
        val down = (1..minOf(CONTEXT, old.lastIndex - row, now.lastIndex - at)).takeWhile { old[row + it] == now[at + it] }.size
        return up + down + if (now[at] == old[row]) 2 * CONTEXT + 1 else 0
    }
    // Of equal places, the one as far as before from the end that did not change.
    val start = if ((0 until row).all { above[it] == now.getOrNull(it) }) row else now.size - old.size + row
    val best = (listOf(start.coerceIn(now.indices)) + now.indices).maxBy { fit(it) }
    val line = now[best]
    val inLine = if (line.startsWith(above[row])) column else maxOf(0, line.length - old[row].length + column)
    return now.take(best).sumOf { it.length + 1 } + inLine
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoScreen(app: AppState, id: String, startEditing: Boolean) {
    val editor = remember(id) { Editor(app, id).also { it.editing = startEditing } }
    val version by app.backend.version.collectAsState()
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var attaching by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val editScroll = rememberScrollState()
    var editLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var bodyTop by remember { mutableFloatStateOf(0f) }
    var pendingTapY by remember { mutableStateOf<Float?>(null) }
    var keepCursorAboveIme by remember { mutableStateOf(false) }
    val images = remember(id) { mutableMapOf<String, ImageBitmap>() }
    val editorPaddingPx = with(LocalDensity.current) { 16.dp.toPx() }

    LaunchedEffect(version) { editor.refresh() }
    DisposableEffect(editor) {
        onDispose { if (editor.editing) app.scope.launch { editor.finish(stay = false) } }
    }
    LaunchedEffect(editor.editing, editor.memo != null) {
        if (editor.editing && editor.memo != null) runCatching { focus.requestFocus() }
    }
    LaunchedEffect(editor.editing) {
        if (!editor.editing) {
            editLayout = null
            pendingTapY = null
            keepCursorAboveIme = false
        }
    }
    LaunchedEffect(editor.editing, editLayout, editScroll.maxValue, editScroll.viewportSize, pendingTapY) {
        val tapY = pendingTapY ?: return@LaunchedEffect
        val layout = editLayout ?: return@LaunchedEffect
        if (!editor.editing || editScroll.viewportSize <= 0 || editScroll.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        val pos = editor.text.selection.start.coerceIn(0, layout.layoutInput.text.length)
        val rect = layout.getCursorRect(pos)
        val viewportH = editScroll.viewportSize.toFloat()
        val lineH = rect.height.coerceAtLeast(1f)
        val targetY = tapY.coerceIn(lineH, (viewportH - lineH).coerceAtLeast(lineH))
        val cursorCenter = editorPaddingPx + (rect.top + rect.bottom) / 2f
        val targetScroll = (cursorCenter - targetY).roundToInt().coerceIn(0, editScroll.maxValue)
        editScroll.scrollTo(targetScroll)
        pendingTapY = null
    }
    LaunchedEffect(editor.editing, editScroll.viewportSize, keepCursorAboveIme) {
        if (!editor.editing || !keepCursorAboveIme || pendingTapY != null) return@LaunchedEffect
        val layout = editLayout ?: return@LaunchedEffect
        val viewportH = editScroll.viewportSize
        if (viewportH <= 0 || editScroll.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        val pos = editor.text.selection.start.coerceIn(0, layout.layoutInput.text.length)
        val rect = layout.getCursorRect(pos)
        val cursorTop = editorPaddingPx + rect.top
        val cursorBottom = editorPaddingPx + rect.bottom
        val margin = rect.height.coerceAtLeast(1f)
        if (cursorBottom + margin > editScroll.value + viewportH) {
            val target = (cursorBottom + margin - viewportH).roundToInt().coerceIn(0, editScroll.maxValue)
            editScroll.scrollTo(target)
        } else if (cursorTop - margin < editScroll.value) {
            val target = (cursorTop - margin).roundToInt().coerceIn(0, editScroll.maxValue)
            editScroll.scrollTo(target)
        }
    }
    LaunchedEffect(editScroll.isScrollInProgress) {
        if (editScroll.isScrollInProgress) keepCursorAboveIme = false
    }

    val memo = editor.memo
    val writable = memo != null && memo.summary.writable && memo.conflictWith == null

    fun attach() {
        scope.launch {
            val picked = app.platform.pickImage() ?: return@launch
            attaching = true
            try {
                editor.save()
                val attachment = app.backend.attachImage(id, picked)
                editor.insert("![](attachment:$attachment)\n")
                editor.save()
                editor.refresh()
            } catch (e: BackendException) {
                app.error(e)
            } finally {
                attaching = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton({ app.back() }) { Icon(Icons.Back, "Back") } },
                actions = {
                    if (editor.editing) {
                        IconAction(Icons.Image, "Add image", enabled = !attaching) { attach() }
                        IconAction(Icons.Link, "Link memo") { dialog = "link" }
                        IconAction(Icons.Check, "Done") { scope.launch { editor.finish(stay = true) } }
                    } else if (writable) {
                        IconAction(Icons.Edit, "Edit") {
                            pendingTapY = null
                            keepCursorAboveIme = false
                            editor.startEditing()
                        }
                    }
                    if (memo != null) {
                        IconAction(Icons.More, "More") { menu = true }
                        MemoMenu(app, memo, menu, { menu = false }) { dialog = it }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().imePadding()
                .onGloballyPositioned { bodyTop = it.positionInRoot().y },
        ) {
            when {
                editor.missing -> Message("Memo not found.")
                memo == null -> {}
                editor.editing -> {
                    SideEffect { editor.shown = null }
                    BasicTextField(
                        editor.text,
                        { value ->
                            if (value.text != editor.text.text) keepCursorAboveIme = false
                            editor.typed(value)
                        },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        onTextLayout = { editLayout = it },
                        modifier =
                            Modifier.fillMaxSize().verticalScroll(editScroll).padding(16.dp)
                                .focusRequester(focus),
                    )
                }
                else -> {
                    val toggle: ((Int) -> Unit)? =
                        if (writable) {
                            { offset -> app.run { app.backend.toggleTask(id, offset) } }
                        } else {
                            null
                        }
                    val onEdit: ((Int, Float) -> Unit)? =
                        if (writable && memo.summary.undecoded == null) {
                            { pos, rootY ->
                                pendingTapY = if (rootY.isNaN()) null else (rootY - bodyTop).coerceAtLeast(0f)
                                keepCursorAboveIme = !rootY.isNaN()
                                editor.startEditing(pos)
                            }
                        } else {
                            null
                        }
                    val ctx = RenderContext(app, id, memo.attachments, toggle, onEdit, images)
                    val parts = rememberParts(app, if (memo.conflictWith == null) memo.body else "")
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Notices(app, memo)
                                Spacer(Modifier) // for a gap below the last notice, if there is one
                            }
                        }
                        if (memo.conflictWith != null) {
                            item {
                                Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ConflictView(app, memo)
                                }
                            }
                        } else {
                            if (memo.body.isBlank()) {
                                item {
                                    Message(
                                        "Empty memo.",
                                        if (onEdit != null) Modifier.fillMaxWidth().clickable { onEdit(0, Float.NaN) } else Modifier,
                                    )
                                }
                            }
                            markdown(ctx, parts)
                            if (onEdit != null) {
                                item {
                                    var spacerTop by remember { mutableFloatStateOf(0f) }
                                    Spacer(
                                        Modifier.fillMaxWidth().height(60.dp)
                                            .onGloballyPositioned { spacerTop = it.positionInRoot().y }
                                            .pointerInput(memo.body, onEdit) {
                                                detectTapGestures { pos -> onEdit(memo.body.length, spacerTop + pos.y) }
                                            },
                                    )
                                }
                            }
                        }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (memo.linkedFrom.isNotEmpty()) {
                                    HorizontalDivider()
                                    Text("Linked from", style = MaterialTheme.typography.labelLarge)
                                    for (from in memo.linkedFrom) {
                                        Text(
                                            from.title.ifEmpty { "Untitled" },
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier =
                                                Modifier.fillMaxWidth().clickable { app.go(Screen.Memo(from.id)) }
                                                    .padding(vertical = 4.dp),
                                        )
                                    }
                                }
                                HorizontalDivider()
                                Footer(app, memo)
                            }
                        }
                    }
                }
            }
        }
    }

    when (dialog) {
        "link" ->
            LinkDialog(app, id, { dialog = null }) { target ->
                dialog = null
                editor.link(target)
            }
        "share" -> if (memo != null) ShareDialog(app, memo) { dialog = null }
        "history" -> if (memo != null) HistoryDialog(app, memo) { dialog = null }
        "delete" ->
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Delete this memo?") },
                text = { Text(if (memo?.summary?.shared == true) "Delete for everyone it is shared with?" else "Delete on all your devices?") },
                confirmButton = {
                    TextButton({
                        dialog = null
                        app.run {
                            editor.editing = false
                            app.backend.remove(id)
                            app.back()
                        }
                    }) { Text("Delete") }
                },
                dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } },
            )
        "leave" ->
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Leave this memo?") },
                text = { Text("Remove this shared memo from your devices?") },
                confirmButton = {
                    TextButton({
                        dialog = null
                        app.run {
                            app.backend.leave(id)
                            editor.editing = false
                            app.back()
                        }
                    }) { Text("Leave") }
                },
                dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } },
            )
    }
}

@Composable
private fun MemoMenu(app: AppState, memo: MemoDetail, open: Boolean, onDismiss: () -> Unit, onDialog: (String) -> Unit) {
    val s = memo.summary
    DropdownMenu(open, onDismiss) {
        DropdownMenuItem({ Text(if (s.pinned) "Unpin" else "Pin") }, {
            onDismiss()
            app.run { app.backend.setState(memo.id, !s.pinned, s.archived) }
        })
        DropdownMenuItem({ Text(if (s.archived) "Move out of the archive" else "Archive") }, {
            onDismiss()
            app.run {
                app.backend.setState(memo.id, false, !s.archived)
                if (!s.archived) app.back()
            }
        })
        DropdownMenuItem({ Text(if (memo.own) "Share" else "Members") }, {
            onDismiss()
            onDialog("share")
        })
        DropdownMenuItem({ Text("History") }, {
            onDismiss()
            onDialog("history")
        })
        if (s.pushError == "forbidden" || s.pushError == "older_key" || s.undecoded == "newer_format") {
            DropdownMenuItem({ Text("Save as a private copy") }, {
                onDismiss()
                app.run { app.replace(Screen.Memo(app.backend.saveAsCopy(memo.id))) }
            })
        }
        if (memo.own) {
            DropdownMenuItem({ Text("Delete", color = MaterialTheme.colorScheme.error) }, {
                onDismiss()
                onDialog("delete")
            })
        } else {
            DropdownMenuItem({ Text("Leave", color = MaterialTheme.colorScheme.error) }, {
                onDismiss()
                onDialog("leave")
            })
        }
    }
}

/** Picks a memo to link to: search by text, archived memos included. */
@Composable
private fun LinkDialog(app: AppState, exclude: String, onClose: () -> Unit, onPick: (MemoSummary) -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<MemoSummary>>(emptyList()) }
    LaunchedEffect(query) {
        delay(150)
        try {
            results =
                (app.backend.list(MemoFilter(query = query)) + app.backend.list(MemoFilter(query = query, archived = true)))
                    .filter { it.id != exclude }.take(50)
        } catch (e: BackendException) {
            app.error(e)
        }
    }
    Sheet("Link to a memo", onClose) {
        OutlinedTextField(query, { query = it }, placeholder = { Text("Search") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (results.isEmpty()) Text("Nothing matches.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (memo in results) {
            Text(
                memo.title.ifEmpty { "Untitled" } + if (memo.archived) " · archived" else "",
                maxLines = 1,
                modifier = Modifier.fillMaxWidth().clickable { onPick(memo) }.padding(vertical = 8.dp),
            )
        }
    }
}

@Composable
fun Message(text: String, modifier: Modifier = Modifier) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.padding(16.dp))
}

@Composable
private fun Notice(text: String, warn: Boolean = true) {
    Surface(
        color = if (warn) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
    }
}

@Composable
private fun Notices(app: AppState, memo: MemoDetail) {
    val s = memo.summary
    when (s.undecoded) {
        "missing_key" -> Notice("Waiting for memo key. Try syncing again.", warn = false)
        "undecryptable" -> Notice("Cannot decrypt this memo.")
        "newer_format" -> Notice("Saved by a newer version of memo. Read-only here.")
    }
    when (s.pushError) {
        "forbidden" -> Notice("You no longer have edit access. Save your changes as a copy.")
        "invalid" -> Notice("Server rejected this change. Edit the memo to retry.")
        "quota_exceeded" -> Notice("Storage quota full. Changes are saved locally only.")
        "older_key" -> {
            val until = if (memo.own) "the next sync" else "its owner syncs"
            Notice("Server lost this memo's newest key. Changes are saved locally until $until.")
        }
    }
    if (!s.writable && s.pushError == null && s.undecoded == null && !memo.own) {
        Notice("Read-only.", warn = false)
    }
}

@Composable
private fun Footer(app: AppState, memo: MemoDetail) {
    val owner = memo.members.find { it.userId == memo.summary.ownerId }?.username
    val author =
        memo.updatedBy?.takeIf { memo.members.size > 1 }?.let { by ->
            memo.members.find { it.userId == by }?.let { if (it.trust == "me") "you" else it.username }
        }
    val lines =
        buildList {
            add("Edited ${app.platform.dateTime(memo.summary.updatedAt)}" + (author?.let { " by $it" } ?: ""))
            add("Created ${app.platform.dateTime(memo.summary.createdAt)}")
            if (!memo.own && owner != null) add("Owned by $owner")
            if (memo.members.size > 1) add("Shared with ${memo.members.size - 1}")
            if (memo.summary.dirty) add("Not synced yet")
        }
    for (line in lines) Text(line, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ConflictView(app: AppState, memo: MemoDetail) {
    val theirs = memo.conflictWith ?: return
    var merging by remember { mutableStateOf(false) }
    var merged by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun resolve(body: String) {
        busy = true
        app.scope.launch {
            try {
                app.backend.resolve(memo.id, body)
            } catch (e: BackendException) {
                app.error(e)
            } finally {
                busy = false
            }
        }
    }

    Notice("Conflicting edits to this memo. Choose a version to keep or merge them.")
    if (merging) {
        OutlinedTextField(
            merged,
            { merged = it },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ resolve(merged) }, enabled = !busy) { Text("Save merged") }
            OutlinedButton({ merging = false }) { Text("Back") }
        }
        return
    }
    val ctx = RenderContext(app, memo.id, memo.attachments, null)
    Text("This device", style = MaterialTheme.typography.titleSmall)
    Markdown(ctx, memo.body)
    Button({ resolve(memo.body) }, enabled = !busy) { Text("Keep this version") }
    HorizontalDivider()
    Text("Other version · ${app.platform.relative(theirs.editedAt)}", style = MaterialTheme.typography.titleSmall)
    Markdown(ctx, theirs.body)
    Button({ resolve(theirs.body) }, enabled = !busy) { Text("Keep this version") }
    OutlinedButton({
        merged = "${memo.body.trimEnd()}\n\n---\n\n${theirs.body.trimStart()}"
        merging = true
    }) { Text("Merge manually") }
}
