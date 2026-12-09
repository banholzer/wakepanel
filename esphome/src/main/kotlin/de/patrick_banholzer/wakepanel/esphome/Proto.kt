// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import java.io.ByteArrayOutputStream

/**
 * The protobuf wire format, as far as the ESPHome API needs it: varints
 * (uint32, bool, enums), length-delimited fields (string, bytes, nested
 * messages) and fixed32 (float). Written by hand instead of generated: the
 * device side uses about twenty small messages, and `ProtoSchemaTest` checks
 * every field number and type here against `api.proto`.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun uint32(field: Int, value: Int) = apply {
        if (value == 0) return@apply
        tag(field, WIRE_VARINT)
        varint(value.toLong() and 0xFFFFFFFFL)
    }

    fun bool(field: Int, value: Boolean) = apply { if (value) uint32(field, 1) }

    fun string(field: Int, value: String?) = apply {
        if (value.isNullOrEmpty()) return@apply
        bytes(field, value.toByteArray(Charsets.UTF_8))
    }

    fun bytes(field: Int, value: ByteArray?) = apply {
        if (value == null || value.isEmpty()) return@apply
        tag(field, WIRE_LENGTH)
        varint(value.size.toLong())
        out.write(value)
    }

    /** A nested message; written even when empty, as repeated entries must be. */
    fun message(field: Int, value: ProtoWriter) = apply {
        val b = value.toByteArray()
        tag(field, WIRE_LENGTH)
        varint(b.size.toLong())
        out.write(b)
    }

    fun float(field: Int, value: Float) = apply {
        if (value == 0f) return@apply
        tag(field, WIRE_FIXED32)
        val bits = java.lang.Float.floatToIntBits(value)
        for (i in 0 until 4) out.write(bits ushr (8 * i) and 0xFF)
    }

    fun strings(field: Int, values: List<String>) = apply {
        // proto3 repeated strings: one entry each, empty ones included
        for (v in values) {
            val b = v.toByteArray(Charsets.UTF_8)
            tag(field, WIRE_LENGTH)
            varint(b.size.toLong())
            out.write(b)
        }
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    private fun varint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH = 2
        const val WIRE_FIXED32 = 5
    }
}

/**
 * A decoded message: every field number with its values in order (a field may
 * repeat). Unknown fields are kept and ignored, so newer clients that send
 * more do not break anything.
 */
class ProtoMessage private constructor(private val fields: Map<Int, List<Any>>) {
    fun has(field: Int) = fields.containsKey(field)

    fun uint32(field: Int): Int = (fields[field]?.lastOrNull() as? Long)?.toInt() ?: 0

    fun bool(field: Int): Boolean = uint32(field) != 0

    fun bytes(field: Int): ByteArray = fields[field]?.lastOrNull() as? ByteArray ?: ByteArray(0)

    fun string(field: Int): String = String(bytes(field), Charsets.UTF_8)

    fun strings(field: Int): List<String> =
        fields[field].orEmpty().filterIsInstance<ByteArray>().map { String(it, Charsets.UTF_8) }

    fun messages(field: Int): List<ProtoMessage> = fields[field].orEmpty().filterIsInstance<ByteArray>().map { parse(it) }

    fun float(field: Int): Float = (fields[field]?.lastOrNull() as? Int)?.let { java.lang.Float.intBitsToFloat(it) } ?: 0f

    companion object {
        /** Parses [data]; throws [ProtoException] on malformed input. */
        fun parse(data: ByteArray): ProtoMessage {
            val fields = LinkedHashMap<Int, MutableList<Any>>()
            var pos = 0
            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    if (pos >= data.size) throw ProtoException("truncated varint")
                    val b = data[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                    if (shift >= 64) throw ProtoException("varint too long")
                }
            }
            while (pos < data.size) {
                val tag = varint()
                val field = (tag ushr 3).toInt()
                if (field <= 0) throw ProtoException("bad field number")
                val value: Any = when ((tag and 7).toInt()) {
                    ProtoWriter.WIRE_VARINT -> varint()
                    ProtoWriter.WIRE_LENGTH -> {
                        val n = varint()
                        if (n < 0 || n > data.size - pos) throw ProtoException("truncated field $field")
                        data.copyOfRange(pos, pos + n.toInt()).also { pos += n.toInt() }
                    }
                    ProtoWriter.WIRE_FIXED32 -> {
                        if (pos + 4 > data.size) throw ProtoException("truncated fixed32")
                        var v = 0
                        for (i in 0 until 4) v = v or ((data[pos + i].toInt() and 0xFF) shl (8 * i))
                        pos += 4
                        v
                    }
                    ProtoWriter.WIRE_FIXED64 -> {
                        if (pos + 8 > data.size) throw ProtoException("truncated fixed64")
                        pos += 8
                        Unit
                    }
                    else -> throw ProtoException("unsupported wire type ${tag and 7}")
                }
                fields.getOrPut(field) { ArrayList(1) }.add(value)
            }
            return ProtoMessage(fields)
        }
    }
}

class ProtoException(message: String) : java.io.IOException(message)
