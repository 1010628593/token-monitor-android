package io.github.u1010628593.tokenmonitor.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore

val Context.remoteDataStore by preferencesDataStore(name = "remote")

object RemoteKeys {
    val island = booleanPreferencesKey("island")
    val failures = intPreferencesKey("failures")
}
