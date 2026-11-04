package app.kuantum.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets at rest (account keys, session state, server password) are sealed with an AES-256-GCM
 * key that lives in the Android Keystore and can't be extracted from this device.
 */
class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences("kuantum.secure", Context.MODE_PRIVATE)
    @Volatile private var cachedKey: SecretKey? = null
    private val key: SecretKey get() = cachedKey ?: loadOrCreateKey().also { cachedKey = it }

    fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        return cipher.iv + cipher.doFinal(plain)
    }

    fun open(sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV_LEN))
        return cipher.doFinal(sealed, IV_LEN, sealed.size - IV_LEN)
    }

    fun putBytes(name: String, value: ByteArray?) = prefs.edit(commit = true) {
        if (value == null) remove(name) else putString(name, Base64.encodeToString(seal(value), Base64.NO_WRAP))
    }

    fun getBytes(name: String): ByteArray? =
        prefs.getString(name, null)?.let { open(Base64.decode(it, Base64.NO_WRAP)) }

    fun putString(name: String, value: String?) = putBytes(name, value?.toByteArray())

    fun getString(name: String): String? = getBytes(name)?.decodeToString()

    fun putLong(name: String, value: Long) = prefs.edit { putLong(name, value) }

    fun getLong(name: String): Long = prefs.getLong(name, 0)

    /** Forget everything, including the Keystore key. */
    fun wipe() {
        prefs.edit(commit = true) { clear() }
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
        cachedKey = null // the next seal() creates a fresh Keystore key
    }

    private fun loadOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "kuantum.master"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN = 12
    }
}
