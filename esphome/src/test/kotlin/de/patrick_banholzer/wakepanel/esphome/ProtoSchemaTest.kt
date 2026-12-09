// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtoSchemaTest {
    /** api.proto from aioesphomeapi (MIT, see api.proto.LICENSE): message → (id, field name → number). */
    private val proto: Map<String, Pair<Int?, Map<String, Int>>> by lazy {
        val text = javaClass.getResource("/api.proto")!!.readText()
        val result = HashMap<String, Pair<Int?, Map<String, Int>>>()
        Regex("""(?m)^message (\w+) \{(.*?)^\}""", RegexOption.DOT_MATCHES_ALL).findAll(text).forEach { m ->
            val body = m.groupValues[2].lines().map { it.substringBefore("//").trim() }
            val id = body.firstNotNullOfOrNull { Regex("""option \(id\) = (\d+);""").find(it)?.groupValues?.get(1)?.toInt() }
            val fields = body.mapNotNull { Regex("""^(?:repeated )?[\w.]+ (\w+) = (\d+)""").find(it) }
                .associate { it.groupValues[1] to it.groupValues[2].toInt() }
            result[m.groupValues[1]] = id to fields
        }
        result
    }

    @Test
    fun everyMessageIdAndFieldNumberMatchesApiProto() {
        for (obj in SCHEMA) {
            val name = obj.javaClass.simpleName
            val (id, fields) = proto[name] ?: throw AssertionError("$name not in api.proto")
            obj.javaClass.declaredFields
                .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
                .forEach { f ->
                    f.isAccessible = true
                    val value = f.getInt(null)
                    if (f.name == "ID") {
                        assertEquals("$name id", id, value)
                    } else {
                        val field = f.name.removeSuffix("_").lowercase()
                        assertEquals("$name.$field", fields[field], value)
                    }
                }
        }
    }

    @Test
    fun voiceEventsMatchTheEnum() {
        val text = javaClass.getResource("/api.proto")!!.readText()
        val body = Regex("""(?s)enum VoiceAssistantEvent \{(.*?)\}""").find(text)!!.groupValues[1]
        val values = Regex("""VOICE_ASSISTANT_(\w+) = (\d+);""").findAll(body).associate { it.groupValues[1] to it.groupValues[2].toInt() }
        for (e in VoiceEvent.entries) assertEquals(e.name, values[e.name], e.code)
    }

    @Test
    fun writerAndReaderAgree() {
        val nested = ProtoWriter().string(1, "wake").string(2, "Hey Jarvis").strings(3, listOf("en", "de"))
        val bytes = ProtoWriter()
            .uint32(1, 300)
            .bool(2, true)
            .string(3, "äöü")
            .bytes(4, byteArrayOf(1, 2, 3))
            .float(5, 0.97f)
            .message(6, nested)
            .message(6, ProtoWriter())
            .strings(7, listOf("a", "", "c"))
            .uint32(8, -1) // uint32 max
            .toByteArray()
        val m = ProtoMessage.parse(bytes)
        assertEquals(300, m.uint32(1))
        assertTrue(m.bool(2))
        assertEquals("äöü", m.string(3))
        assertArrayEquals(byteArrayOf(1, 2, 3), m.bytes(4))
        assertEquals(0.97f, m.float(5))
        assertEquals(2, m.messages(6).size)
        assertEquals(listOf("en", "de"), m.messages(6)[0].strings(3))
        assertEquals(listOf("a", "", "c"), m.strings(7))
        assertEquals(-1, m.uint32(8))
        assertEquals(0, m.uint32(99))
    }

    @Test
    fun truncatedInputThrowsInsteadOfReadingPastTheEnd() {
        val bytes = ProtoWriter().string(1, "hello").toByteArray()
        try {
            ProtoMessage.parse(bytes.copyOf(bytes.size - 1))
            throw AssertionError("parsed a truncated message")
        } catch (e: ProtoException) {
            // expected
        }
    }
}
