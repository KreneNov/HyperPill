package io.github.hyperpill.config

import android.content.SharedPreferences
import io.github.hyperpill.model.PillPlacementMode
import org.junit.Assert.assertEquals
import org.junit.Test

class PlacementModePrefsTest {
    private class Prefs(val map: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences, SharedPreferences.Editor {
        override fun getAll() = map
        override fun getString(key: String, defValue: String?) = map[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = map[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long) = map[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float) = map[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = map[key] as Boolean? ?: defValue
        override fun contains(key: String) = key in map
        override fun edit() = this
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun putString(key: String, value: String?) = apply { map[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = this
        override fun putInt(key: String, value: Int) = apply { map[key] = value }
        override fun putLong(key: String, value: Long) = apply { map[key] = value }
        override fun putFloat(key: String, value: Float) = apply { map[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { map[key] = value }
        override fun remove(key: String) = apply { map.remove(key) }
        override fun clear() = apply { map.clear() }
        override fun commit() = true
        override fun apply() = Unit
    }

    @Test fun preferencesSavedByAnOlderVersionKeepTheirValuesAndMeanAuto() {
        val old = Prefs(mutableMapOf("pill_height_dp" to 48, "vertical_lift_px" to 30, "config_schema_version" to 3))
        val config = HyperPillPrefs.readFromSharedPreferences(old)
        assertEquals(PillPlacementMode.AUTO, config.placementMode)
        assertEquals(48, config.pillHeightDp)
        assertEquals(30, config.verticalLiftPx)
    }

    /** Builds of v3.1.0 with the manual buttons stored a side; it must not survive their removal. */
    @Test fun aSideChosenByHandEarlierMeansAutoAndIsOverwrittenOnSave() {
        for (mode in PillPlacementMode.entries) {
            val prefs = Prefs(mutableMapOf("placement_mode" to mode.prefValue, "vertical_lift_px" to 30))
            val config = HyperPillPrefs.readFromSharedPreferences(prefs)
            assertEquals(PillPlacementMode.AUTO, config.placementMode)
            assertEquals(30, config.verticalLiftPx)
            HyperPillPrefs.writeToSharedPreferences(prefs, HyperPillConfig(placementMode = mode), 1L)
            assertEquals("auto", prefs.map["placement_mode"])
        }
    }

    @Test fun damagedValueMeansAuto() {
        assertEquals(PillPlacementMode.AUTO,
            HyperPillPrefs.readFromSharedPreferences(Prefs(mutableMapOf("placement_mode" to "??"))).placementMode)
    }
}
