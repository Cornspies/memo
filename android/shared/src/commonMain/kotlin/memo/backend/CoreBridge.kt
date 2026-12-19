package memo.backend

import memo.ui.BackendException

/** Decoded reply from `crates/native`: JSON value and optional trailing bytes. */
class CoreReply(val raw: Any?, val data: ByteArray?) {
    val obj get() = raw as JsonObj
    val array get() = raw as JsonArr
    val string get() = raw as String
    val bool get() = raw as Boolean
    val isNull get() = raw == null
}

/** Shared protocol bridge over JNI (Android) or C-ABI (iOS) to `crates/native`. */
class CoreBridge(private val invoke: (ByteArray, ByteArray?) -> ByteArray) {
    fun call(name: String, vararg args: Pair<String, Any?>, data: ByteArray? = null): CoreReply {
        val map = LinkedHashMap<String, Any?>(args.size + 1)
        map["call"] = name
        for ((key, value) in args) map[key] = value
        val out = invoke(JsonObj(map).stringify().encodeToByteArray(), data)
        if (out.size < 5) throw BackendException("internal", "Truncated native reply.")
        val len =
            ((out[1].toInt() and 0xff) shl 24) or
                ((out[2].toInt() and 0xff) shl 16) or
                ((out[3].toInt() and 0xff) shl 8) or
                (out[4].toInt() and 0xff)
        val value = Json.parse(out.decodeToString(5, 5 + len))
        if (out[0].toInt() != 0) {
            val error = value as JsonObj
            throw BackendException(error.reqStr("code"), error.reqStr("message"))
        }
        val rest = if (out.size > 5 + len) out.copyOfRange(5 + len, out.size) else null
        return CoreReply(value, rest)
    }
}
