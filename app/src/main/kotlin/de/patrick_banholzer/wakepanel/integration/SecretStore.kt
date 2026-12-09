// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets the panel needs at runtime (MQTT and stream passwords, the voice key), encrypted with a key
 * in the Android keystore. The file sits in private storage, which is excluded
 * from backups; the key never leaves the device, so a copied file is useless.
 */
class SecretStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val _mqttPassword = MutableStateFlow(read(MQTT_PASSWORD))

    /** Null when none is set. */
    val mqttPassword: StateFlow<String?> = _mqttPassword.asStateFlow()

    fun setMqttPassword(value: String?) {
        write(MQTT_PASSWORD, value?.takeIf { it.isNotEmpty() })
        _mqttPassword.value = value?.takeIf { it.isNotEmpty() }
    }

    private val _streamPassword = MutableStateFlow(read(STREAM_PASSWORD))

    /** For the camera stream's basic auth; the panel generates it, the settings show it. */
    val streamPassword: StateFlow<String?> = _streamPassword.asStateFlow()

    fun setStreamPassword(value: String?) {
        write(STREAM_PASSWORD, value?.takeIf { it.isNotEmpty() })
        _streamPassword.value = value?.takeIf { it.isNotEmpty() }
    }

    /**
     * The voice satellite's encryption key (32 bytes), set by Home Assistant over the
     * ESPHome API; null while the panel is not paired. Read once at start, so no flow.
     */
    var voiceKey: ByteArray?
        get() = read(VOICE_KEY)?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }?.takeIf { it.size == 32 }
        set(value) = write(VOICE_KEY, value?.let { Base64.encodeToString(it, Base64.NO_WRAP) })

    /** The stream password, made up now if there is none. */
    fun streamPasswordOrNew(): String = _streamPassword.value ?: newPassword().also { setStreamPassword(it) }

    private fun read(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_LENGTH))
            String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
        } catch (e: Exception) {
            // A key lost with a reset of the keystore: the secret has to be entered again.
            Log.w(TAG, "cannot decrypt $name: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun write(name: String, value: String?) {
        if (value == null) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        check(cipher.iv.size == IV_LENGTH)
        prefs.edit().putString(name, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val TAG = "WakePanel/Secrets"
        private const val FILE = "secrets"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "wakepanel-secrets"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val MQTT_PASSWORD = "mqtt_password"
        private const val STREAM_PASSWORD = "stream_password"
        private const val VOICE_KEY = "voice_key"
        private const val ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        /** 16 characters without look-alikes (l/1, O/0): typed from the screen into Home Assistant. */
        fun newPassword(): String {
            val r = java.security.SecureRandom()
            return (1..16).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("")
        }
    }
}
