package io.github.hyperpill.ui

import android.content.Intent
import android.content.SharedPreferences
import io.github.hyperpill.anim.ImmersiveMediaController
import io.github.hyperpill.anim.ImmersiveMediaController.State
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.config.HyperPillPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class HyperGlassMaterialTest {
    private val defaults = HyperPillConfig.DEFAULT

    @Test fun legacyPreferencesDefaultToSyncAndRoundTripAnExplicitOptOut() {
        val values = mutableMapOf<String, Any?>("config_schema_version" to 3, "background_blur_radius_px" to 47)
        val prefs = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "edit" -> proxy
                "apply" -> null
                "getBoolean", "getString", "getInt" -> values[args[0]] ?: args[1]
                "putString", "putInt", "putBoolean", "putLong" -> {
                    values[args[0] as String] = args[1]
                    proxy
                }
                else -> error(method.name)
            }
        } as SharedPreferences
        val old = HyperPillPrefs.readFromSharedPreferences(prefs)
        assertTrue(old.useHyperGlass)
        assertEquals(47, old.backgroundBlurRadiusPx)
        val classic = old.copy(liquidGlass = false)
        HyperPillPrefs.writeToSharedPreferences(prefs, classic, 20L)
        assertEquals(classic, HyperPillPrefs.readFromSharedPreferences(prefs))
        assertTrue(classic.effectiveMiniEqualizerEnabled)
        assertFalse(old.copy(liquidGlassEnabled = false).useHyperGlass)
    }

    private class Extras : Intent() {
        val values = mutableMapOf<String, Any?>()
        override fun hasExtra(name: String) = values.containsKey(name)
        override fun putExtra(name: String, value: Boolean) = apply { values[name] = value }
        override fun putExtra(name: String, value: Long) = apply { values[name] = value }
        override fun putExtra(name: String, value: Int) = apply { values[name] = value }
        override fun putExtra(name: String, value: String?) = apply { values[name] = value }
        override fun getBooleanExtra(name: String, defaultValue: Boolean) = values[name] as? Boolean ?: defaultValue
        override fun getIntExtra(name: String, defaultValue: Int) = values[name] as? Int ?: defaultValue
        override fun getLongExtra(name: String, defaultValue: Long) = values[name] as? Long ?: defaultValue
        override fun getStringExtra(name: String) = values[name] as? String
    }

    @Test fun broadcastHotReloadChangesMaterialOnceAndRetainsUnrelatedSettings() {
        val extras = Extras()
        val state = GlassBlurState()
        assertTrue(state.update(defaults, true, false, 1f, false))
        for (sync in listOf(false, true)) {
            val edited = defaults.copy(liquidGlass = sync, aodAlphaPercent = 70)
            HyperPillPrefs.putConfigExtras(extras, edited, 200L)
            val (fresh, timestamp) = requireNotNull(HyperPillPrefs.readConfigFromIntent(extras))
            assertEquals(edited, fresh)
            assertEquals(200L, timestamp)
            assertTrue(state.update(fresh, true, false, 1f, false))
            assertFalse(state.update(fresh.copy(edgeSheenEnabled = false), true, false, 1f, false))
        }
        extras.values.remove(HyperPillPrefs.KEY_LIQUID_GLASS)
        assertTrue(requireNotNull(HyperPillPrefs.readConfigFromIntent(extras)).first.liquidGlass)
    }

    @Test fun oneEnableAndOneReleaseAcross120HzReversalsAndRest() {
        val state = GlassBlurState()
        val motion = ImmersiveMediaController(3f)
        var changes = 0
        fun step(count: Int) = repeat(count) {
            motion.step(1f / 120f)
            val visible = motion.state != State.HIDDEN
            if (state.update(defaults, visible, false, motion.flight, false)) changes++
            assertEquals(visible && motion.flight > 0.01f, state.active)
        }
        step(5)
        motion.expand()
        step(20)
        motion.collapse()
        step(4)
        motion.expand()
        step(300)
        assertEquals(State.SHOWN, motion.state)
        assertEquals(1, changes)
        motion.collapse()
        step(120)
        assertEquals(State.HIDDEN, motion.state)
        assertEquals(2, changes)
    }

    class VendorView {
        var writes = 0
        fun setMiGlass(params: FloatArray) {
            require(params.size == 42)
            writes++
        }
    }

    @Test fun vendorCallsUseOneFloatArrayAndTolerateMissingOrRejectingMethods() {
        val view = VendorView()
        val method = view.javaClass.getMethod("setMiGlass", FloatArray::class.java)
        val valid = GlassCall(method, FloatArray(42))
        assertTrue(valid.apply(view))
        assertFalse(GlassCall(null).apply(view))
        assertFalse(GlassCall(method, FloatArray(1)).apply(view))
        assertTrue(valid.apply(view))
        assertEquals(2, view.writes)
    }

    @Test fun thresholdAodHiddenAndZeroRadiusReleaseWithoutRepeatedWrites() {
        val state = GlassBlurState()
        assertFalse(state.update(defaults, true, false, 0.01f, false))
        assertTrue(state.update(defaults, true, false, 0.011f, false))
        assertTrue(state.update(defaults, true, true, 1f, false))
        repeat(120) { assertFalse(state.update(defaults, true, true, 1f, true)) }
        assertFalse(state.active)
        assertTrue(state.update(defaults, true, false, 1f, true))
        assertTrue(state.update(defaults, false, false, 1f, true))
        assertFalse(state.active)
        assertFalse(state.update(defaults.copy(backgroundBlurRadiusPx = 0), true, false, 1f, true))
        assertTrue(state.update(defaults, true, false, 1f, true))
        assertTrue(state.update(defaults.copy(backgroundBlurRadiusPx = 0), true, false, 1f, true))
        assertFalse(state.active)
    }
}
