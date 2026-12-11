package io.github.originos.globalicons

import android.content.SharedPreferences
import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.config.PalettePreset
import io.github.originos.globalicons.config.PrefsKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleConfigTest {

    @Test
    fun defaultsMatchSpecRequirements() {
        val def = ModuleConfig.DEFAULT
        assertTrue(def.enabled)
        assertEquals(IconMode.HYBRID, def.mode)
        assertEquals(PalettePreset.SYSTEM_DEFAULT, def.palettePreset)
        assertEquals(PrefsKeys.DEFAULT_BACK_COLOR, def.customBackColor)
        assertEquals(PrefsKeys.DEFAULT_FORE_COLOR, def.customForeColor)
        assertTrue(def.excludedPackages.isEmpty())
        assertEquals(0L, def.refreshNonce)
        assertEquals(1L, def.configVersion)
    }

    @Test
    fun alphaNormalizationForcesOpaqueAlphaChannel() {
        assertEquals(0xFF123456.toInt(), ModuleConfig.ensureOpaqueAlpha(0x00123456))
        assertEquals(0xFFABCDEF.toInt(), ModuleConfig.normalizeColor(0x42ABCDEF))
        assertEquals(0xFF000000.toInt(), ModuleConfig.ensureOpaqueAlpha(0x00000000))

        val palette = PaletteColors(
            backColor = 0x00E8F5E9,
            foreColor = 0x7F1B5E20,
            mainColor = 0x102E7D32
        ).withOpaqueAlpha()
        assertEquals(0xFFE8F5E9.toInt(), palette.backColor)
        assertEquals(0xFF1B5E20.toInt(), palette.foreColor)
        assertEquals(0xFF2E7D32.toInt(), palette.mainColor)
    }

    @Test
    fun normalizedTrimsFiltersExclusionsAndClampsVersion() {
        val raw = ModuleConfig(
            enabled = false,
            mode = IconMode.FULL_MONOCHROME,
            palettePreset = PalettePreset.CUSTOM,
            customBackColor = 0x00112233,
            customForeColor = 0x12445566,
            excludedPackages = setOf("  com.discord ", "", "   ", "com.whatsapp"),
            refreshNonce = -5L,
            configVersion = 0L
        )

        val normalized = raw.normalized()
        assertFalse(normalized.enabled)
        assertEquals(IconMode.FULL_MONOCHROME, normalized.mode)
        assertEquals(PalettePreset.CUSTOM, normalized.palettePreset)
        assertEquals(0xFF112233.toInt(), normalized.customBackColor)
        assertEquals(0xFF445566.toInt(), normalized.customForeColor)
        assertEquals(setOf("com.discord", "com.whatsapp"), normalized.excludedPackages)
        assertEquals(0L, normalized.refreshNonce)
        assertEquals(1L, normalized.configVersion)
    }

    @Test
    fun isPackageExcludedHandlesNullBlankAndMembership() {
        val config = ModuleConfig(excludedPackages = setOf("com.discord", "com.whatsapp"))
        assertTrue(config.isPackageExcluded("com.discord"))
        assertTrue(config.isPackageExcluded("com.whatsapp"))
        assertFalse(config.isPackageExcluded("com.tencent.mm"))
        assertFalse(config.isPackageExcluded(null))
        assertFalse(config.isPackageExcluded(""))
        assertFalse(config.isPackageExcluded("   "))
    }

    @Test
    fun fromPreferencesRoundTripsAllFieldsAndHandlesDefaults() {
        val emptyPrefs = InMemorySharedPreferences()
        assertEquals(ModuleConfig.DEFAULT, ModuleConfig.fromPreferences(emptyPrefs))

        val populatedPrefs = InMemorySharedPreferences().apply {
            edit()
                .putBoolean(PrefsKeys.KEY_ENABLED, false)
                .putString(PrefsKeys.KEY_ICON_MODE, "FULL_MONOCHROME")
                .putString(PrefsKeys.KEY_PALETTE_PRESET, "CUSTOM")
                .putInt(PrefsKeys.KEY_CUSTOM_BACK_COLOR, 0x00E8F5E9)
                .putInt(PrefsKeys.KEY_CUSTOM_FORE_COLOR, 0x551B5E20)
                .putStringSet(PrefsKeys.KEY_EXCLUDED_PACKAGES, setOf(" com.discord ", "", "ru.sberbankmobile"))
                .putLong(PrefsKeys.KEY_REFRESH_NONCE, 7L)
                .putLong(PrefsKeys.KEY_CONFIG_VERSION, 42L)
                .commit()
        }

        val loaded = ModuleConfig.fromPreferences(populatedPrefs)
        assertFalse(loaded.enabled)
        assertEquals(IconMode.FULL_MONOCHROME, loaded.mode)
        assertEquals(PalettePreset.CUSTOM, loaded.palettePreset)
        assertEquals(0xFFE8F5E9.toInt(), loaded.customBackColor)
        assertEquals(0xFF1B5E20.toInt(), loaded.customForeColor)
        assertEquals(setOf("com.discord", "ru.sberbankmobile"), loaded.excludedPackages)
        assertEquals(7L, loaded.refreshNonce)
        assertEquals(42L, loaded.configVersion)
    }

    @Test
    fun palettePresetFromStringFallsBackToSystemDefault() {
        assertEquals(PalettePreset.SYSTEM_DEFAULT, PalettePreset.fromString(null))
        assertEquals(PalettePreset.SYSTEM_DEFAULT, PalettePreset.fromString(""))
        assertEquals(PalettePreset.SYSTEM_DEFAULT, PalettePreset.fromString("invalid"))
        assertEquals(PalettePreset.MATERIAL_YOU, PalettePreset.fromString("material_you"))
        assertEquals(PalettePreset.CUSTOM, PalettePreset.fromString(" CUSTOM "))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            val value = data[key] as? Set<String> ?: return defValues
            return value.toMutableSet()
        }

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?) = apply {
                if (key != null) pending[key] = REMOVED
            }

            override fun clear() = apply {
                clearRequested = true
            }

            override fun commit(): Boolean {
                if (clearRequested) data.clear()
                for ((k, v) in pending) {
                    if (v === REMOVED) data.remove(k) else data[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }

        private companion object {
            val REMOVED = Any()
        }
    }
}
