package hassava.wear

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Raise-to-talk settings (issue #49). Plain SharedPreferences: these are
 * feature flags, not tokens (spec 01: tokens go in the secure storage).
 *
 * - enabled: off by default (spec 01 § Later: raise to talk § Rules); the
 *   app toggle and the automatic battery cutoff both write it.
 * - batteryCutoffPercent: below this level, discharging, the feature
 *   switches itself off (owner decision 2026-12-27: 20%).
 */
class RaiseToTalkSettings(context: Context) {

    val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(on: Boolean) {
        prefs.edit { putBoolean(KEY_ENABLED, on) }
    }

    fun batteryCutoffPercent(): Int =
        prefs.getInt(KEY_BATTERY_CUTOFF, DEFAULT_BATTERY_CUTOFF_PERCENT)

    companion object {
        const val PREFS_NAME = "raise_to_talk"
        const val KEY_ENABLED = "enabled"
        const val KEY_BATTERY_CUTOFF = "battery_cutoff_percent"
        const val DEFAULT_BATTERY_CUTOFF_PERCENT = 20
    }
}
