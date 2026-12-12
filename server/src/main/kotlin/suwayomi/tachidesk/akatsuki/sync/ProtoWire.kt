package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: protobuf at the wire level, for the app's backups.
 *
 * The app's backup has many fields the server has no model for (custom covers, metadata, fork extras). Decoding it
 * into a model and encoding it again would drop them, so sync works on the raw fields instead: a message is a list of
 * fields kept byte for byte, and only the few fields sync reads (keys, versions, timestamps) are looked at.
 */

import java.io.ByteArrayOutputStream

/** One field of a protobuf message: its number, wire type and the bytes of its value (without the tag). */
class ProtoField(
    val number: Int,
    val wireType: Int,
    val value: ByteArray,
) {
    /** The value of a varint field. */
    fun varint(): Long = ProtoWire.readVarint(value, 0).first

    fun string(): String = value.toString(Charsets.UTF_8)

    /** The field as it appears in a message: tag and value. */
    fun encoded(): ByteArray {
        val out = ByteArrayOutputStream(value.size + 6)
        ProtoWire.writeTag(out, number, wireType)
        if (wireType == ProtoWire.LEN) ProtoWire.writeVarint(out, value.size.toLong())
        out.write(value)
        return out.toByteArray()
    }
}

object ProtoWire {
    const val VARINT = 0
    const val I64 = 1
    const val LEN = 2
    const val I32 = 5

    class ProtoException(
        message: String,
    ) : IllegalArgumentException(message)

    fun readVarint(
        bytes: ByteArray,
        start: Int,
    ): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (true) {
            if (pos >= bytes.size) throw ProtoException("Truncated varint")
            val b = bytes[pos++].toInt()
            if (shift < 64) result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result to pos
            shift += 7
            if (shift > 70) throw ProtoException("Varint too long")
        }
    }

    fun parse(bytes: ByteArray): List<ProtoField> {
        val fields = ArrayList<ProtoField>()
        var pos = 0
        while (pos < bytes.size) {
            val (tag, afterTag) = readVarint(bytes, pos)
            val number = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            if (number <= 0) throw ProtoException("Bad field number")
            pos = afterTag
            val end =
                when (wireType) {
                    VARINT -> {
                        readVarint(bytes, pos).second
                    }

                    I64 -> {
                        pos + 8
                    }

                    I32 -> {
                        pos + 4
                    }

                    LEN -> {
                        val (length, afterLength) = readVarint(bytes, pos)
                        if (length < 0 || length > bytes.size - afterLength) throw ProtoException("Bad length")
                        pos = afterLength
                        afterLength + length.toInt()
                    }

                    else -> {
                        throw ProtoException("Unsupported wire type $wireType")
                    }
                }
            if (end > bytes.size) throw ProtoException("Truncated field")
            fields += ProtoField(number, wireType, bytes.copyOfRange(pos, end))
            pos = end
        }
        return fields
    }

    fun encode(fields: List<ProtoField>): ByteArray {
        val out = ByteArrayOutputStream()
        fields.forEach { out.write(it.encoded()) }
        return out.toByteArray()
    }

    fun writeTag(
        out: ByteArrayOutputStream,
        number: Int,
        wireType: Int,
    ) = writeVarint(out, ((number.toLong() shl 3) or wireType.toLong()))

    fun writeVarint(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        var v = value
        while (true) {
            if (v and 0x7fL.inv() == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
    }

    fun varintField(
        number: Int,
        value: Long,
    ): ProtoField {
        val out = ByteArrayOutputStream(10)
        writeVarint(out, value)
        return ProtoField(number, VARINT, out.toByteArray())
    }

    fun messageField(
        number: Int,
        message: ByteArray,
    ) = ProtoField(number, LEN, message)

    // ------------------------------------------------------------------ reading helpers

    fun List<ProtoField>.long(number: Int): Long = lastOrNull { it.number == number && it.wireType == VARINT }?.varint() ?: 0L

    fun List<ProtoField>.string(number: Int): String = lastOrNull { it.number == number && it.wireType == LEN }?.string() ?: ""

    fun List<ProtoField>.messages(number: Int): List<ByteArray> = filter { it.number == number && it.wireType == LEN }.map { it.value }

    /** A repeated int64: unpacked (one varint field each) or packed (one length-delimited field). */
    fun List<ProtoField>.longs(number: Int): List<Long> {
        val out = ArrayList<Long>()
        for (field in this) {
            if (field.number != number) continue
            when (field.wireType) {
                VARINT -> {
                    out += field.varint()
                }

                LEN -> {
                    var pos = 0
                    while (pos < field.value.size) {
                        val (value, next) = readVarint(field.value, pos)
                        out += value
                        pos = next
                    }
                }
            }
        }
        return out
    }

    fun List<ProtoField>.without(vararg numbers: Int): List<ProtoField> = filter { it.number !in numbers }
}
