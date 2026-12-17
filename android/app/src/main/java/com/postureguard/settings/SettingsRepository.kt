package com.postureguard.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.postureguard.remote.ClassifierMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** App settings chosen by the user. */
data class AppSettings(
    /** Where classification runs (Step 8). EDGE = the same cloud client with the PC's address (optional 3-tier). */
    val classifierMode: ClassifierMode = ClassifierMode.ON_DEVICE,
    /** Address of the cloud server. Fixed (shown read-only in Settings); change [DEFAULT_SERVER_URL] for a local server. */
    val serverUrl: String = DEFAULT_SERVER_URL,
    /** Shows FPS, model timing, test mode and the Step 6 recording tools. */
    val developerTools: Boolean = false,
) {
    companion object {
        /**
         * The deployed server (Nuno, Google Cloud Run, Milan). For development against a server on the laptop,
         * change it here to http://localhost:8000 and run `adb reverse tcp:8000 tcp:8000` (emulator and USB phone).
         */
        const val DEFAULT_SERVER_URL = "https://posture-api-966260446085.europe-west8.run.app"
    }
}

private val Context.settingsDataStore by preferencesDataStore(name = "settings")

class SettingsRepository(context: Context) {

    private val dataStore = context.applicationContext.settingsDataStore

    val settings: Flow<AppSettings> = dataStore.data.map { prefs ->
        AppSettings(
            classifierMode = prefs[CLASSIFIER_MODE]
                ?.let { name -> ClassifierMode.entries.firstOrNull { it.name == name } }
                ?: ClassifierMode.ON_DEVICE,
            // Not read from storage any more: an address saved by an older version (e.g. localhost) is ignored
            serverUrl = AppSettings.DEFAULT_SERVER_URL,
            developerTools = prefs[DEVELOPER_TOOLS] ?: false,
        )
    }

    suspend fun setClassifierMode(mode: ClassifierMode) = dataStore.edit { it[CLASSIFIER_MODE] = mode.name }

    suspend fun setDeveloperTools(enabled: Boolean) = dataStore.edit { it[DEVELOPER_TOOLS] = enabled }

    private companion object {
        val CLASSIFIER_MODE = stringPreferencesKey("classifier_mode")
        val DEVELOPER_TOOLS = booleanPreferencesKey("developer_tools")
    }
}
