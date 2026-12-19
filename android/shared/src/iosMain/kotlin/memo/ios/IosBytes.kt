package memo.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.refTo
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import memo.ios.native.memo_call
import memo.ios.native.memo_free
import platform.Foundation.NSData
import platform.Foundation.create

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
        }
    }

@OptIn(ExperimentalForeignApi::class)
internal fun NSData.toByteArray(): ByteArray {
    val len = length.toInt()
    if (len == 0) return ByteArray(0)
    val ptr = bytes ?: return ByteArray(0)
    return ptr.reinterpret<ByteVar>().readBytes(len)
}

/** C-ABI bridge into `crates/ios` (`memo_call` / `memo_free`). */
@OptIn(ExperimentalForeignApi::class)
internal object IosNative {
    fun call(request: ByteArray, data: ByteArray?): ByteArray =
        memScoped {
            val reqPtr =
                if (request.isNotEmpty()) request.refTo(0).getPointer(this).reinterpret<UByteVar>() else null
            val dataPtr =
                if (data != null && data.isNotEmpty()) data.refTo(0).getPointer(this).reinterpret<UByteVar>() else null
            val reply =
                memo_call(
                    reqPtr,
                    request.size.convert(),
                    dataPtr,
                    (data?.size ?: 0).convert(),
                    if (data != null) 1u.toUByte() else 0u.toUByte(),
                )
            try {
                reply.useContents {
                    val len = this.len.toInt()
                    val ptr = this.ptr
                    if (len <= 0 || ptr == null) ByteArray(0) else ptr.reinterpret<ByteVar>().readBytes(len)
                }
            } finally {
                memo_free(reply)
            }
        }
}
