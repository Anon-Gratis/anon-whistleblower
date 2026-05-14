package gratis.anon.whistle

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Persists in-progress submissions in EncryptedSharedPreferences.
 *
 * Backing store: AES256-GCM with a master key bound to the Android Keystore.
 * The keystore is hardware-backed on devices with Strongbox / TEE, and the key
 * never leaves the secure element. If the device is rooted or seized after the
 * draft is wiped via clear(), the prefs file is overwritten with empty values.
 *
 * NOT for tip receipts — those should be DISPLAYED ONCE and never written here.
 * The user is supposed to copy the receipt offline. Storing it locally would
 * defeat the "you cannot recover it" guarantee.
 */
class DraftStore(context: Context) {

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context, "anon_whistle_master_key")
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "anon_whistle_draft",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun get(key: String): String = prefs.getString(key, "") ?: ""
    fun set(key: String, value: String) { prefs.edit().putString(key, value).apply() }

    /** Wipe everything — called from PANIC. */
    fun clear() { prefs.edit().clear().commit() }

    /** True if any field has non-empty content. */
    fun hasContent(): Boolean = Questionnaire.FIELDS.any { get(it.key).isNotEmpty() }
}
