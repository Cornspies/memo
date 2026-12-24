package memo.ios

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import memo.backend.CleanedImage
import memo.backend.HttpResponse
import memo.backend.NativeHost
import memo.backend.PreparedImage
import memo.backend.StoredAccount
import memo.ui.BackendException
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSDate
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.timeIntervalSince1970
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_monitor_t
import platform.Network.nw_path_status_satisfied
import platform.UIKit.UIDevice
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_get_global_queue

@OptIn(ExperimentalForeignApi::class)
internal class IosHost(
    private val onScheduleBgSync: (Boolean) -> Unit,
    private val onCancelBgSync: () -> Unit,
) : NativeHost {
    private val accounts = IosAccountStore()
    private val defaults = NSUserDefaults.standardUserDefaults
    private var monitor: nw_path_monitor_t = null

    override val dbDir: String = run {
        val fm = NSFileManager.defaultManager
        val base = fm.URLForDirectory(NSApplicationSupportDirectory, NSUserDomainMask, null, true, null)
        val dir = base?.URLByAppendingPathComponent("memo/db", isDirectory = true)
        if (dir != null) {
            fm.createDirectoryAtURL(dir, withIntermediateDirectories = true, attributes = null, error = null)
            dir.setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
            dir.path ?: ""
        } else {
            ""
        }
    }

    override val deviceName: String
        get() = UIDevice.currentDevice.name.ifBlank { UIDevice.currentDevice.model }

    override val deviceKind: String = "ios"
    override val clientHeader: String =
        "ios/${NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString")}"
    private val http = IosHttp(clientHeader)
    override val ioDispatcher = Dispatchers.IO

    override var downscale: Boolean
        get() = if (defaults.objectForKey("memo_downscale") == null) true else defaults.boolForKey("memo_downscale")
        set(value) = defaults.setBool(value, forKey = "memo_downscale")

    override var theme: String
        get() = defaults.stringForKey("memo_theme") ?: "system"
        set(value) = defaults.setObject(value, forKey = "memo_theme")

    override fun callNative(request: ByteArray, data: ByteArray?): ByteArray = IosNative.call(request, data)

    override fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

    override fun nextDayStartMs(dayStartMs: Long): Long {
        val cal = NSCalendar.currentCalendar
        val start = NSDate.dateWithTimeIntervalSince1970(dayStartMs / 1000.0)
        val next = cal.dateByAddingUnit(NSCalendarUnitDay, value = 1L, toDate = start, options = 0u) ?: start
        return (cal.startOfDayForDate(next).timeIntervalSince1970 * 1000.0).toLong()
    }

    override fun logError(message: String, error: Throwable) {
        NSLog("memo: %@: %@", message, error.toString())
    }

    override fun readAccount(): StoredAccount? {
        val account = accounts.read() ?: return null
        if (NSFileManager.defaultManager.fileExistsAtPath("$dbDir/${account.userId}.db")) return account
        // The Keychain outlives the app: this account is from before the app was deleted.
        accounts.delete()
        return null
    }

    override fun writeAccount(account: StoredAccount) = accounts.write(account)

    override fun deleteAccount() = accounts.delete()

    override suspend fun httpCall(
        url: String,
        method: String,
        token: String?,
        body: ByteArray?,
        contentType: String,
    ): HttpResponse = http.call(url, method, token, body, contentType)

    override fun decodeBitmap(bytes: ByteArray): ImageBitmap? = decodeIosBitmap(bytes)

    override fun readImageInput(reference: String, maxBytes: Int): ByteArray {
        val fm = NSFileManager.defaultManager
        return try {
            val file = NSFileHandle.fileHandleForReadingAtPath(reference)
            // One byte more than allowed is enough to see that it is too large.
            val data = file?.readDataUpToLength(maxBytes.toULong() + 1u, error = null)
            file?.closeAndReturnError(null)
            if (data == null) throw BackendException("not_found", "The image cannot be read.")
            if (data.length > maxBytes.toULong()) {
                throw BackendException("too_large", "Images can be at most 25 MB.")
            }
            data.toByteArray()
        } finally {
            fm.removeItemAtPath(reference, error = null)
        }
    }

    override fun prepareImage(input: ByteArray, maxSide: Int?, clean: (ByteArray) -> CleanedImage): PreparedImage =
        prepareIosImage(input, maxSide, clean)

    override fun watchNetwork(onAvailable: () -> Unit) {
        val m = nw_path_monitor_create()
        monitor = m
        nw_path_monitor_set_update_handler(m) { path ->
            if (path != null && nw_path_get_status(path) == nw_path_status_satisfied) {
                onAvailable()
            }
        }
        nw_path_monitor_set_queue(m, dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u))
        nw_path_monitor_start(m)
    }

    override fun scheduleBackgroundSync(soon: Boolean) = onScheduleBgSync(soon)

    override fun cancelBackgroundSync() = onCancelBgSync()
}
