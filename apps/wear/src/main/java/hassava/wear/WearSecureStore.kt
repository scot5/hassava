package hassava.wear

import android.content.Context
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import hassava.core.SecureStore

/**
 * Token storage in Android's encrypted shared preferences, backed by the
 * Android Keystore (spec 01: tokens go in the platform's secure storage,
 * never in plain files or logs).
 *
 * Mirrors [hassava.app.AndroidSecureStore] on the phone.
 */
class WearSecureStore(context: Context) : SecureStore {

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "hassava_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override suspend fun get(key: String): String? = prefs.getString(key, null)

    override suspend fun put(key: String, value: String) {
        prefs.edit { putString(key, value) }
    }

    override suspend fun putAll(values: Map<String, String>) {
        prefs.edit {
            for ((key, value) in values) {
                putString(key, value)
            }
        }
    }

    override suspend fun delete(key: String) {
        prefs.edit { remove(key) }
    }
}
