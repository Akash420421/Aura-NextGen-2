package com.example.gemini.data.live

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceFeatureFlagsTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) pending[k] = v?.toSet() }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = REMOVE }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) if (v === REMOVE) data.remove(k) else data[k] = v
            }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        companion object { private val REMOVE = Any() }
    }

    @After
    fun tearDown() {
        VoiceFeatureFlags.resetForTests()
    }

    @Test
    fun coreFlagsDefaultOnOptInFlagsDefaultOffAndPersistInPrefs() {
        val prefs = InMemorySharedPreferences()
        VoiceFeatureFlags.bindForTests(prefs)
        assertTrue(VoiceFeatureFlags.frameRegistry.value)
        assertTrue(VoiceFeatureFlags.freshnessGate.value)
        assertTrue(VoiceFeatureFlags.coordTools.value)
        assertTrue(VoiceFeatureFlags.targetRisk.value)
        assertTrue(VoiceFeatureFlags.taskAnchor.value)
        assertTrue(VoiceFeatureFlags.dmShaping.value)
        assertFalse(VoiceFeatureFlags.dmOcrFallback.value)
        assertTrue(VoiceFeatureFlags.inkOverlay.value)
        assertTrue(VoiceFeatureFlags.animatedInk.value)
        assertTrue(VoiceFeatureFlags.notifications2a.value)
        assertTrue(VoiceFeatureFlags.voiceCues.value)
        assertFalse(VoiceFeatureFlags.petCompanion.value)

        VoiceFeatureFlags.coordTools.set(false)
        assertFalse(prefs.getBoolean("vf_coord_tools", true))
        assertFalse(VoiceFeatureFlags.coordTools.value)
        VoiceFeatureFlags.petCompanion.set(true)
        assertTrue(prefs.getBoolean("vf_pet_companion", false))
        assertTrue(VoiceFeatureFlags.petCompanion.value)
    }
}
