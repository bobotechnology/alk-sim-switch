package com.alk.simswitch

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

class SettingsStore(context: Context) {
    private val appContext = context.applicationContext

    private val plain: SharedPreferences =
        appContext.getSharedPreferences(PREFS_PLAIN, Context.MODE_PRIVATE)

    @Volatile
    private var encryptionAvailable = true

    @Volatile
    private var memoryPassword: String = ""

    private val secure: SharedPreferences? by lazy { createSecurePrefs() }

    var gateway: String
        get() = plain.getString(KEY_GATEWAY, DEFAULT_GATEWAY)?.trim().orEmpty()
            .ifBlank { DEFAULT_GATEWAY }
        set(value) = plain.edit { putString(KEY_GATEWAY, value.trim()) }

    /** Stored password. Empty string clears any previously saved value. */
    var password: String
        get() {
            if (!encryptionAvailable || secure == null) return memoryPassword
            return secure!!.getString(KEY_PASSWORD, "").orEmpty()
        }
        set(value) {
            if (!encryptionAvailable || secure == null) {
                memoryPassword = value
                return
            }
            secure!!.edit {
                if (value.isEmpty()) remove(KEY_PASSWORD) else putString(KEY_PASSWORD, value)
            }
        }

    var settingsExpanded: Boolean
        get() = plain.getBoolean(KEY_SETTINGS_EXPANDED, false)
        set(value) = plain.edit { putBoolean(KEY_SETTINGS_EXPANDED, value) }

    /** App-local last successful switch: null unknown, 0 external, 1 internal. */
    var lastSimSlot: Int?
        get() = if (plain.contains(KEY_LAST_SIM)) plain.getInt(KEY_LAST_SIM, -1).takeIf { it >= 0 } else null
        set(value) {
            plain.edit {
                if (value == null) remove(KEY_LAST_SIM) else putInt(KEY_LAST_SIM, value)
            }
        }

    val canPersistPassword: Boolean get() = encryptionAvailable && secure != null

    private fun createSecurePrefs(): SharedPreferences? {
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                PREFS_SECURE,
                masterKeyAlias,
                appContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also { encryptionAvailable = true }
        } catch (_: Exception) {
            encryptionAvailable = false
            null
        }
    }

    companion object {
        const val DEFAULT_GATEWAY = "http://192.168.100.1"
        private const val PREFS_PLAIN = "alk_settings"
        private const val PREFS_SECURE = "alk_secure"
        private const val KEY_GATEWAY = "gateway"
        private const val KEY_PASSWORD = "password"
        private const val KEY_SETTINGS_EXPANDED = "settings_expanded"
        private const val KEY_LAST_SIM = "last_sim_slot"
    }
}
