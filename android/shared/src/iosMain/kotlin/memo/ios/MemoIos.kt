package memo.ios

import androidx.compose.ui.window.ComposeUIViewController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import memo.backend.NativeBackend
import memo.ui.App
import platform.UIKit.UIViewController

/** Implemented by the Swift host to schedule and cancel `BGAppRefreshTask`. */
interface BackgroundSyncHooks {
    fun schedule(soon: Boolean)

    fun cancel()
}

/** Completion callback for background sync, keeping `Boolean` unboxed in Swift. */
interface SyncCallback {
    fun onComplete(success: Boolean)
}

/**
 * Entry point called from the iOS Swift host (`ios/Memo/MemoApp.swift`).
 * Owns the process-wide [NativeBackend], Compose root controller, and lifecycle hooks.
 */
class MemoIosController(hooks: BackgroundSyncHooks) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val platform = IosPlatform()
    private val backend = NativeBackend(IosHost(hooks::schedule, hooks::cancel))

    fun createViewController(): UIViewController {
        val vc =
            ComposeUIViewController(
                configure = {
                    enforceStrictPlistSanityCheck = false
                },
            ) {
                App(backend, platform)
            }
        platform.rootViewController = vc
        return vc
    }

    fun setForeground(active: Boolean) {
        backend.setForeground(active)
    }

    fun runBackgroundSync(callback: SyncCallback) {
        scope.launch {
            val ok = backend.syncInBackground()
            callback.onComplete(ok)
        }
    }
}
