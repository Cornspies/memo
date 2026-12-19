package memo.backend

import memo.ui.AttachmentView
import memo.ui.Block
import memo.ui.CodeSpan
import memo.ui.ConflictWith
import memo.ui.Device
import memo.ui.Inline
import memo.ui.ListItem
import memo.ui.Me
import memo.ui.MemberView
import memo.ui.MemoDetail
import memo.ui.MemoLink
import memo.ui.MemoSummary
import memo.ui.RevisionInfo
import memo.ui.SavedFilter
import memo.ui.Stats
import memo.ui.SyncEvent
import memo.ui.TagCount
import memo.ui.Task
import memo.ui.ThumbRef

// JSON decoders for `memo-core` and API responses, shared by Android and iOS.

fun JsonObj.toSummary() =
    MemoSummary(
        id = reqStr("id"),
        ownerId = reqStr("owner_id"),
        title = reqStr("title"),
        preview = reqStr("preview"),
        tags = reqArr("tags").strings(),
        pinned = reqBool("pinned"),
        archived = reqBool("archived"),
        shared = reqBool("shared"),
        writable = reqBool("writable"),
        createdAt = reqLong("created_at"),
        updatedAt = reqLong("updated_at"),
        dirty = reqBool("dirty"),
        conflict = reqBool("conflict"),
        undecoded = str("undecoded"),
        pushError = str("push_error"),
        images = reqInt("images"),
    )

fun JsonObj.toDetail() =
    MemoDetail(
        summary = toSummary(),
        body = reqStr("body"),
        editedAt = reqLong("edited_at"),
        serverVersion = reqLong("server_version"),
        updatedBy = str("updated_by"),
        own = reqBool("own"),
        members =
            reqArr("members").mapObjects {
                MemberView(
                    it.reqStr("user_id"),
                    it.reqStr("username"),
                    it.reqStr("permission"),
                    it.reqStr("trust"),
                    it.reqStr("fingerprint"),
                    it.reqBool("unconfirmed"),
                )
            },
        attachments =
            reqArr("attachments").mapObjects {
                AttachmentView(
                    id = it.reqStr("id"),
                    mime = it.reqStr("mime"),
                    size = it.reqLong("size"),
                    width = it.reqInt("width"),
                    height = it.reqInt("height"),
                    thumb =
                        it.optObj("thumb")?.let { t ->
                            ThumbRef(t.reqStr("mime"), t.reqInt("width"), t.reqInt("height"))
                        },
                    available = it.reqBool("available"),
                    thumbAvailable = it.reqBool("thumb_available"),
                )
            },
        conflictWith =
            optObj("conflict_with")?.let {
                ConflictWith(it.reqStr("body"), it.reqLong("version"), it.reqLong("edited_at"))
            },
        linkedFrom = reqArr("linked_from").mapObjects { MemoLink(it.reqStr("id"), it.reqStr("title")) },
    )

fun JsonObj.toSavedFilter() =
    SavedFilter(
        id = reqStr("id"),
        name = reqStr("name"),
        query = reqStr("query"),
        tag = str("tag"),
        has = reqArr("has").strings(),
    )

fun JsonObj.toStats() =
    Stats(
        memos = reqInt("memos"),
        archived = reqInt("archived"),
        words = reqInt("words"),
        tags = reqInt("tags"),
        images = reqInt("images"),
        openTasks = reqInt("open_tasks"),
        doneTasks = reqInt("done_tasks"),
        shared = reqInt("shared"),
        since = optLong("since"),
    )

fun JsonObj.toTagCount() = TagCount(reqStr("tag"), reqInt("count"))

fun JsonObj.toMe() =
    Me(
        userId = reqStr("user_id"),
        username = reqStr("username"),
        role = reqStr("role"),
        quotaBytes = reqLong("quota_bytes"),
        usedBytes = reqLong("used_bytes"),
        createdAt = reqLong("created_at"),
    )

fun JsonObj.toDevice() =
    Device(
        id = reqStr("id"),
        name = reqStr("name"),
        kind = reqStr("kind"),
        createdAt = reqLong("created_at"),
        lastSeenAt = reqLong("last_seen_at"),
        current = reqBool("current"),
    )

fun JsonObj.toRevision() =
    RevisionInfo(
        version = reqLong("version"),
        keyVersion = reqInt("key_version"),
        updatedBy = str("updated_by"),
        updatedAt = reqLong("updated_at"),
        size = reqLong("size"),
    )

fun JsonObj.toEvent() =
    SyncEvent(
        type = reqStr("type"),
        memoId = str("memo_id") ?: str("original"),
        copy = str("copy"),
        reason = str("reason"),
        userId = str("user_id"),
    )

fun JsonObj.toBlock(): Block {
    val from = optInt("from")
    val to = optInt("to")
    return when (reqStr("type")) {
        "paragraph" -> Block.Paragraph(reqArr("content").mapObjects { it.toInline() }, from, to)
        "heading" -> Block.Heading(reqInt("level"), reqArr("content").mapObjects { it.toInline() }, from, to)
        "quote" -> Block.Quote(reqArr("blocks").mapObjects { it.toBlock() }, from, to)
        "list" ->
            Block.ListBlock(
                optLong("start"),
                reqArr("items").mapObjects { item ->
                    ListItem(
                        item.optObj("task")?.let { Task(it.reqBool("checked"), it.reqInt("offset")) },
                        item.reqArr("blocks").mapObjects { it.toBlock() },
                    )
                },
                from,
                to,
            )
        "code" ->
            Block.Code(
                reqStr("text"),
                optArr("spans")?.mapObjects { CodeSpan(it.reqStr("text"), it.str("token")) } ?: emptyList(),
                optArr("lines")?.ints() ?: emptyList(),
                from,
                to,
            )
        "table" -> {
            fun cells(row: JsonArr) = row.arrays().map { cell -> cell.mapObjects { it.toInline() } }
            Block.Table(
                cells(reqArr("head")),
                reqArr("rows").arrays().map { cells(it) },
                from,
                to,
            )
        }
        else -> Block.Rule(from, to)
    }
}

fun JsonObj.toInline(): Inline {
    val from = optInt("from")
    val to = optInt("to")
    return when (reqStr("type")) {
        "tag" -> Inline.Tag(reqStr("name"), reqStr("tag"), from, to)
        "break" -> Inline.Break(from, to)
        "image" -> Inline.Image(reqStr("attachment"), reqStr("alt"), from, to)
        else ->
            Inline.Text(
                text = reqStr("text"),
                bold = optBool("bold"),
                italic = optBool("italic"),
                strike = optBool("strike"),
                code = optBool("code"),
                link = str("link"),
                from = from,
                to = to,
            )
    }
}
