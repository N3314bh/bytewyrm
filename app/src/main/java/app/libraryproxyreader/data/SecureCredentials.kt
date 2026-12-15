package app.libraryproxyreader.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores library login credentials encrypted at rest using Android Keystore.
 * Credentials are only ever used to auto-fill the user's own configured library portal.
 */
class SecureCredentials(context: Context) {

    private val prefs: SharedPreferences? = createEncryptedPrefs(context.applicationContext)

    val isAvailable: Boolean
        get() = prefs != null

    var username: String
        get() = prefs?.getString(KEY_USERNAME, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_USERNAME, value)?.apply()
        }

    var password: String
        get() = prefs?.getString(KEY_PASSWORD, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_PASSWORD, value)?.apply()
        }

    fun hasCredentials(): Boolean = username.isNotBlank() && password.isNotBlank()

    fun clear() {
        prefs?.edit()?.remove(KEY_USERNAME)?.remove(KEY_PASSWORD)?.apply()
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences? {
        fun tryCreate(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        // First attempt; if the stored keyset is unreadable, delete and recreate once.
        runCatching { return tryCreate() }
        runCatching { context.deleteSharedPreferences(FILE_NAME) }
        // Fail closed: never fall back to plaintext SharedPreferences.
        return runCatching { tryCreate() }.getOrNull()
    }

    companion object {
        private const val FILE_NAME = "secure_library_creds"
        private const val KEY_USERNAME = "library_username"
        private const val KEY_PASSWORD = "library_password"
    }
}
