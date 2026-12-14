package com.czplayer.core.security

import android.content.Context
import android.content.SharedPreferences
import com.czplayer.core.autoskip.AutoSkipProfile
import com.czplayer.core.autoskip.AutoSkipSettings
import com.czplayer.core.autoskip.ConvenienceBehavior
import com.czplayer.core.engine.SubtitleStyleConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PinManager @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasPin(): Boolean =
        !prefs.getString(KEY_PIN_HASH, null).isNullOrBlank() &&
            !prefs.getString(KEY_PIN_SALT, null).isNullOrBlank()

    fun setPin(pin: String) {
        require(pin.length >= 4) { "PIN minimal 4 karakter" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = pbkdf2(pin, salt)
        prefs.edit()
            .putString(KEY_PIN_SALT, Base64.getEncoder().encodeToString(salt))
            .putString(KEY_PIN_HASH, Base64.getEncoder().encodeToString(hash))
            .apply()
    }

    fun verifyPin(pin: String): Boolean {
        val saltB64 = prefs.getString(KEY_PIN_SALT, null) ?: return false
        val hashB64 = prefs.getString(KEY_PIN_HASH, null) ?: return false
        val salt = Base64.getDecoder().decode(saltB64)
        val expected = Base64.getDecoder().decode(hashB64)
        val actual = pbkdf2(pin, salt)
        return MessageDigest.isEqual(expected, actual)
    }

    fun clearPin() {
        prefs.edit()
            .remove(KEY_PIN_SALT)
            .remove(KEY_PIN_HASH)
            .apply()
    }

    fun isBiometricEnabled(): Boolean = prefs.getBoolean(KEY_BIOMETRIC_ENABLED, false)

    fun setBiometricEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, enabled).apply()
    }

    fun loadAutoSkipSettings(): AutoSkipSettings {
        val enabled = prefs.getBoolean(KEY_AUTOSKIP_ENABLED, true)
        val profileName = prefs.getString(KEY_AUTOSKIP_PROFILE, AutoSkipProfile.STRICT.name)
        val profile = runCatching { AutoSkipProfile.valueOf(profileName ?: "") }
            .getOrDefault(AutoSkipProfile.STRICT)
        val behaviorName = prefs.getString(KEY_CONVENIENCE_BEHAVIOR, ConvenienceBehavior.INSTANT_SKIP.name)
        val behavior = runCatching { ConvenienceBehavior.valueOf(behaviorName ?: "") }
            .getOrDefault(ConvenienceBehavior.INSTANT_SKIP)
        val rangeMode = prefs.getBoolean(KEY_RANGE_MODE, false)
        val blurMute = prefs.getBoolean(KEY_BLUR_MUTE_AUDIO, true)

        return AutoSkipSettings(
            enabled = enabled,
            profile = profile,
            convenienceBehavior = behavior,
            rangeMode = rangeMode,
            blurAlsoMutesAudio = blurMute
        )
    }

    fun saveAutoSkipSettings(settings: AutoSkipSettings) {
        prefs.edit()
            .putBoolean(KEY_AUTOSKIP_ENABLED, settings.enabled)
            .putString(KEY_AUTOSKIP_PROFILE, settings.profile.name)
            .putString(KEY_CONVENIENCE_BEHAVIOR, settings.convenienceBehavior.name)
            .putBoolean(KEY_RANGE_MODE, settings.rangeMode)
            .putBoolean(KEY_BLUR_MUTE_AUDIO, settings.blurAlsoMutesAudio)
            .apply()
    }

    fun loadSubtitleStyle(): SubtitleStyleConfig {
        val default = SubtitleStyleConfig()
        return SubtitleStyleConfig(
            fontFamily = prefs.getString(KEY_SUB_FONT_FAMILY, default.fontFamily) ?: default.fontFamily,
            fontSize = prefs.getInt(KEY_SUB_FONT_SIZE, default.fontSize).coerceIn(16, 64),
            fontSizeScale = prefs.getFloat(KEY_SUB_FONT_SCALE, default.fontSizeScale).coerceIn(0.4f, 3.0f),
            bold = prefs.getBoolean(KEY_SUB_BOLD, default.bold),
            bottomPosPercent = prefs.getInt(KEY_SUB_POS, default.bottomPosPercent).coerceIn(10, 120),
            textColorHex = prefs.getString(KEY_SUB_COLOR, default.textColorHex) ?: default.textColorHex,
            borderSize = prefs.getFloat(KEY_SUB_BORDER, default.borderSize).coerceIn(0f, 5f),
            backgroundBoxColorHex = prefs.getString(KEY_SUB_BG, default.backgroundBoxColorHex) ?: default.backgroundBoxColorHex,
            assOverrideMode = prefs.getString(KEY_SUB_ASS_MODE, default.assOverrideMode) ?: default.assOverrideMode
        )
    }

    fun saveSubtitleStyle(style: SubtitleStyleConfig) {
        prefs.edit()
            .putString(KEY_SUB_FONT_FAMILY, style.fontFamily)
            .putInt(KEY_SUB_FONT_SIZE, style.fontSize)
            .putFloat(KEY_SUB_FONT_SCALE, style.fontSizeScale)
            .putBoolean(KEY_SUB_BOLD, style.bold)
            .putInt(KEY_SUB_POS, style.bottomPosPercent)
            .putString(KEY_SUB_COLOR, style.textColorHex)
            .putFloat(KEY_SUB_BORDER, style.borderSize)
            .putString(KEY_SUB_BG, style.backgroundBoxColorHex)
            .putString(KEY_SUB_ASS_MODE, style.assOverrideMode)
            .apply()
    }

    private fun pbkdf2(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
    }

    companion object {
        private const val PREFS_NAME = "czplayer_security_prefs"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_BIOMETRIC_ENABLED = "biometric_enabled"
        private const val KEY_AUTOSKIP_ENABLED = "autoskip_enabled"
        private const val KEY_AUTOSKIP_PROFILE = "autoskip_profile"
        private const val KEY_CONVENIENCE_BEHAVIOR = "convenience_behavior"
        private const val KEY_RANGE_MODE = "autoskip_range_mode"
        private const val KEY_BLUR_MUTE_AUDIO = "autoskip_blur_mute"
        private const val KEY_SUB_FONT_FAMILY = "sub_font_family"
        private const val KEY_SUB_FONT_SIZE = "sub_font_size"
        private const val KEY_SUB_FONT_SCALE = "sub_font_scale"
        private const val KEY_SUB_BOLD = "sub_bold"
        private const val KEY_SUB_POS = "sub_pos"
        private const val KEY_SUB_COLOR = "sub_color"
        private const val KEY_SUB_BORDER = "sub_border"
        private const val KEY_SUB_BG = "sub_bg"
        private const val KEY_SUB_ASS_MODE = "sub_ass_mode"
        private const val ITERATIONS = 100_000
    }
}
