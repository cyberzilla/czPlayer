package com.czplayer.core.security

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BiometricGuard @Inject constructor(
    private val pinManager: PinManager
) {
    fun canAuthenticateBiometric(context: Context): Boolean {
        val mgr = BiometricManager.from(context)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        return mgr.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun requireAuthorization(
        activity: FragmentActivity,
        title: String = "Verifikasi Mode Aman",
        subtitle: String = "Masukkan PIN untuk mengakses pengaturan sensor atau editor .pbf",
        onAuthorized: () -> Unit,
        onDenied: () -> Unit = {}
    ) {
        if (!pinManager.hasPin()) {
            onAuthorized()
            return
        }

        if (pinManager.isBiometricEnabled() && canAuthenticateBiometric(activity)) {
            showBiometricPrompt(
                activity = activity,
                title = title,
                subtitle = subtitle,
                onSuccess = onAuthorized,
                onFallbackToPin = { showPinDialog(activity, title, onAuthorized, onDenied) }
            )
        } else {
            showPinDialog(activity, title, onAuthorized, onDenied)
        }
    }

    private fun showBiometricPrompt(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onFallbackToPin: () -> Unit
    ) {
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFallbackToPin()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButtonText("Gunakan PIN")
            .build()
        prompt.authenticate(info)
    }

    fun showPinDialog(
        activity: FragmentActivity,
        title: String,
        onAuthorized: () -> Unit,
        onDenied: () -> Unit = {}
    ) {
        val input = EditText(activity).apply {
            hint = "Masukkan PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(activity).apply {
            setPadding(48, 24, 48, 8)
            addView(input)
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("Buka") { _, _ ->
                val entered = input.text?.toString().orEmpty()
                if (pinManager.verifyPin(entered)) {
                    onAuthorized()
                } else {
                    Toast.makeText(activity, "PIN salah", Toast.LENGTH_SHORT).show()
                    onDenied()
                }
            }
            .setNegativeButton("Batal") { _, _ -> onDenied() }
            .setOnCancelListener { onDenied() }
            .show()
    }

    fun showSetupPinDialog(
        activity: FragmentActivity,
        onCompleted: () -> Unit = {}
    ) {
        val pinInput = EditText(activity).apply {
            hint = "PIN Baru (min 4 angka)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val confirmInput = EditText(activity).apply {
            hint = "Ulangi PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(pinInput)
            addView(confirmInput)
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle("Atur PIN Strict Mode")
            .setMessage("PIN digunakan untuk mengunci perubahan mode auto-skip dan editor .pbf.")
            .setView(container)
            .setPositiveButton("Simpan") { _, _ ->
                val p1 = pinInput.text?.toString().orEmpty()
                val p2 = confirmInput.text?.toString().orEmpty()
                when {
                    p1.length < 4 -> Toast.makeText(activity, "PIN minimal 4 angka", Toast.LENGTH_SHORT).show()
                    p1 != p2 -> Toast.makeText(activity, "PIN tidak cocok", Toast.LENGTH_SHORT).show()
                    else -> {
                        pinManager.setPin(p1)
                        Toast.makeText(activity, "PIN Strict Mode aktif", Toast.LENGTH_SHORT).show()
                        onCompleted()
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }
}
