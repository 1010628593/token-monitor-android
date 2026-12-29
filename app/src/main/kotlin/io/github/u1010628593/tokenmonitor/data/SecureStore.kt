@file:Suppress("DEPRECATION")

package io.github.u1010628593.tokenmonitor.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import io.github.u1010628593.tokenmonitor.core.normalizeHubUrl

// Keep the endpoint and its credential together across edits, restarts and background reads.
class HubConnection(val url: String, val secret: String)

class SecureStore(context: Context) {
    private val preferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun read(): HubConnection? {
        val url = normalizeHubUrl(preferences.getString("url", null) ?: return null) ?: return null
        val secret = preferences.getString("secret", null) ?: return null
        return HubConnection(url, secret)
    }

    fun write(connection: HubConnection) {
        check(preferences.edit()
            .putString("url", connection.url)
            .putString("secret", connection.secret)
            .commit())
    }

    private companion object {
        const val FILE = "hub_secret"
    }
}
