// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ApiServerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = MemoryKeyStore()
    private val events = LinkedBlockingQueue<String>()
    private var active = listOf("hey_jarvis")
    private lateinit var server: ApiServer

    private val identity = DeviceIdentity(
        name = "wakepanel-a1b2c3",
        friendlyName = "Kitchen panel",
        mac = "02a1b2c3d4e5",
        manufacturer = "samsung",
        model = "SM-P610",
        projectVersion = "0.1.0",
    )

    @Before
    fun setUp() = startServer()

    private fun startServer() {
        server = ApiServer(
            scope = scope,
            port = 0,
            identity = identity,
            keyStore = store,
            wakeWords = listOf(
                WakeWordOption("hey_jarvis", "Hey Jarvis", listOf("en")),
                WakeWordOption("okay_nabu", "Okay Nabu", listOf("en")),
            ),
            activeWakeWords = { active },
            listener = RecordingListener(),
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        scope.cancel()
    }

    private val key = ByteArray(32) { (it + 1).toByte() }

    /** Home Assistant's provisioning: plaintext device info, then the key over the provisioning key. */
    private fun provision() {
        TestClient(server.boundPort, Transport.PROVISIONING_KEY).connect().use { c ->
            c.write(HelloRequest.ID, ProtoWriter().string(HelloRequest.CLIENT_INFO, "Home Assistant"))
            c.expect(HelloResponse.ID)
            c.write(NoiseEncryptionSetKeyRequest.ID, ProtoWriter().bytes(NoiseEncryptionSetKeyRequest.KEY, Base64.getEncoder().encode(key)))
            assertTrue(c.expect(NoiseEncryptionSetKeyResponse.ID).bool(NoiseEncryptionSetKeyResponse.SUCCESS))
        }
        assertEquals("key true", events.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun newDeviceShowsItsInfoInPlaintextAndOffersProvisioning() {
        TestClient(server.boundPort, null).use { c ->
            c.write(HelloRequest.ID, ProtoWriter().string(HelloRequest.CLIENT_INFO, "Home Assistant").uint32(HelloRequest.API_VERSION_MAJOR, 1))
            val hello = c.expect(HelloResponse.ID)
            assertEquals(1, hello.uint32(HelloResponse.API_VERSION_MAJOR))
            assertEquals("wakepanel-a1b2c3", hello.string(HelloResponse.NAME))
            c.write(DeviceInfoRequest.ID)
            val info = c.expect(DeviceInfoResponse.ID)
            assertEquals("02:A1:B2:C3:D4:E5", info.string(DeviceInfoResponse.MAC_ADDRESS))
            assertEquals("Kitchen panel", info.string(DeviceInfoResponse.FRIENDLY_NAME))
            assertTrue(info.bool(DeviceInfoResponse.API_ENCRYPTION_SUPPORTED))
            assertTrue(info.bool(DeviceInfoResponse.API_ENCRYPTION_PROVISIONABLE))
            assertEquals(ApiServer.DEFAULT_FEATURES, info.uint32(DeviceInfoResponse.VOICE_ASSISTANT_FEATURE_FLAGS))
            // API 1.15+: Home Assistant reads the flags from here, before the key is set.
            c.write(DeviceCapabilitiesRequest.ID)
            val caps = c.expect(DeviceCapabilitiesResponse.ID).messages(DeviceCapabilitiesResponse.VOICE_ASSISTANT)
            assertEquals(ApiServer.DEFAULT_FEATURES, caps.single().uint32(VoiceAssistantCapabilities.FEATURE_FLAGS))
            c.write(ListEntitiesRequest.ID)
            c.expect(ListEntitiesDoneResponse.ID)
            c.write(PingRequest.ID)
            c.expect(PingResponse.ID)
            // No voice assistant without the key.
            c.write(SubscribeVoiceAssistantRequest.ID, ProtoWriter().bool(SubscribeVoiceAssistantRequest.SUBSCRIBE, true))
            c.write(PingRequest.ID)
            c.expect(PingResponse.ID)
            assertFalse(server.startConversation(null, null))
        }
    }

    @Test
    fun theKeyIsNeverTakenOverPlaintext() {
        TestClient(server.boundPort, null).use { c ->
            c.write(NoiseEncryptionSetKeyRequest.ID, ProtoWriter().bytes(NoiseEncryptionSetKeyRequest.KEY, Base64.getEncoder().encode(key)))
            assertFalse(c.expect(NoiseEncryptionSetKeyResponse.ID).bool(NoiseEncryptionSetKeyResponse.SUCCESS))
        }
        assertNull(store.key)
    }

    @Test
    fun provisioningSetsTheKeyAndClosesOlderSessions() {
        val plain = TestClient(server.boundPort, null)
        plain.write(HelloRequest.ID)
        plain.expect(HelloResponse.ID)
        provision()
        assertArrayEquals(key, store.key)
        assertTrue("the plaintext session ends", plain.closedByDevice())
        plain.close()
        assertTrue(server.hasKey)
    }

    @Test
    fun withAKeyPlaintextAndTheProvisioningKeyAreRefused() {
        provision()
        TestClient(server.boundPort, null).use { c ->
            c.write(HelloRequest.ID)
            try {
                c.read()
                fail("plaintext answered")
            } catch (e: TestClient.RequiresEncryptionSeen) {
                // what aioesphomeapi turns into "requires encryption"
            }
        }
        TestClient(server.boundPort, Transport.PROVISIONING_KEY).use { c ->
            try {
                c.connect()
                fail("provisioning key accepted")
            } catch (e: java.io.IOException) {
                assertEquals("rejected: Handshake MAC failure", e.message)
            }
        }
    }

    @Test
    fun voiceAssistantRunsWithTheKey() {
        provision()
        TestClient(server.boundPort, key).connect().use { c ->
            assertEquals("wakepanel-a1b2c3" to "02a1b2c3d4e5", c.serverHello)
            c.write(HelloRequest.ID)
            c.expect(HelloResponse.ID)
            c.write(DeviceInfoRequest.ID)
            assertFalse(c.expect(DeviceInfoResponse.ID).bool(DeviceInfoResponse.API_ENCRYPTION_PROVISIONABLE))

            c.write(VoiceAssistantConfigurationRequest.ID)
            val config = c.expect(VoiceAssistantConfigurationResponse.ID)
            assertEquals(listOf("hey_jarvis", "okay_nabu"), config.messages(VoiceAssistantConfigurationResponse.AVAILABLE_WAKE_WORDS).map { it.string(VoiceAssistantWakeWord.ID_) })
            assertEquals(listOf("hey_jarvis"), config.strings(VoiceAssistantConfigurationResponse.ACTIVE_WAKE_WORDS))
            assertEquals(2, config.uint32(VoiceAssistantConfigurationResponse.MAX_ACTIVE_WAKE_WORDS))

            c.write(VoiceAssistantSetConfiguration.ID, ProtoWriter().strings(VoiceAssistantSetConfiguration.ACTIVE_WAKE_WORDS, listOf("okay_nabu", "alexa", "hey_jarvis")))
            assertEquals("wake [okay_nabu, hey_jarvis]", events.poll(2, TimeUnit.SECONDS))

            c.write(SubscribeVoiceAssistantRequest.ID, ProtoWriter().bool(SubscribeVoiceAssistantRequest.SUBSCRIBE, true).uint32(SubscribeVoiceAssistantRequest.FLAGS, 4 or 8))
            assertEquals("client true true", events.poll(2, TimeUnit.SECONDS))

            // A wake word with 1.5 s of audio before it, then live audio.
            assertTrue(server.startConversation(WakeDetection("okay_nabu", "Okay Nabu", 0.99f, 0.97f, 48000), null))
            val start = c.expect(VoiceAssistantRequest.ID)
            assertTrue(start.bool(VoiceAssistantRequest.START))
            assertEquals("Okay Nabu", start.string(VoiceAssistantRequest.WAKE_WORD_PHRASE))
            assertEquals("okay_nabu", start.string(VoiceAssistantRequest.WAKE_WORD_ID))
            assertEquals(48000, start.uint32(VoiceAssistantRequest.WAKE_WORD_AUDIO_BYTES))
            assertEquals(0.97f, start.float(VoiceAssistantRequest.WAKE_WORD_PROBABILITY_CUTOFF))
            server.sendAudio(ByteArray(2048) { 5 })
            assertEquals(2048, c.expect(VoiceAssistantAudio.ID).bytes(VoiceAssistantAudio.DATA).size)
            server.endAudio()
            assertTrue(c.expect(VoiceAssistantAudio.ID).bool(VoiceAssistantAudio.END))

            c.write(VoiceAssistantResponse.ID, ProtoWriter().uint32(VoiceAssistantResponse.PORT, 0))
            assertEquals("started false", events.poll(2, TimeUnit.SECONDS))
            c.write(
                VoiceAssistantEventResponse.ID,
                ProtoWriter().uint32(VoiceAssistantEventResponse.EVENT_TYPE, VoiceEvent.STT_END.code)
                    .message(VoiceAssistantEventResponse.DATA, ProtoWriter().string(VoiceAssistantEventData.NAME, "text").string(VoiceAssistantEventData.VALUE, "Licht an")),
            )
            assertEquals("event STT_END {text=Licht an}", events.poll(2, TimeUnit.SECONDS))
            c.write(VoiceAssistantAudio.ID, ProtoWriter().bytes(VoiceAssistantAudio.DATA, ByteArray(1024)))
            assertEquals("audio 1024", events.poll(2, TimeUnit.SECONDS))
            c.write(
                VoiceAssistantAnnounceRequest.ID,
                ProtoWriter().string(VoiceAssistantAnnounceRequest.MEDIA_ID, "http://ha/x.mp3").string(VoiceAssistantAnnounceRequest.TEXT, "Essen").bool(VoiceAssistantAnnounceRequest.START_CONVERSATION, true),
            )
            assertEquals("announce http://ha/x.mp3 Essen  true", events.poll(2, TimeUnit.SECONDS))
            server.announceFinished(true)
            assertTrue(c.expect(VoiceAssistantAnnounceFinished.ID).bool(VoiceAssistantAnnounceFinished.SUCCESS))
        }
        assertEquals("client false false", events.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun withoutWakeWordAudioTheDeviceSendsOnlyThePhrase() {
        provision()
        TestClient(server.boundPort, key).connect().use { c ->
            c.write(SubscribeVoiceAssistantRequest.ID, ProtoWriter().bool(SubscribeVoiceAssistantRequest.SUBSCRIBE, true).uint32(SubscribeVoiceAssistantRequest.FLAGS, 4))
            assertEquals("client true false", events.poll(2, TimeUnit.SECONDS))
            server.startConversation(WakeDetection("hey_jarvis", "Hey Jarvis", 0.99f, 0.97f, 0), "conv-1")
            val start = c.expect(VoiceAssistantRequest.ID)
            assertEquals("Hey Jarvis", start.string(VoiceAssistantRequest.WAKE_WORD_PHRASE))
            assertEquals("conv-1", start.string(VoiceAssistantRequest.CONVERSATION_ID))
            // An id would make Home Assistant expect buffered audio (and verify an empty clip).
            assertFalse(start.has(VoiceAssistantRequest.WAKE_WORD_ID))
        }
    }

    @Test
    fun homeAssistantRemovingTheDeviceClearsTheKey() {
        provision()
        TestClient(server.boundPort, key).connect().use { c ->
            c.write(NoiseEncryptionSetKeyRequest.ID)
            assertTrue(c.expect(NoiseEncryptionSetKeyResponse.ID).bool(NoiseEncryptionSetKeyResponse.SUCCESS))
        }
        assertEquals("key false", events.poll(2, TimeUnit.SECONDS))
        assertNull(store.key)
        // and a new Home Assistant can provision it again
        provision()
    }

    @Test
    fun theKeySurvivesARestart() {
        provision()
        server.stop()
        startServer()
        TestClient(server.boundPort, key).connect().use { c ->
            c.write(PingRequest.ID)
            c.expect(PingResponse.ID)
        }
    }

    private inner class RecordingListener : VoiceListener {
        override fun onVoiceClient(present: Boolean, wakeWordAudio: Boolean) {
            events += "client $present $wakeWordAudio"
        }

        override fun onPipelineStarted(error: Boolean) {
            events += "started $error"
        }

        override fun onEvent(event: VoiceEvent, data: Map<String, String>) {
            events += "event $event $data"
        }

        override fun onAudio(pcm: ByteArray) {
            events += "audio ${pcm.size}"
        }

        override fun onAnnounce(mediaUrl: String, text: String, preannounceUrl: String, startConversation: Boolean) {
            events += "announce $mediaUrl $text $preannounceUrl $startConversation"
        }

        override fun onActiveWakeWords(ids: List<String>) {
            active = ids
            events += "wake $ids"
        }

        override fun onKeyChanged(hasKey: Boolean) {
            events += "key $hasKey"
        }

        override fun log(message: String) = Unit
    }

    class MemoryKeyStore : KeyStore {
        @Volatile
        var key: ByteArray? = null

        override fun load() = key

        override fun save(key: ByteArray?) {
            this.key = key
        }
    }
}
