package ai.pipilot.app.security

import ai.pipilot.domain.repository.ApiException
import ai.pipilot.domain.repository.ApprovalSigner
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Approval signing key: EC P-256 in the Android Keystore (hardware-backed where available),
 * non-exportable, and usable only after a fresh biometric / device-credential authentication
 * for each signature. The agent stores the SPKI public key and verifies SHA256withECDSA over
 * `pipilot-approval:v1:<id>:<planHash>:<decision>`.
 */
class BiometricApprovalSigner(private val alias: String = "pipilot.approval.v1") : ApprovalSigner {
    /** Set by the foreground activity; the prompt needs one. */
    @Volatile var activity: FragmentActivity? = null

    private val ks: KeyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private val authenticators: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_STRONG

    private fun ensureKey(): PrivateKey {
        (ks.getKey(alias, null) as? PrivateKey)?.let { return it }
        val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
        else @Suppress("DEPRECATION") builder.setUserAuthenticationValidityDurationSeconds(-1)
        try {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(builder.build()) }.generateKeyPair()
        } catch (e: Exception) {
            throw ApiException(0, "NO_SECURE_LOCK", "Set up a fingerprint or screen lock on this phone to approve operations (${e.message})")
        }
        return ks.getKey(alias, null) as PrivateKey
    }

    override suspend fun publicKeySpkiBase64(): String = withContext(Dispatchers.IO) {
        ensureKey()
        Base64.encodeToString(ks.getCertificate(alias).publicKey.encoded, Base64.NO_WRAP)
    }

    override suspend fun sign(payload: String, title: String): String {
        val act = activity ?: throw ApiException(0, "NO_ACTIVITY", "Open PiPilot to approve")
        val canAuth = BiometricManager.from(act).canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) throw ApiException(0, "NO_BIOMETRIC", "No fingerprint or screen lock is set up on this phone")
        val sig = Signature.getInstance("SHA256withECDSA")
        try {
            sig.initSign(withContext(Dispatchers.IO) { ensureKey() })
        } catch (e: KeyPermanentlyInvalidatedException) {
            ks.deleteEntry(alias)
            throw ApiException(0, "KEY_INVALIDATED", "Your biometrics changed, so the approval key was reset. Re-register this phone's key in the Security center.")
        }
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val prompt = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        try {
                            val s = result.cryptoObject?.signature ?: error("no signature object")
                            s.update(payload.toByteArray(Charsets.UTF_8))
                            cont.resume(Base64.encodeToString(s.sign(), Base64.NO_WRAP))
                        } catch (e: Exception) {
                            cont.resumeWithException(ApiException(0, "SIGN_FAILED", "Signing failed: ${e.message}"))
                        }
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (cont.isActive) cont.resumeWithException(ApiException(0, "AUTH_CANCELLED", errString.toString()))
                    }
                })
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title.take(60))
                    .setSubtitle("Confirm with your fingerprint to sign this exact plan")
                    .setAllowedAuthenticators(authenticators)
                    .apply { if (authenticators and DEVICE_CREDENTIAL == 0) setNegativeButtonText("Cancel") }
                    .setConfirmationRequired(true)
                    .build()
                prompt.authenticate(info, BiometricPrompt.CryptoObject(sig))
                cont.invokeOnCancellation { prompt.cancelAuthentication() }
            }
        }
    }
}
