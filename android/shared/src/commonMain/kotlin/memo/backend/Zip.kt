package memo.backend

/** Uncompressed (stored) ZIP writer for exports, matching `web/src/lib/zip.ts`. */
class ZipEntryData(val name: String, val bytes: ByteArray)

fun writeZip(entries: List<ZipEntryData>): ByteArray {
    val names = entries.map { it.name.encodeToByteArray() }
    val centralStart = entries.indices.sumOf { 30 + names[it].size + entries[it].bytes.size }
    val end = centralStart + names.sumOf { 46 + it.size }
    // Written in place: with the entries, that is already twice the size of the export.
    val out = ByteArray(end + 22)
    var local = 0
    var central = centralStart
    for ((entry, name) in entries.zip(names)) {
        val data = entry.bytes
        val crc = crc32(data)

        putU32(out, central, 0x02014b50)
        putU16(out, central + 4, 20)
        putU16(out, central + 6, 20)
        putU16(out, central + 8, 0x0800)
        putU16(out, central + 10, 0)
        putU32(out, central + 16, crc)
        putU32(out, central + 20, data.size)
        putU32(out, central + 24, data.size)
        putU16(out, central + 28, name.size)
        putU32(out, central + 42, local)
        name.copyInto(out, central + 46)
        central += 46 + name.size

        putU32(out, local, 0x04034b50)
        putU16(out, local + 4, 20) // version needed
        putU16(out, local + 6, 0x0800) // UTF-8 filename
        putU16(out, local + 8, 0) // method: store
        putU32(out, local + 14, crc)
        putU32(out, local + 18, data.size)
        putU32(out, local + 22, data.size)
        putU16(out, local + 26, name.size)
        name.copyInto(out, local + 30)
        data.copyInto(out, local + 30 + name.size)
        local += 30 + name.size + data.size
    }

    putU32(out, end, 0x06054b50)
    putU16(out, end + 8, entries.size)
    putU16(out, end + 10, entries.size)
    putU32(out, end + 12, end - centralStart)
    putU32(out, end + 16, centralStart)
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
