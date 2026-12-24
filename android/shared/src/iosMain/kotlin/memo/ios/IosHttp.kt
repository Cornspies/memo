package memo.ios

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import memo.backend.HttpResponse
import memo.ui.BackendException
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.darwin.NSObject

/** `NSURLSession` HTTP client with redirects disabled so Bearer tokens never leak on 3xx. */
internal class IosHttp(private val clientHeader: String) {
    private val delegate =
        object : NSObject(), NSURLSessionTaskDelegateProtocol {
            override fun URLSession(
                session: NSURLSession,
                task: NSURLSessionTask,
                willPerformHTTPRedirection: NSHTTPURLResponse,
                newRequest: NSURLRequest,
                completionHandler: (NSURLRequest?) -> Unit,
            ) {
                completionHandler(null)
            }
        }

    private val session: NSURLSession =
        NSURLSession.sessionWithConfiguration(
            NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
                // Without data for this long. A whole upload may take longer.
                timeoutIntervalForRequest = 60.0
                URLCache = null
            },
            delegate = delegate,
            delegateQueue = null,
        )

    suspend fun call(
        url: String,
        method: String,
        token: String?,
        body: ByteArray?,
        contentType: String,
    ): HttpResponse {
        val nsUrl = NSURL.URLWithString(url) ?: throw BackendException("bad_server", "This is not a valid server address.")
        val request =
            NSMutableURLRequest.requestWithURL(nsUrl).apply {
                setHTTPMethod(method)
                setCachePolicy(NSURLRequestReloadIgnoringLocalCacheData)
                setTimeoutInterval(60.0)
                setValue(clientHeader, forHTTPHeaderField = "Memo-Client")
                setValue("application/json", forHTTPHeaderField = "Accept")
                if (token != null) setValue("Bearer $token", forHTTPHeaderField = "Authorization")
                if (body != null) {
                    setValue(contentType, forHTTPHeaderField = "Content-Type")
                    setHTTPBody(body.toNSData())
                }
            }
        return suspendCancellableCoroutine { cont ->
            val task =
                session.dataTaskWithRequest(request) { data, response, error ->
                    if (!cont.isActive) return@dataTaskWithRequest
                    if (error != null) {
                        cont.resumeWithException(BackendException("network", "The server cannot be reached."))
                        return@dataTaskWithRequest
                    }
                    val http = response as? NSHTTPURLResponse
                    if (http == null) {
                        cont.resumeWithException(BackendException("bad_server", "Unexpected server response."))
                        return@dataTaskWithRequest
                    }
                    val status = http.statusCode.toInt()
                    val reason = NSHTTPURLResponse.localizedStringForStatusCode(http.statusCode)
                    cont.resume(HttpResponse(status, data?.toByteArray() ?: ByteArray(0), reason))
                }
            cont.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }
}
