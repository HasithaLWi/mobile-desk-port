package dev.deskbridge.app.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Triggers Android's native `BiometricPrompt` (Fingerprint / Face / Device PIN) before signing
 * a PC authorization challenge with the paired device's ECDSA P-256 identity key.
 * Raw fingerprint data never leaves the Android TEE/StrongBox.
 */
object BiometricAuthHelper {
    fun requestApproval(
        activity: FragmentActivity,
        actionLabel: String,
        onApproved: () -> Unit,
        onDenied: (String) -> Unit,
    ) {
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onApproved()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onDenied(errString.toString())
                }

                override fun onAuthenticationFailed() {
                    // User can retry within the system dialog.
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Approve PC Action")
            .setSubtitle(actionLabel)
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
            .build()
        prompt.authenticate(info)
    }
}
