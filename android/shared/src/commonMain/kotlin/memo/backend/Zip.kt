package memo.backend

/** Uncompressed (stored) ZIP writer for exports, matching `web/src/lib/zip.ts`. */
class ZipEntryData(val name: String, val bytes: ByteArray)

fun writeZip(entries: List<ZipEntryData>): ByteArray {
    val locals = ArrayList<ByteArray>(entries.size)
    val centrals = ArrayList<ByteArray>(entries.size)
    var offset = 0
    for (entry in entries) {
        val nameBytes = entry.name.encodeToByteArray()
        val data = entry.bytes
        val crc = crc32(data)

        val local = ByteArray(30 + nameBytes.size + data.size)
        putU32(local, 0, 0x04034b50)
        putU16(local, 4, 20) // version needed
        putU16(local, 6, 0x0800) // UTF-8 filename
        putU16(local, 8, 0) // method: store
        putU32(local, 14, crc)
        putU32(local, 18, data.size)
        putU32(local, 22, data.size)
        putU16(local, 26, nameBytes.size)
        nameBytes.copyInto(local, 30)
        data.copyInto(local, 30 + nameBytes.size)
        locals.add(local)

        val central = ByteArray(46 + nameBytes.size)
        putU32(central, 0, 0x02014b50)
        putU16(central, 4, 20)
        putU16(central, 6, 20)
        putU16(central, 8, 0x0800)
        putU16(central, 10, 0)
        putU32(central, 16, crc)
        putU32(central, 20, data.size)
        putU32(central, 24, data.size)
        putU16(central, 28, nameBytes.size)
        putU32(central, 42, offset)
        nameBytes.copyInto(central, 46)
        centrals.add(central)

        offset += local.size
    }

    val centralSize = centrals.sumOf { it.size }
    val eocd = ByteArray(22)
    putU32(eocd, 0, 0x06054b50)
    putU16(eocd, 8, entries.size)
    putU16(eocd, 10, entries.size)
    putU32(eocd, 12, centralSize)
    putU32(eocd, 16, offset)

    val out = ByteArray(offset + centralSize + eocd.size)
    var pos = 0
    for (chunk in locals) {
        chunk.copyInto(out, pos)
        pos += chunk.size
    }
    for (chunk in centrals) {
        chunk.copyInto(out, pos)
        pos += chunk.size
    }
    eocd.copyInto(out, pos)
    return out
}

private val CRC_TABLE =
    IntArray(256) { i ->
        var c = i
        repeat(8) { c = if ((c and 1) != 0) (c ushr 1) xor 0xedb88320.toInt() else c ushr 1 }
        c
    }

private fun crc32(bytes: ByteArray): Int {
    var crc = -1
    for (b in bytes) {
        crc = CRC_TABLE[(crc xor b.toInt()) and 0xff] xor (crc ushr 8)
    }
    return crc xor -1
}

private fun putU16(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value and 0xff).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xff).toByte()
}

private fun putU32(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value and 0xff).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xff).toByte()
    buf[offset + 2] = ((value ushr 16) and 0xff).toByte()
    buf[offset + 3] = ((value ushr 24) and 0xff).toByte()
}
