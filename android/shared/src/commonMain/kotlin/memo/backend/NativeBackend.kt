package memo.backend

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.math.min
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import memo.ui.Backend
import memo.ui.BackendException
import memo.ui.Block
import memo.ui.Contact
import memo.ui.Device
import memo.ui.Me
import memo.ui.MemoDetail
import memo.ui.MemoFilter
import memo.ui.MemoSummary
import memo.ui.RevisionInfo
import memo.ui.SavedFilter
import memo.ui.Session
import memo.ui.Stats
import memo.ui.SyncEvent
import memo.ui.SyncStatus
import memo.ui.TagCount
import memo.ui.errorText

const val MAX_IMAGE = 25 * 1024 * 1024
const val DOWNSCALE_SIDE = 2560
const val THUMB_SIDE = 512
/** Below this, the original doubles as its own thumbnail. */
const val THUMB_MIN_BYTES = 256 * 1024

private const val EDIT_DELAY = 2_000L
private const val PERIODIC = 5 * 60_000L
private const val MAX_BACKOFF = 5 * 60_000L
/** Downloaded image blobs kept on the device (`docs/sync.md#attachments-transfer`). */
private const val BLOB_CACHE = 1L shl 30

data class StoredAccount(
    val server: String,
    val username: String,
    val userId: String,
    val token: String,
    val secrets: JsonObj,
)

data class HttpResponse(val status: Int, val body: ByteArray, val reason: String? = null) {
    val text: String get() = body.decodeToString()

    fun jsonObj(): JsonObj =
        try {
            Json.parseObj(text)
        } catch (_: JsonException) {
            throw BackendException("bad_server", "Unexpected server response.")
        }

    fun jsonArr(): JsonArr =
        try {
            Json.parseArr(text)
        } catch (_: JsonException) {
            throw BackendException("bad_server", "Unexpected server response.")
        }
}

class EncodedImage(val mime: String, val width: Int, val height: Int, val bytes: ByteArray)

class PreparedImage(val image: EncodedImage, val thumb: EncodedImage?)

class CleanedImage(val encoded: EncodedImage, val orientation: Int)

/** Platform services required by [NativeBackend] on Android and iOS. */
interface NativeHost {
    val dbDir: String
    val deviceName: String
    val deviceKind: String
    val clientHeader: String
    val ioDispatcher: CoroutineDispatcher

    var downscale: Boolean
    var theme: String

    fun callNative(request: ByteArray, data: ByteArray?): ByteArray

    fun nowMs(): Long

    fun nextDayStartMs(dayStartMs: Long): Long

    fun logError(message: String, error: Throwable)

    fun readAccount(): StoredAccount?

    fun writeAccount(account: StoredAccount)

    fun deleteAccount()

    suspend fun httpCall(
        url: String,
        method: String,
        token: String?,
        body: ByteArray?,
        contentType: String,
    ): HttpResponse

    fun decodeBitmap(bytes: ByteArray): ImageBitmap?

    fun readImageInput(reference: String, maxBytes: Int): ByteArray

    fun prepareImage(input: ByteArray, maxSide: Int?, clean: (ByteArray) -> CleanedImage): PreparedImage

    fun watchNetwork(onAvailable: () -> Unit)

    fun scheduleBackgroundSync(soon: Boolean)

    fun cancelBackgroundSync()
}

private class ApiClient(private val host: NativeHost, server: String, val token: String? = null) {
    val server = normalizeServer(server)
    private val base = "${this.server}/api/v1"

    suspend fun call(
        method: String,
        path: String,
        body: ByteArray? = null,
        type: String = "application/json",
    ): HttpResponse {
        val response = host.httpCall("$base$path", method, token, body, type)
        if (response.status >= 300) throw apiError(response)
        return response
    }

    suspend fun json(method: String, path: String, body: JsonObj? = null): HttpResponse =
        call(method, path, body?.stringify()?.encodeToByteArray())

    private fun apiError(response: HttpResponse): BackendException {
        try {
            val err = Json.parseObj(response.text).reqObj("error")
            return BackendException(err.reqStr("code"), err.reqStr("message"), response.status)
        } catch (_: JsonException) {
            return BackendException("http_${response.status}", response.reason ?: "HTTP ${response.status}", response.status)
        }
    }
}

fun normalizeServer(server: String): String {
    val trimmed = server.trim().trimEnd('/')
    return if (trimmed.contains("://")) trimmed else "https://$trimmed"
}

private fun encodeUriComponent(s: String): String {
    val bytes = s.encodeToByteArray()
    val out = StringBuilder(bytes.size)
    val hex = "0123456789ABCDEF"
    for (b in bytes) {
        val u = b.toInt() and 0xff
        val ch = u.toChar()
        if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
            out.append(ch)
        } else {
            out.append('%')
            out.append(hex[u ushr 4])
            out.append(hex[u and 0x0f])
        }
    }
    return out.toString()
}

/**
 * Offline-first native backend shared by Android and iOS: wraps `memo-core` over [CoreBridge],
 * HTTP API calls, sync scheduling, and attachment caching (`docs/sync.md#when-sync-runs`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NativeBackend(private val host: NativeHost) : Backend {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** `memo-core` calls, serialized one at a time. */
    private val coreDispatcher = host.ioDispatcher.limitedParallelism(1)
    private val bridge = CoreBridge(host::callNative)

    private var account: StoredAccount? = null
    private var apiClient: ApiClient? = null
    /** Registered or recovered: waits for the recovery key to be confirmed. */
    private var onboarding: StoredAccount? = null
    private var foreground = false

    override val session = MutableStateFlow<Session>(Session.Starting)
    override val sync = MutableStateFlow(SyncStatus())
    override val version = MutableStateFlow(0L)
    override val events = MutableSharedFlow<List<SyncEvent>>(extraBufferCapacity = 16)

    override var downscale: Boolean
        get() = host.downscale
        set(value) {
            host.downscale = value
        }

    override var theme: String
        get() = host.theme
        set(value) {
            host.theme = value
        }

    // Declared before `init`, which starts the sync loop.
    private val requests = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
    private var scheduled: Job? = null
    private var failures = 0
    private val downloadsMutex = Mutex()
    private val downloads = mutableMapOf<String, Deferred<Unit>>()

    init {
        scope.launch {
            withContext(coreDispatcher) {
                bridge.call("init", "dir" to host.dbDir)
                host.readAccount()?.let { saved ->
                    try {
                        open(saved, bridge.call("open", "secrets" to saved.secrets).obj)
                    } catch (_: BackendException) {
                        null
                    }
                }
            } ?: run { session.value = Session.SignedOut }
            if (account != null) syncQuietly()
        }
        scope.launch { syncLoop() }
        host.watchNetwork {
            if (foreground && failures > 0) poke()
        }
    }

    private suspend fun <T> core(block: () -> T): T = withContext(coreDispatcher) { block() }

    private suspend fun <T> io(block: () -> T): T = withContext(host.ioDispatcher) { block() }

    private fun api(): ApiClient = apiClient ?: throw BackendException("locked", "Sign in first.")

    private fun now(): Long = host.nowMs()

    private fun device(): JsonObj = jsonObj("name" to host.deviceName, "kind" to host.deviceKind)

    private fun cleanImage(bytes: ByteArray): CleanedImage {
        val reply = bridge.call("clean_image", data = bytes)
        val meta = reply.obj
        return CleanedImage(
            EncodedImage(meta.reqStr("mime"), meta.reqInt("width"), meta.reqInt("height"), reply.data ?: ByteArray(0)),
            meta.reqInt("orientation"),
        )
    }

    // ---- Session ----

    private fun open(saved: StoredAccount, opened: JsonObj): StoredAccount {
        val next = saved.copy(secrets = opened.reqObj("secrets"))
        account = next
        apiClient = ApiClient(host, next.server, next.token)
        session.value = Session.Unlocked(next.server, next.username, next.userId, opened.reqStr("fingerprint"))
        return next
    }

    private suspend fun signIn(server: ApiClient, username: String, token: String, opened: JsonObj, confirm: String?) {
        val next =
            StoredAccount(server.server, username.trim().lowercase(), opened.reqStr("user_id"), token, opened.reqObj("secrets"))
        core { host.writeAccount(next) }
        if (confirm != null) {
            account = next
            apiClient = ApiClient(host, next.server, next.token)
            onboarding = next
            session.value = Session.Onboarding(confirm)
        } else {
            core { open(next, opened) }
            version.update { it + 1 }
            scope.launch { syncQuietly() }
        }
    }

    private suspend fun prelogin(server: ApiClient, username: String): JsonObj =
        server.json("POST", "/auth/prelogin", jsonObj("username" to username.trim())).jsonObj()

    override suspend fun login(server: String, username: String, password: String) {
        val api = ApiClient(host, server)
        val prelogin = prelogin(api, username)
        val request = core {
            bridge.call("login_start", "password" to password, "prelogin" to prelogin, "username" to username, "device" to device()).obj
        }
        val response = api.json("POST", "/auth/login", request).jsonObj()
        val opened = core { bridge.call("login_finish", "response" to response).obj }
        signIn(api, username, response.reqStr("token"), opened, confirm = null)
    }

    override suspend fun register(server: String, username: String, password: String, invite: String): String {
        val api = ApiClient(host, server)
        val started = core {
            bridge.call(
                "register_start",
                "password" to password,
                "username" to username,
                "invite" to invite,
                "device" to device(),
            ).obj
        }
        val response = api.json("POST", "/auth/register", started.reqObj("request")).jsonObj()
        val opened = core { bridge.call("register_finish").obj }
        val key = started.reqStr("recovery_key")
        signIn(api, username, response.reqStr("token"), opened, confirm = key)
        return key
    }

    override suspend fun recover(server: String, username: String, recoveryKey: String, newPassword: String): String {
        val api = ApiClient(host, server)
        val request = core { bridge.call("recover_start", "recovery_key" to recoveryKey, "username" to username).obj }
        val response = api.json("POST", "/auth/recover", request).jsonObj()
        val completed = core {
            bridge.call("recover_complete", "response" to response, "new_password" to newPassword, "device" to device()).obj
        }
        val done = api.json("POST", "/auth/recover/complete", completed.reqObj("request")).jsonObj()
        val opened = core { bridge.call("recover_finish").obj }
        val key = completed.reqStr("recovery_key")
        signIn(api, username, done.reqStr("token"), opened, confirm = key)
        return key
    }

    override suspend fun finishOnboarding() {
        val saved = onboarding ?: throw BackendException("not_found", "Nothing to finish.")
        onboarding = null
        core { open(saved, bridge.call("open", "secrets" to saved.secrets).obj) }
        version.update { it + 1 }
        scope.launch { syncQuietly() }
    }

    override suspend fun logout() {
        val api = apiClient
        if (api != null) {
            try {
                api.call("POST", "/auth/logout")
            } catch (_: Throwable) {}
        }
        wipe()
    }

    private suspend fun wipe() {
        val userId = account?.userId
        core {
            if (userId != null) bridge.call("forget", "user_id" to userId) else bridge.call("close")
            host.deleteAccount()
        }
        account = null
        apiClient = null
        onboarding = null
        scheduled?.cancel()
        host.cancelBackgroundSync()
        sync.value = SyncStatus()
        session.value = Session.SignedOut
    }

    override suspend fun passwordProblem(password: String): String? = core {
        bridge.call("password_problem", "password" to password).let { if (it.isNull) null else it.string }
    }

    // ---- Sync ----

    private suspend fun requestSync() {
        val done = CompletableDeferred<Unit>()
        requests.send(done)
        done.await()
    }

    private suspend fun syncQuietly() {
        try {
            requestSync()
        } catch (_: BackendException) {
            // Shown in `sync`.
        }
    }

    private suspend fun syncLoop() {
        while (true) {
            val waiting = mutableListOf(requests.receive())
            while (true) waiting.add(requests.tryReceive().getOrNull() ?: break)
            val error =
                try {
                    syncRound()
                    null
                } catch (e: BackendException) {
                    e
                } catch (e: Exception) {
                    host.logError("sync failed", e)
                    BackendException("internal", e.toString())
                }
            waiting.forEach { if (error == null) it.complete(Unit) else it.completeExceptionally(error) }
        }
    }

    private fun schedule(delayMs: Long) {
        if (account == null) return
        scheduled?.cancel()
        scheduled = scope.launch {
            delay(delayMs)
            syncQuietly()
        }
    }

    private suspend fun syncRound() {
        if (account == null || session.value !is Session.Unlocked) return
        scheduled?.cancel()
        sync.update { it.copy(syncing = true) }
        try {
            val found = syncOnce()
            failures = 0
            sync.update { it.copy(last = now(), error = null) }
            if (found.isNotEmpty()) events.emit(found)
            version.update { it + 1 }
            if (foreground) schedule(PERIODIC)
        } catch (e: BackendException) {
            if (e.code == "unauthenticated") {
                wipe()
                events.emit(listOf(SyncEvent("signed_out")))
                return
            }
            failures++
            sync.update { it.copy(error = errorText(e)) }
            if (foreground) schedule(min(MAX_BACKOFF, 5_000L shl (failures - 1).coerceAtMost(10)))
            throw e
        } finally {
            val unsynced = account != null && runCatching { core { bridge.call("has_unsynced").bool } }.getOrDefault(false)
            sync.update { it.copy(syncing = false, unsynced = unsynced) }
        }
    }

    private suspend fun syncOnce(): List<SyncEvent> {
        val api = api()
        // Passed on as they are: a page of changes can have several MB.
        var body = core { bridge.call("sync_start", "now" to now()).data }
        val found = mutableListOf<SyncEvent>()
        try {
            while (body != null) {
                val response = api.call("POST", "/sync", body).body
                body = core { bridge.call("sync_handle", data = response).data }
            }
        } finally {
            core { bridge.call("sync_finish").array }.let { list -> found += list.mapObjects { it.toEvent() } }
        }
        for (rotation in core { bridge.call("pending_rotations").array }.mapObjects { it }) {
            try {
                api.json("POST", "/memos/${rotation.reqStr("memo_id")}/revoke", rotation.reqObj("request"))
                requests.trySend(CompletableDeferred())
            } catch (_: BackendException) {
                // A key the restored server lost: the memo says so and the next sync tries again.
            }
        }
        val uploads = core { bridge.call("pending_uploads").array }
        for (upload in uploads.mapObjects { it }) {
            val id = upload.reqStr("attachment_id")
            val kind = upload.reqStr("kind")
            val blob = core { bridge.call("blob", "attachment_id" to id, "kind" to kind).data } ?: continue
            try {
                val memoId = upload.reqStr("memo_id")
                api.call("PUT", "/memos/$memoId/attachments/$id/$kind", blob, "application/octet-stream")
                core { bridge.call("upload_done", "attachment_id" to id, "kind" to kind) }
            } catch (e: BackendException) {
                if (e.code == "too_large" || e.code == "quota_exceeded") {
                    found += SyncEvent("push_rejected", memoId = upload.reqStr("memo_id"), reason = "quota_exceeded")
                    continue
                }
                throw e
            }
        }
        core { bridge.call("trim_blobs", "budget" to BLOB_CACHE) }
        return found.filter { it.type != "rollback" }
    }

    override suspend fun sync() = requestSync()

    override fun poke() {
        if (account != null) schedule(0)
    }

    /** The app came to the foreground or went to the background. */
    fun setForeground(value: Boolean) {
        foreground = value
        if (value) {
            poke()
        } else {
            scheduled?.cancel()
            if (account != null) host.scheduleBackgroundSync(soon = sync.value.unsynced)
        }
    }

    /** For the background worker. False if it should be retried later. */
    suspend fun syncInBackground(): Boolean {
        if (account == null) return true
        return try {
            requestSync()
            true
        } catch (_: BackendException) {
            false
        }
    }

    private suspend fun edited() {
        version.update { it + 1 }
        val unsynced = core { bridge.call("has_unsynced").bool }
        sync.update { it.copy(unsynced = unsynced) }
        if (sync.value.syncing) requests.trySend(CompletableDeferred()) else schedule(EDIT_DELAY)
    }

    // ---- Memos ----

    override suspend fun list(filter: MemoFilter): List<MemoSummary> = core {
        bridge.call("memo_list", "filter" to filterJson(filter)).array.mapObjects { it.toSummary() }
    }

    private fun filterJson(filter: MemoFilter): JsonObj {
        val nextDay = filter.day?.let { host.nextDayStartMs(it) }
        return jsonObj(
            "query" to filter.query,
            "tag" to filter.tag,
            "archived" to filter.archived,
            "has" to JsonArr(filter.has),
            "created_from" to filter.day,
            "created_before" to nextDay,
        )
    }

    override suspend fun tags(): List<TagCount> = core { bridge.call("tag_counts").array.mapObjects { it.toTagCount() } }

    override suspend fun activity(): List<Long> = core { bridge.call("activity").array.longs() }

    override suspend fun stats(): Stats = core { bridge.call("stats").obj.toStats() }

    override suspend fun savedFilters(): List<SavedFilter> = core {
        bridge.call("saved_filters").array.mapObjects { it.toSavedFilter() }
    }

    override suspend fun saveFilter(name: String, filter: MemoFilter): String {
        val id = core { bridge.call("save_filter", "name" to name, "filter" to filterJson(filter)).string }
        edited()
        return id
    }

    override suspend fun deleteFilter(id: String) {
        core { bridge.call("delete_filter", "filter_id" to id) }
        edited()
    }

    override suspend fun memo(id: String): MemoDetail = core { bridge.call("memo_detail", "memo_id" to id).obj.toDetail() }

    override suspend fun render(body: String): List<Block> = core {
        bridge.call("render", "body" to body).array.mapObjects { it.toBlock() }
    }

    private suspend fun attachmentBytes(memoId: String, attachmentId: String, kind: String): ByteArray? {
        val local = core { bridge.call("attachment", "memo_id" to memoId, "attachment_id" to attachmentId, "kind" to kind).data }
        if (local != null) return local
        val key = "$attachmentId/$kind"
        val download =
            downloadsMutex.withLock {
                // In the backend's scope: others may wait for it when this caller is gone.
                downloads.getOrPut(key) {
                    scope.async {
                        try {
                            val envelope = api().call("GET", "/attachments/$attachmentId/$kind").body
                            core { bridge.call("put_blob", "attachment_id" to attachmentId, "kind" to kind, data = envelope) }
                            Unit
                        } finally {
                            downloadsMutex.withLock { downloads.remove(key) }
                        }
                    }
                }
            }
        try {
            download.await()
        } catch (e: BackendException) {
            if (e.code == "not_found") return null
            throw e
        }
        return core { bridge.call("attachment", "memo_id" to memoId, "attachment_id" to attachmentId, "kind" to kind).data }
            ?: throw BackendException("decrypt", "The image cannot be decrypted.")
    }

    override suspend fun image(memoId: String, attachmentId: String, kind: String): ImageBitmap? {
        val bytes = attachmentBytes(memoId, attachmentId, kind) ?: return null
        val view = memo(memoId).attachments.find { it.id == attachmentId }
        val mime = if (kind == "thumbnail") view?.thumb?.mime else view?.mime
        val renderable = mime != null && core { bridge.call("renderable", "mime" to mime, data = bytes).bool }
        if (!renderable) throw BackendException("bad_image", "This attachment is not an image that can be shown.")
        return io { host.decodeBitmap(bytes) }
            ?: throw BackendException("bad_image", "The image cannot be decoded.")
    }

    override suspend fun create(body: String): String =
        core { bridge.call("create", "body" to body, "now" to now()).string }.also { edited() }

    override suspend fun edit(id: String, base: String, body: String, prune: Boolean): Boolean =
        core {
            bridge.call("edit", "memo_id" to id, "base" to base, "body" to body, "now" to now(), "prune" to prune).bool
        }.also { edited() }

    override suspend fun toggleTask(id: String, offset: Int): Boolean {
        val done = core { bridge.call("toggle_task", "memo_id" to id, "offset" to offset, "now" to now()).bool }
        if (done) edited()
        return done
    }

    override suspend fun remove(id: String) {
        core { bridge.call("delete", "memo_id" to id) }
        edited()
    }

    override suspend fun setState(id: String, pinned: Boolean, archived: Boolean) {
        core { bridge.call("set_state", "memo_id" to id, "pinned" to pinned, "archived" to archived) }
        edited()
    }

    override suspend fun resolve(id: String, body: String) {
        core { bridge.call("resolve", "memo_id" to id, "body" to body, "now" to now()) }
        edited()
    }

    override suspend fun saveAsCopy(id: String): String =
        core { bridge.call("save_as_copy", "memo_id" to id, "now" to now()).string }.also { edited() }

    override suspend fun attachImage(memoId: String, image: String): String {
        val input = io { host.readImageInput(image, MAX_IMAGE) }
        val prepared = withContext(Dispatchers.Default) {
            host.prepareImage(input, if (downscale) DOWNSCALE_SIDE else null, ::cleanImage)
        }
        val image0 = prepared.image
        val thumb = prepared.thumb
        val data = if (thumb != null) image0.bytes + thumb.bytes else image0.bytes
        val thumbMeta = thumb?.let { jsonObj("mime" to it.mime, "width" to it.width, "height" to it.height) }
        val id = core {
            bridge.call(
                "add_attachment",
                "memo_id" to memoId,
                "mime" to image0.mime,
                "width" to image0.width,
                "height" to image0.height,
                "size" to image0.bytes.size,
                "thumb" to thumbMeta,
                data = data,
            ).string
        }
        edited()
        return id
    }

    // ---- Revisions ----

    override suspend fun revisions(id: String): List<RevisionInfo> =
        api().call("GET", "/memos/$id/revisions").jsonArr().mapObjects { it.toRevision() }

    private suspend fun fetchRevision(id: String, version: Long): JsonObj =
        api().call("GET", "/memos/$id/revisions/$version").jsonObj()

    override suspend fun revision(id: String, version: Long): String {
        val revision = fetchRevision(id, version)
        return core { bridge.call("open_revision", "memo_id" to id, "revision" to revision).string }
    }

    override suspend fun restoreRevision(id: String, version: Long) {
        val revision = fetchRevision(id, version)
        core { bridge.call("restore_revision", "memo_id" to id, "revision" to revision, "now" to now()) }
        edited()
    }

    // ---- Sharing ----

    private fun Contact.toUserInfo() = jsonObj("user_id" to userId, "username" to username, "public_key" to publicKey)

    override suspend fun lookupUser(username: String): Contact {
        val name = encodeUriComponent(username.trim())
        val user = api().call("GET", "/users/lookup?username=$name").jsonObj()
        val trust = core { bridge.call("contact_trust", "username" to username, "user" to user).obj }
        return Contact(
            user.reqStr("user_id"),
            user.reqStr("username"),
            user.reqStr("public_key"),
            trust.reqStr("trust"),
            trust.reqStr("fingerprint"),
        )
    }

    override suspend fun share(memoId: String, user: Contact, permission: String) {
        requestSync()
        val request = core {
            bridge.call(
                "prepare_share",
                "memo_id" to memoId,
                "user" to user.toUserInfo(),
                "permission" to permission,
                "now" to now(),
            ).obj
        }
        api().json("POST", "/memos/$memoId/members", request)
        syncQuietly()
    }

    override suspend fun setPermission(memoId: String, userId: String, permission: String) {
        api().json("PATCH", "/memos/$memoId/members/$userId", jsonObj("permission" to permission))
        syncQuietly()
    }

    override suspend fun revoke(memoId: String, userIds: List<String>) {
        var attempt = 0
        while (true) {
            requestSync()
            val request = core { bridge.call("prepare_revoke", "memo_id" to memoId, "user_ids" to JsonArr(userIds)).obj }
            try {
                val response = api().json("POST", "/memos/$memoId/revoke", request).jsonObj()
                core { bridge.call("apply_revoke", "memo_id" to memoId, "response" to response) }
                break
            } catch (e: BackendException) {
                if (e.code != "conflict" || attempt++ >= 2) throw e
            }
        }
        syncQuietly()
    }

    override suspend fun leave(memoId: String) {
        api().call("DELETE", "/memos/$memoId/members/me")
        syncQuietly()
    }

    override suspend fun verifyContact(userId: String) {
        core { bridge.call("verify_contact", "user_id" to userId) }
        edited()
    }

    // ---- Account ----

    override suspend fun me(): Me = api().call("GET", "/me").jsonObj().toMe()

    override suspend fun devices(): List<Device> = api().call("GET", "/devices").jsonArr().mapObjects { it.toDevice() }

    override suspend fun removeDevice(id: String) {
        api().call("DELETE", "/devices/$id")
    }

    private suspend fun ownPrelogin(): JsonObj {
        val username = account?.username ?: throw BackendException("locked", "Sign in first.")
        return prelogin(api(), username)
    }

    override suspend fun changePassword(current: String, next: String, revokeOthers: Boolean) {
        val prelogin = ownPrelogin()
        val request = core {
            bridge.call(
                "password_change",
                "current_password" to current,
                "prelogin" to prelogin,
                "new_password" to next,
                "revoke_other_devices" to revokeOthers,
            ).obj
        }
        api().json("POST", "/auth/password", request)
    }

    override suspend fun deleteAccount(password: String) {
        val prelogin = ownPrelogin()
        val request = core { bridge.call("delete_account", "password" to password, "prelogin" to prelogin).obj }
        api().json("DELETE", "/me", request)
        wipe()
    }

    // ---- Export ----

    private fun extension(mime: String) =
        mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp", "image/gif" to "gif")[mime] ?: "bin"

    private fun fileName(title: String, id: String): String {
        val slug = title.replace(Regex("[\\\\/:*?\"<>|#\\u0000-\\u001f]"), "").trim().take(60)
            .trimEnd { it.isHighSurrogate() } // half of an emoji, which cannot be encoded
        return "${slug.ifEmpty { "untitled" }} (${id.takeLast(8)})"
    }

    private fun linkExported(body: String, paths: Map<String, String>, up: String): String =
        Regex("\\(memo:([0-9a-f-]{36})|<memo:([0-9a-f-]{36})>").replace(body) { match ->
            val inline = match.groupValues[1].ifEmpty { null }
            val path = paths[inline ?: match.groupValues[2]] ?: return@replace match.value
            val target = up + path.split("/").joinToString("/") { part -> encodeUriComponent(part) }
            val name = path.substringAfterLast('/').removeSuffix(".md").replace(Regex("[\\[\\]]")) { "\\${it.value}" }
            if (inline != null) "($target" else "[$name]($target)"
        }

    override suspend fun exportAll(): ByteArray {
        val all = list(MemoFilter()) + list(MemoFilter(archived = true))
        val paths = all.associate { it.id to "${if (it.archived) "archive/" else ""}${fileName(it.title, it.id)}.md" }
        val entries = mutableListOf<ZipEntryData>()
        val seenImages = mutableSetOf<String>()
        for (summary in all) {
            val detail = memo(summary.id)
            val up = if (summary.archived) "../" else ""
            var body = linkExported(detail.body, paths, up)
            for (a in detail.attachments) {
                val name = "images/${a.id}.${extension(a.mime)}"
                val bytes = runCatching { attachmentBytes(detail.id, a.id, "original") }.getOrNull() ?: continue
                if (seenImages.add(name)) entries.add(ZipEntryData(name, bytes))
                body = body.replace("attachment:${a.id}", up + name)
            }
            entries.add(ZipEntryData(paths.getValue(summary.id), body.encodeToByteArray()))
        }
        return writeZip(entries)
    }
}
