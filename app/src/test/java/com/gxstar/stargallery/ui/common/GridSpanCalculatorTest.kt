package com.gxstar.stargallery.ui.common

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class GridSpanCalculatorTest {

    @Test
    fun portraitPhoneWidth_usesFourColumns() {
        assertEquals(4, GridSpanCalculator.calculateOptimalSpanCount(375f))
    }

    @Test
    fun landscapePhoneWidth_usesEightColumns() {
        assertEquals(8, GridSpanCalculator.calculateOptimalSpanCount(817f))
    }

    @Test
    fun narrowWidth_clampsToMin() {
        assertEquals(3, GridSpanCalculator.calculateOptimalSpanCount(200f))
    }

    @Test
    fun wideWidth_clampsToMax() {
        assertEquals(12, GridSpanCalculator.calculateOptimalSpanCount(1600f))
    }

    @Test
    fun portraitSetting_doesNotLeakToLandscape() {
        val prefs = InMemoryPrefs().apply { edit().putInt("span_count_portrait", 5).apply() }
        assertEquals(5, GridSpanPreferences.resolveForOrientation(prefs, "span_count", false, 8))
        assertEquals(8, GridSpanPreferences.resolveForOrientation(prefs, "span_count", true, 8))
    }

    @Test
    fun explicitLandscapeSetting_winsOverFallback() {
        val prefs = InMemoryPrefs().apply { edit().putInt("span_count_landscape", 6).apply() }
        assertEquals(6, GridSpanPreferences.resolveForOrientation(prefs, "span_count", true, 8))
    }

    private class InMemoryPrefs : SharedPreferences {
        private val store = mutableMapOf<String, Any>()

        override fun getAll(): MutableMap<String, *> = store.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = store[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = store.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { if (value != null) store[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { store[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { store[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { store[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { store[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { store.remove(key) }
            override fun clear(): SharedPreferences.Editor = apply { store.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
