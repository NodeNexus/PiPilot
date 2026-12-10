package ai.pipilot.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import ai.pipilot.data.remote.PiJson
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Everything needed to talk to one paired Pi. Persisted only encrypted. */
@Serializable
data class StoredSession(
    val baseUrl: String,
    val deviceId: String,
    val deviceName: String,
    val role: String,
    val accessToken: String,
    val accessExpiresAt: Long,
    val refreshToken: String,
    val refreshExpiresAt: Long,
    /** Same-network addresses and the certificate to expect there, as told by the Pi. */
    val lanUrls: List<String> = emptyList(),
    val lanPin: String? = null,
)

/** Symmetric encryption of small secrets. */
interface Crypter {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
}

/**
 * AES-256-GCM with a non-exportable Android Keystore key. The 12-byte IV is prepended
 * to the ciphertext. Tokens therefore never touch disk in plaintext and are useless if
 * the app data is copied to another device.
 */
class KeystoreCrypter(private val alias: String = "pipilot.tokens.v1") : Crypter {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }
}

interface TokenStore {
    suspend fun read(): StoredSession?
    suspend fun write(session: StoredSession?)
}

private val Context.secureData: DataStore<Preferences> by preferencesDataStore(name = "pipilot_secure")

/** DataStore-backed store holding only the encrypted session blob. */
class EncryptedTokenStore(
    private val store: DataStore<Preferences>,
    private val crypter: Crypter,
) : TokenStore {
    constructor(context: Context) : this(context.secureData, KeystoreCrypter())

    private val key = stringPreferencesKey("session")

    override suspend fun read(): StoredSession? {
        val blob = store.data.first()[key] ?: return null
        return runCatching {
            val plain = crypter.decrypt(Base64.decode(blob, Base64.NO_WRAP))
            PiJson.decodeFromString(StoredSession.serializer(), plain.decodeToString())
        }.getOrNull() // key invalidated (e.g. device restore) → treat as unpaired
    }

    override suspend fun write(session: StoredSession?) {
        store.edit { prefs ->
            if (session == null) prefs.remove(key)
            else {
                val plain = PiJson.encodeToString(StoredSession.serializer(), session).encodeToByteArray()
                prefs[key] = Base64.encodeToString(crypter.encrypt(plain), Base64.NO_WRAP)
            }
        }
    }
}
