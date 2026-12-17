package cc.noharry.agent.appserver.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore AES-256-GCM key-encryption-key (KEK) wrapper for encrypting profile credentials at rest.
 * Falls back cleanly to a process-scoped AES-256 key when `AndroidKeyStore` is absent (e.g. Robolectric JVM tests)
 * only when [allowTestFallback] is true.
 */
@ExperimentalAppServerApi
class AndroidKeystoreKek(
    val keyAlias: String = DEFAULT_ALIAS,
    private val allowTestFallback: Boolean = false,
) {
    private var fallbackKey: SecretKey? = null
    private val random = SecureRandom()

    init {
        require(keyAlias.isNotBlank()) { "keyAlias must not be blank." }
    }

    /** Encrypts [plaintext] with AES-256-GCM; output format is `[ivLen:1][iv:12][ciphertext+tag]`. */
    fun wrap(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray {
        val key = resolveOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
        val iv = cipher.iv
        require(iv.size == IV_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        val body = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + body.size).apply {
            this[0] = iv.size.toByte()
            iv.copyInto(this, 1)
            body.copyInto(this, 1 + iv.size)
        }
    }

    /** Decrypts a payload previously produced by [wrap]. */
    fun unwrap(wrapped: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray {
        require(wrapped.size > 1 + IV_BYTES) { "Wrapped payload is too short." }
        val ivLen = wrapped[0].toInt() and 0xFF
        require(ivLen == IV_BYTES && wrapped.size > 1 + ivLen) { "Invalid GCM IV length: $ivLen" }
        val iv = wrapped.copyOfRange(1, 1 + ivLen)
        val body = wrapped.copyOfRange(1 + ivLen, wrapped.size)
        val key = resolveOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
        return cipher.doFinal(body)
    }

    private fun resolveOrCreateKey(): SecretKey = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey) ?: generateKeystoreKey()
    }.getOrElse { err ->
        if (!allowTestFallback) throw IllegalStateException("AndroidKeyStore unavailable for alias '$keyAlias'.", err)
        synchronized(this) {
            fallbackKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES)
                .apply { init(KEY_BITS, random) }
                .generateKey()
                .also { fallbackKey = it }
        }
    }

    private fun generateKeystoreKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    companion object {
        const val DEFAULT_ALIAS: String = "cc.noharry.agent.appserver.kek"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BITS = 256
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}
