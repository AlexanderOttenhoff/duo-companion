package net.ottenhoff.duocompanion

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import kotlin.math.roundToInt

/** Plays the console's `haptic` pulses (the runtime's `PnRtHaptics::pulse`) on the phone's vibrator. */
class Haptics(context: Context) {
    private val resolver = context.contentResolver
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

    fun play(amplitude: Float, ms: Int, respectSystem: Boolean) {
        val v = vibrator ?: return
        if (!v.hasVibrator() || ms <= 0 || amplitude <= 0f) return
        // respect_system: the phone's "touch feedback" setting off means no pulse
        if (respectSystem && Settings.System.getInt(resolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return
        val amp = if (v.hasAmplitudeControl()) (amplitude.coerceAtMost(1f) * 255).roundToInt().coerceIn(1, 255)
        else VibrationEffect.DEFAULT_AMPLITUDE
        val effect = VibrationEffect.createOneShot(ms.coerceAtMost(MAX_MS).toLong(), amp)
        if (Build.VERSION.SDK_INT >= 33) {
            val usage = if (respectSystem) VibrationAttributes.USAGE_TOUCH else VibrationAttributes.USAGE_MEDIA
            v.vibrate(effect, VibrationAttributes.createForUsage(usage))
        } else {
            v.vibrate(effect)
        }
    }

    companion object {
        private const val MAX_MS = 2000
    }
}
