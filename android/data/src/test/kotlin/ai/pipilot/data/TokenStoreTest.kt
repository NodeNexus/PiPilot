package ai.pipilot.data

import ai.pipilot.data.local.Crypter
import ai.pipilot.data.local.EncryptedTokenStore
import ai.pipilot.data.local.StoredSession
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Same AES-GCM layout as KeystoreCrypter, with a software key (Robolectric has no AndroidKeyStore). */
class SoftwareCrypter : Crypter {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    override fun encrypt(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return iv + c.doFinal(plain)
    }
    override fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12)) }
        return c.doFinal(blob, 12, blob.size - 12)
    }
}

@RunWith(RobolectricTestRunner::class)
class TokenStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val session = StoredSession("https://pi.tail.ts.net:7443", "dev", "Pixel", "owner", "eyJ.secret-access", 1L, "fam.secret-refresh", 2L)

    @Test fun roundTripsAndNeverStoresPlaintext() = runBlocking {
        val file = tmp.newFile("secure.preferences_pb").also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + SupervisorJob())) { file }
        val store = EncryptedTokenStore(ds, SoftwareCrypter())
        assertNull(store.read())
        store.write(session)
        assertEquals(session, store.read())
        val raw = file.readBytes().decodeToString()
        assertFalse(raw.contains("secret-access"))
        assertFalse(raw.contains("secret-refresh"))
        store.write(null)
        assertNull(store.read())
    }

    @Test fun unreadableBlobMeansUnpaired() = runBlocking {
        val file = tmp.newFile("secure2.preferences_pb").also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + SupervisorJob())) { file }
        EncryptedTokenStore(ds, SoftwareCrypter()).write(session)
        // A different key (e.g. app data restored onto another phone) cannot decrypt.
        assertNull(EncryptedTokenStore(ds, SoftwareCrypter()).read())
    }
}
