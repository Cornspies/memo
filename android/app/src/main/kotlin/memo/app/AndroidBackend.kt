package memo.app

import android.content.Context
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import memo.backend.CleanedImage
import memo.backend.HttpResponse
import memo.backend.NativeBackend
import memo.backend.NativeHost
import memo.backend.PreparedImage
import memo.backend.StoredAccount
import memo.ui.Backend
import memo.ui.BackendException

private class AndroidHost(private val context: Context) : NativeHost {
    private val accounts = AccountFile(context)
    private val prefs = context.getSharedPreferences("memo", Context.MODE_PRIVATE)

    override val dbDir: String = File(context.noBackupFilesDir, "db").path

    override val deviceName: String
        get() {
            val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
            return if (Build.MODEL.startsWith(maker, ignoreCase = true)) Build.MODEL else "$maker ${Build.MODEL}"
        }

    override val deviceKind: String = "android"
    override val clientHeader: String by lazy {
        "android/${context.packageManager.getPackageInfo(context.packageName, 0).versionName}"
    }
    override val ioDispatcher = Dispatchers.IO

    override var downscale: Boolean
        get() = prefs.getBoolean("downscale", true)
        set(value) = prefs.edit().putBoolean("downscale", value).apply()

    override var theme: String
        get() = prefs.getString("theme", "system") ?: "system"
        set(value) = prefs.edit().putString("theme", value).apply()

    override fun callNative(request: ByteArray, data: ByteArray?): ByteArray = Native.call(request, data)

    override fun nowMs(): Long = System.currentTimeMillis()

    override fun nextDayStartMs(dayStartMs: Long): Long {
        val zone = ZoneId.systemDefault()
        return Instant.ofEpochMilli(dayStartMs).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }

    override fun logError(message: String, error: Throwable) {
        android.util.Log.e("memo", message, error)
    }

    override fun readAccount(): StoredAccount? = accounts.read()

    override fun writeAccount(account: StoredAccount) = accounts.write(account)

    override fun deleteAccount() = accounts.delete()

    override suspend fun httpCall(
        url: String,
        method: String,
        token: String?,
        body: ByteArray?,
        contentType: String,
    ): HttpResponse = withContext(Dispatchers.IO) { androidHttpCall(url, method, clientHeader, token, body, contentType) }

    override fun decodeBitmap(bytes: ByteArray): ImageBitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()

    override fun readImageInput(reference: String, maxBytes: Int): ByteArray =
        context.contentResolver.openInputStream(Uri.parse(reference))?.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > maxBytes) throw BackendException("too_large", "Images can be at most 25 MB.")
            }
            out.toByteArray()
        } ?: throw BackendException("not_found", "The image cannot be read.")

    override fun prepareImage(input: ByteArray, maxSide: Int?, clean: (ByteArray) -> CleanedImage): PreparedImage =
        prepareAndroidImage(input, maxSide, clean)

    override fun watchNetwork(onAvailable: () -> Unit) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        manager.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onAvailable()
            },
        )
    }

    override fun scheduleBackgroundSync(soon: Boolean) = SyncWorker.schedule(context, soon)

    override fun cancelBackgroundSync() = SyncWorker.cancel(context)
}

/** Android backend wrapping the shared [NativeBackend] with Android Keystore, HTTP, and WorkManager. */
class AndroidBackend private constructor(private val inner: NativeBackend) : Backend by inner {
    constructor(context: Context) : this(NativeBackend(AndroidHost(context)))

    fun setForeground(value: Boolean) = inner.setForeground(value)

    suspend fun syncInBackground(): Boolean = inner.syncInBackground()
}
