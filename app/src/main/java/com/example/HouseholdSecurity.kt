package com.example

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Cryptographic Household Security PIN manager & handshake verifier.
 *
 * - Stores the 6-digit Household Security PIN encrypted at rest using Android KeyStore
 *   (AES-256-GCM on API 23+) with automatic private SharedPreferences fallback on API 22.
 * - Computes `sha256(pin + timestamp)` headers for Wi-Fi UDP, TCP pairing, and BLE GATT frames,
 *   plus compact 4-byte SHA-256 tags for legacy 31-byte BLE Service Data packets.
 * - Verifies incoming digests in constant time ([MessageDigest.isEqual]) with a replay window.
 */
object HouseholdSecurity {

    private const val TAG = "HouseholdSecurity"
    private const val PREFS_NAME = "call_relay_security_prefs"
    private const val KEY_PIN_ENC = "household_pin_enc"
    private const val KEY_PIN_IV = "household_pin_iv"
    private const val KEY_PIN_LEGACY = "household_pin_legacy"
    private const val KEY_SILENT_REJECT = "silent_reject_unauthorized"
    private const val KEY_APPROVED_DEVICES = "approved_devices_set"

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "CallRelayHouseholdPinKey"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    const val DEFAULT_HOUSEHOLD_PIN = "246810"
    const val PIN_LENGTH = 6
    const val REPLAY_WINDOW_SECONDS = 300L // +/- 5 minutes tolerance for offline legacy phone clocks
    const val BLE_AUTH_TAG_SIZE = 4
    private const val BLE_TIME_BUCKET_SECONDS = 30L

    fun getHouseholdPin(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val cipherB64 = prefs.getString(KEY_PIN_ENC, null)
            val ivB64 = prefs.getString(KEY_PIN_IV, null)
            if (!cipherB64.isNullOrBlank() && !ivB64.isNullOrBlank()) {
                val decrypted = decryptWithKeystore(cipherB64, ivB64)
                if (!decrypted.isNullOrBlank()) {
                    return sanitizePin(decrypted)
                }
            }
        }
        val legacy = prefs.getString(KEY_PIN_LEGACY, null)
        if (!legacy.isNullOrBlank()) {
            return sanitizePin(legacy)
        }
        return DEFAULT_HOUSEHOLD_PIN
    }

    fun saveHouseholdPin(context: Context, rawPin: String): String {
        val cleaned = sanitizePin(rawPin)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val encrypted = encryptWithKeystore(cleaned)
            if (encrypted != null) {
                prefs.edit()
                    .putString(KEY_PIN_ENC, encrypted.first)
                    .putString(KEY_PIN_IV, encrypted.second)
                    .remove(KEY_PIN_LEGACY)
                    .apply()
                return cleaned
            }
        }
        prefs.edit()
            .putString(KEY_PIN_LEGACY, cleaned)
            .remove(KEY_PIN_ENC)
            .remove(KEY_PIN_IV)
            .apply()
        return cleaned
    }

    fun sanitizePin(raw: String): String {
        val digitsOnly = raw.filter { it.isDigit() }.take(PIN_LENGTH)
        return if (digitsOnly.length == PIN_LENGTH) digitsOnly else DEFAULT_HOUSEHOLD_PIN
    }

    fun isValidPinInput(raw: String): Boolean {
        val digitsOnly = raw.filter { it.isDigit() }
        return digitsOnly.length == PIN_LENGTH
    }

    fun isSilentRejectEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SILENT_REJECT, false)
    }

    fun setSilentRejectEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SILENT_REJECT, enabled)
            .apply()
    }

    fun isDeviceExplicitlyApproved(context: Context, deviceKey: String): Boolean {
        if (deviceKey.isBlank()) return false
        val set = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_APPROVED_DEVICES, emptySet())
            .orEmpty()
        return set.contains(deviceKey.lowercase())
    }

    fun approveDevice(context: Context, deviceKey: String) {
        if (deviceKey.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val updated = prefs.getStringSet(KEY_APPROVED_DEVICES, emptySet())
            .orEmpty()
            .toMutableSet()
            .apply { add(deviceKey.lowercase()) }
        prefs.edit().putStringSet(KEY_APPROVED_DEVICES, updated).apply()
    }

    /**
     * Generates the cryptographic handshake header: `sha256(pin + timestamp)`.
     */
    fun computePinHash(pin: String, timestampSec: Long): String {
        val digest = sha256Bytes("$pin$timestampSec")
        return bytesToHex(digest)
    }

    /**
     * Verifies an incoming `pin_hash` against `sha256(expectedPin + providedTimestampSec)`
     * using constant-time byte comparison and a bounded replay window.
     */
    fun verifyPinHash(
        expectedPin: String,
        providedHash: String?,
        providedTimestampSec: Long,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        if (expectedPin.isBlank() || providedHash.isNullOrBlank() || providedTimestampSec <= 0L) {
            return false
        }
        val skew = kotlin.math.abs(nowEpochSec - providedTimestampSec)
        if (skew > REPLAY_WINDOW_SECONDS) {
            return false
        }
        val providedBytes = hexToBytes(providedHash.trim()) ?: return false
        val expectedBytes = sha256Bytes("$expectedPin$providedTimestampSec")
        return MessageDigest.isEqual(expectedBytes, providedBytes)
    }

    /**
     * Compact 4-byte SHA-256 authentication tag for 31-byte legacy BLE Service Data packets.
     */
    fun computeBleAuthTag(
        pin: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): ByteArray {
        val bucket = nowEpochSec / BLE_TIME_BUCKET_SECONDS
        val full = sha256Bytes("$pin$bucket")
        return full.copyOf(BLE_AUTH_TAG_SIZE)
    }

    fun verifyBleAuthTag(
        expectedPin: String,
        providedTag: ByteArray?,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        if (expectedPin.isBlank() || providedTag == null || providedTag.size != BLE_AUTH_TAG_SIZE) {
            return false
        }
        val centerBucket = nowEpochSec / BLE_TIME_BUCKET_SECONDS
        for (offset in -2L..2L) {
            val expectedTag = sha256Bytes("$expectedPin${centerBucket + offset}").copyOf(BLE_AUTH_TAG_SIZE)
            if (MessageDigest.isEqual(expectedTag, providedTag)) {
                return true
            }
        }
        return false
    }

    fun currentEpochSeconds(): Long = System.currentTimeMillis() / 1000L

    private fun sha256Bytes(input: String): ByteArray {
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hexDigits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[v ushr 4]
            chars[i * 2 + 1] = hexDigits[v and 0x0F]
        }
        return String(chars)
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length != 64) return null
        val out = ByteArray(32)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun getOrCreateKeystoreSecretKey(): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGenerator.init(spec)
            keyGenerator.generateKey()
        } catch (e: Exception) {
            Log.w(TAG, "Keystore unavailable; using private preferences fallback")
            null
        }
    }

    private fun encryptWithKeystore(plainText: String): Pair<String, String>? {
        val secretKey = getOrCreateKeystoreSecretKey() ?: return null
        return try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            Pair(
                Base64.encodeToString(encrypted, Base64.NO_WRAP),
                Base64.encodeToString(iv, Base64.NO_WRAP),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptWithKeystore(cipherB64: String, ivB64: String): String? {
        val secretKey = getOrCreateKeystoreSecretKey() ?: return null
        return try {
            val cipherBytes = Base64.decode(cipherB64, Base64.NO_WRAP)
            val ivBytes = Base64.decode(ivB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            val plain = cipher.doFinal(cipherBytes)
            String(plain, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
