package com.ilkay.redmigateway.security

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretPrefsTest {

    private class MemoryPrefs : SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = MemoryEditor(data)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class MemoryEditor(private val data: MutableMap<String, Any?>) : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key) }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clearAll) data.clear()
            removals.forEach { data.remove(it) }
            data.putAll(pending)
        }
    }

    @Test
    fun putAndGetRoundTripsEncryptedValue() {
        val prefs = MemoryPrefs()
        val codec = SecretPrefs.testCodec()
        SecretPrefs.putSecret(prefs.edit(), "secret", "super-secret-value", codec).apply()
        val stored = prefs.getString("secret", null)!!
        assertTrue(stored.startsWith(SecretPrefs.PREFIX))
        assertNotEquals("super-secret-value", stored)
        assertEquals("super-secret-value", SecretPrefs.getSecret(prefs, "secret", codec))
    }

    @Test
    fun lazyMigrationUpgradesPlaintextWithoutDataLoss() {
        val prefs = MemoryPrefs()
        val codec = SecretPrefs.testCodec()
        prefs.edit().putString("secret", "legacy-plaintext-key").apply()
        assertEquals("legacy-plaintext-key", SecretPrefs.getSecret(prefs, "secret", codec))
        val upgraded = prefs.getString("secret", null)!!
        assertTrue(upgraded.startsWith(SecretPrefs.PREFIX))
        assertEquals("legacy-plaintext-key", SecretPrefs.getSecret(prefs, "secret", codec))
    }

    @Test
    fun failedEncryptPreservesPlaintextOnWriteAndRead() {
        val prefs = MemoryPrefs()
        val brokenCodec = object : SecretPrefs.Codec {
            override fun encrypt(plain: String): String? = null
            override fun decrypt(sealed: String): String? = null
        }
        SecretPrefs.putSecret(prefs.edit(), "secret", "keep-me", brokenCodec).apply()
        assertEquals("keep-me", prefs.getString("secret", null))
        assertEquals("keep-me", SecretPrefs.getSecret(prefs, "secret", brokenCodec))
    }

    @Test
    fun corruptSealedValueReturnsNull() {
        val prefs = MemoryPrefs()
        val codec = SecretPrefs.testCodec()
        prefs.edit().putString("secret", "${SecretPrefs.PREFIX}not-valid-base64!!!").apply()
        assertNull(SecretPrefs.getSecret(prefs, "secret", codec))
    }
}
