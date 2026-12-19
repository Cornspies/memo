package memo.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import memo.backend.HttpResponse
import memo.ui.BackendException

/** Blocking HTTP call using Android's `HttpURLConnection`; call on an IO dispatcher. */
fun androidHttpCall(
    url: String,
    method: String,
    clientHeader: String,
    token: String?,
    body: ByteArray?,
    contentType: String,
): HttpResponse {
    val connection =
        try {
            URI(url).toURL().openConnection() as HttpURLConnection
        } catch (_: Exception) {
            throw BackendException("bad_server", "This is not a valid server address.")
        }
    try {
        connection.requestMethod = method
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.useCaches = false
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Memo-Client", clientHeader)
        connection.setRequestProperty("Accept", "application/json")
        token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", contentType)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        return HttpResponse(status, bytes, connection.responseMessage)
    } catch (_: IOException) {
        throw BackendException("network", "The server cannot be reached.")
    } finally {
        connection.disconnect()
    }
}
