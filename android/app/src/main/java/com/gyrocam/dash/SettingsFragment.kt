package com.gyrocam.dash

import android.os.Bundle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat

/** The settings sheet; values persist in the default SharedPreferences, which MainActivity listens to. */
class SettingsFragment : PreferenceFragmentCompat() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preferences, rootKey)
        // the camera and the frame orientation can't change under a running recorder
        mapOf(
            "camera" to "Stop recording before switching cameras",
            "orientation" to "Stop recording before changing orientation",
        ).forEach { (key, msg) ->
            findPreference<Preference>(key)?.setOnPreferenceChangeListener { _, _ ->
                val main = activity as? MainActivity
                if (main?.recording == true) { main.toast(msg); false } else true
            }
        }
    }
}
