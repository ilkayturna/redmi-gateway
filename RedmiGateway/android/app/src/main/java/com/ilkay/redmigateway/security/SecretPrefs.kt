package com.ilkay.redmigateway.security

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive SharedPreferences entries (pairing key, APNs .p8 private key) at rest using
 * an Android Keystore AES-256-GCM key, with zero-loss lazy migration for existing plaintext values.
 *
 * Format: `enc:v1:<base64(iv12 || ciphertext || tag16)>`
 */
internal object SecretPrefs {
    private const val TAG = "SecretPrefs"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "redmigateway_prefs_master_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    internal const val PREFIX = "enc:v1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    interface Codec {
        fun encrypt(plain: String): String?
        fun decrypt(sealed: String): String?
    }

    private val defaultCodec = object : Codec {
        override fun encrypt(plain: String): String? = runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val packed = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, packed, 0, iv.size)
            System.arraycopy(ct, 0, packed, iv.size, ct.size)
            PREFIX + BridgeCrypto.b64(packed)
        }.onFailure {
            Log.w(TAG, "Keystore encrypt unavailable: ${it.javaClass.simpleName}")
        }.getOrNull()

        override fun decrypt(sealed: String): String? = runCatching {
            val packed = BridgeCrypto.unb64(sealed.removePrefix(PREFIX)) ?: return null
            if (packed.size <= IV_BYTES + 16) return null
            val iv = packed.copyOfRange(0, IV_BYTES)
            val ct = packed.copyOfRange(IV_BYTES, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "Keystore decrypt failed: ${it.javaClass.simpleName}")
        }.getOrNull()
    }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun getSecret(
        prefs: SharedPreferences,
        key: String,
        codec: Codec = defaultCodec,
    ): String? {
        val raw = prefs.getString(key, null) ?: return null
        if (raw.startsWith(PREFIX)) {
            return codec.decrypt(raw)
        }
        // Lazy upgrade of pre-existing plaintext secret; never deletes on failure.
        val encrypted = codec.encrypt(raw)
        if (encrypted != null) {
            prefs.edit().putString(key, encrypted).apply()
        }
        return raw
    }

    fun putSecret(
        editor: SharedPreferences.Editor,
        key: String,
        plain: String,
        codec: Codec = defaultCodec,
    ): SharedPreferences.Editor {
        val encoded = codec.encrypt(plain) ?: plain
        return editor.putString(key, encoded)
    }

    /** In-memory AES-256-GCM codec for JVM unit tests (AndroidKeyStore is unavailable on JVM). */
    internal fun testCodec(key: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }): Codec =
        object : Codec {
            private val secretKey = javax.crypto.spec.SecretKeySpec(key, "AES")
            override fun encrypt(plain: String): String {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
                cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
                val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                val packed = ByteArray(iv.size + ct.size)
                System.arraycopy(iv, 0, packed, 0, iv.size)
                System.arraycopy(ct, 0, packed, iv.size, ct.size)
                return PREFIX + BridgeCrypto.b64(packed)
            }

            override fun decrypt(sealed: String): String? = runCatching {
                val packed = BridgeCrypto.unb64(sealed.removePrefix(PREFIX)) ?: return null
                if (packed.size <= IV_BYTES + 16) return null
                val iv = packed.copyOfRange(0, IV_BYTES)
                val ct = packed.copyOfRange(IV_BYTES, packed.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }.getOrNull()
        }
}
