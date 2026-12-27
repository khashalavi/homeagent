package dev.homeagent.app.device

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import dev.homeagent.core.settings.Secret
import dev.homeagent.core.settings.SecretStore
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AES-256-GCM with a key that never leaves the Android Keystore. Used instead of
 * EncryptedSharedPreferences, which Google has deprecated.
 */
class KeystoreSecretStore(context: Context) : SecretStore {
    private val preferences = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val cache = mutableMapOf<Secret, String?>()
    private val mutableStored = MutableStateFlow(Secret.entries.filter { preferences.contains(it.name) }.toSet())

    /** Which secrets exist, for the UI. It never shows the values. */
    val stored: StateFlow<Set<Secret>> = mutableStored.asStateFlow()

    @Synchronized
    override fun get(secret: Secret): String? = cache.getOrPut(secret) {
        val encoded = preferences.getString(secret.name, null) ?: return@getOrPut null
        try {
            decrypt(secret, Base64.decode(encoded, Base64.NO_WRAP))
        } catch (_: GeneralSecurityException) {
            // The Keystore key is gone, for example after a restore. The value has to be entered again.
            forget(secret)
            null
        } catch (_: IllegalArgumentException) {
            forget(secret)
            null
        }
    }

    @Synchronized
    override fun set(secret: Secret, value: String?) {
        val clean = value?.trim()
        if (clean.isNullOrEmpty()) {
            cache[secret] = null
            forget(secret)
            return
        }
        val encoded = Base64.encodeToString(encrypt(secret, clean), Base64.NO_WRAP)
        preferences.edit { putString(secret.name, encoded) }
        cache[secret] = clean
        mutableStored.value += secret
    }

    private fun forget(secret: Secret) {
        preferences.edit { remove(secret.name) }
        mutableStored.value -= secret
    }

    private fun encrypt(secret: Secret, value: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key())
            updateAAD(secret.name.toByteArray())
        }
        return cipher.iv + cipher.doFinal(value.toByteArray())
    }

    private fun decrypt(secret: Secret, data: ByteArray): String {
        require(data.size > IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_BYTES))
            updateAAD(secret.name.toByteArray())
        }
        return String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES))
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "homeagent.secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
