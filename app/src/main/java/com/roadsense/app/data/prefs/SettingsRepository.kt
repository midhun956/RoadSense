package com.roadsense.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.CockpitMode
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.PowerProfile
import com.roadsense.app.core.model.RecordingConfig
import com.roadsense.app.core.model.TelemetryCardType
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.core.navigation.PlaceSuggestion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "roadsense_prefs")

@Serializable
data class UserSettings(
    val vehicleType: VehicleType = VehicleType.TWO_WHEELER,
    val recordingConfig: RecordingConfig = RecordingConfig.FIXED_MOUNT,
    val powerProfile: PowerProfile = PowerProfile.BALANCED,
    val unitSystem: UnitSystem = UnitSystem.METRIC,
    val defaultCockpitMode: CockpitMode = CockpitMode.TELEMETRY,
    val keepScreenOn: Boolean = true,
    val immersiveMode: Boolean = false,
    val prefer3dMap: Boolean = true,
    val autoRideDetection: Boolean = false,
    val enabledTelemetryCards: Set<TelemetryCardType> = setOf(
        TelemetryCardType.LEAN_ANGLE,
        TelemetryCardType.G_FORCE,
        TelemetryCardType.ALTITUDE,
        TelemetryCardType.ROAD_SURFACE,
        TelemetryCardType.TRIP_DISTANCE,
        TelemetryCardType.RIDE_DURATION,
        TelemetryCardType.AVG_SPEED
    ),
    val calibration: MountingCalibration = MountingCalibration(),
    val preferredAltitudeReference: AltitudeReferenceSystem = AltitudeReferenceSystem.MSL_ORTHOMETRIC,
    val googleNavigationEnabled: Boolean = false,
    val googleDisclosureAccepted: Boolean = false,
    @Transient val customTileKeyOrUrl: String = ""
)

class SettingsRepository(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val VEHICLE_TYPE = stringPreferencesKey("vehicle_type")
        val RECORDING_CONFIG = stringPreferencesKey("recording_config")
        val POWER_PROFILE = stringPreferencesKey("power_profile")
        val UNIT_SYSTEM = stringPreferencesKey("unit_system")
        val DEFAULT_COCKPIT_MODE = stringPreferencesKey("default_cockpit_mode")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val IMMERSIVE_MODE = booleanPreferencesKey("immersive_mode")
        val PREFER_3D_MAP = booleanPreferencesKey("prefer_3d_map")
        val AUTO_RIDE_DETECTION = booleanPreferencesKey("auto_ride_detection")
        val TELEMETRY_CARDS = stringSetPreferencesKey("telemetry_cards")
        val CALIBRATION_JSON = stringPreferencesKey("calibration_json")
        val ALTITUDE_REF_PREF = stringPreferencesKey("altitude_ref_pref")
        val GOOGLE_NAV_ENABLED = booleanPreferencesKey("google_nav_enabled")
        val GOOGLE_DISCLOSURE_ACCEPTED = booleanPreferencesKey("google_disclosure_accepted")
        val RECENT_SEARCHES_JSON = stringPreferencesKey("recent_searches_json")
        val CUSTOM_TILE_KEY_OR_URL = stringPreferencesKey("custom_tile_key_or_url")
    }

    val settings: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        val defaultSettings = UserSettings()
        val cards = prefs[Keys.TELEMETRY_CARDS]?.mapNotNull { name ->
            runCatching { TelemetryCardType.valueOf(name) }.getOrNull()
        }?.toSet() ?: defaultSettings.enabledTelemetryCards

        val calibration = prefs[Keys.CALIBRATION_JSON]?.let { raw ->
            runCatching { json.decodeFromString<MountingCalibration>(raw) }.getOrNull()
        } ?: defaultSettings.calibration

        val rawConfig = enumOrDefault(prefs[Keys.RECORDING_CONFIG], defaultSettings.recordingConfig)
        val effectiveConfig = if (calibration.mountType == MountType.POCKET && rawConfig == RecordingConfig.FIXED_MOUNT) {
            RecordingConfig.POCKET_BASIC
        } else {
            rawConfig
        }

        UserSettings(
            vehicleType = enumOrDefault(prefs[Keys.VEHICLE_TYPE], defaultSettings.vehicleType),
            recordingConfig = effectiveConfig,
            powerProfile = enumOrDefault(prefs[Keys.POWER_PROFILE], defaultSettings.powerProfile),
            unitSystem = enumOrDefault(prefs[Keys.UNIT_SYSTEM], defaultSettings.unitSystem),
            defaultCockpitMode = enumOrDefault(prefs[Keys.DEFAULT_COCKPIT_MODE], defaultSettings.defaultCockpitMode),
            keepScreenOn = prefs[Keys.KEEP_SCREEN_ON] ?: defaultSettings.keepScreenOn,
            immersiveMode = prefs[Keys.IMMERSIVE_MODE] ?: defaultSettings.immersiveMode,
            prefer3dMap = prefs[Keys.PREFER_3D_MAP] ?: defaultSettings.prefer3dMap,
            autoRideDetection = prefs[Keys.AUTO_RIDE_DETECTION] ?: defaultSettings.autoRideDetection,
            enabledTelemetryCards = cards,
            calibration = calibration,
            preferredAltitudeReference = enumOrDefault(prefs[Keys.ALTITUDE_REF_PREF], defaultSettings.preferredAltitudeReference),
            googleNavigationEnabled = prefs[Keys.GOOGLE_NAV_ENABLED] ?: defaultSettings.googleNavigationEnabled,
            googleDisclosureAccepted = prefs[Keys.GOOGLE_DISCLOSURE_ACCEPTED] ?: defaultSettings.googleDisclosureAccepted,
            customTileKeyOrUrl = prefs[Keys.CUSTOM_TILE_KEY_OR_URL] ?: ""
        )
    }

    suspend fun setVehicleType(type: VehicleType) {
        context.dataStore.edit { it[Keys.VEHICLE_TYPE] = type.name }
    }

    suspend fun setRecordingConfig(config: RecordingConfig) {
        context.dataStore.edit { it[Keys.RECORDING_CONFIG] = config.name }
    }

    suspend fun setPowerProfile(profile: PowerProfile) {
        context.dataStore.edit { it[Keys.POWER_PROFILE] = profile.name }
    }

    suspend fun setUnitSystem(unit: UnitSystem) {
        context.dataStore.edit { it[Keys.UNIT_SYSTEM] = unit.name }
    }

    suspend fun setDefaultCockpitMode(mode: CockpitMode) {
        context.dataStore.edit { it[Keys.DEFAULT_COCKPIT_MODE] = mode.name }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        context.dataStore.edit { it[Keys.KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setImmersiveMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.IMMERSIVE_MODE] = enabled }
    }

    suspend fun setPrefer3dMap(enabled: Boolean) {
        context.dataStore.edit { it[Keys.PREFER_3D_MAP] = enabled }
    }

    suspend fun setAutoRideDetection(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_RIDE_DETECTION] = enabled }
    }

    suspend fun setEnabledTelemetryCards(cards: Set<TelemetryCardType>) {
        context.dataStore.edit { it[Keys.TELEMETRY_CARDS] = cards.map { c -> c.name }.toSet() }
    }

    suspend fun saveCalibration(calibration: MountingCalibration) {
        context.dataStore.edit {
            it[Keys.CALIBRATION_JSON] = json.encodeToString(calibration)
            it[Keys.VEHICLE_TYPE] = calibration.vehicleType.name
            if (calibration.mountType == MountType.POCKET) {
                if (it[Keys.RECORDING_CONFIG] == null || it[Keys.RECORDING_CONFIG] == RecordingConfig.FIXED_MOUNT.name) {
                    it[Keys.RECORDING_CONFIG] = RecordingConfig.POCKET_BASIC.name
                }
            } else {
                it[Keys.RECORDING_CONFIG] = RecordingConfig.FIXED_MOUNT.name
            }
        }
    }

    suspend fun setPreferredAltitudeReference(ref: AltitudeReferenceSystem) {
        context.dataStore.edit { it[Keys.ALTITUDE_REF_PREF] = ref.name }
    }

    suspend fun setGoogleNavigationEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.GOOGLE_NAV_ENABLED] = enabled }
    }

    suspend fun setGoogleDisclosureAccepted(accepted: Boolean) {
        context.dataStore.edit { it[Keys.GOOGLE_DISCLOSURE_ACCEPTED] = accepted }
    }

    val recentSearches: Flow<List<PlaceSuggestion>> = context.dataStore.data.map { prefs ->
        val raw = prefs[Keys.RECENT_SEARCHES_JSON] ?: return@map emptyList()
        runCatching { json.decodeFromString<List<PlaceSuggestion>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun addRecentSearch(place: PlaceSuggestion) {
        context.dataStore.edit { prefs ->
            val cur = prefs[Keys.RECENT_SEARCHES_JSON]?.let { raw ->
                runCatching { json.decodeFromString<List<PlaceSuggestion>>(raw) }.getOrDefault(emptyList())
            } ?: emptyList()
            val updated = (listOf(place) + cur.filterNot {
                it.placeId == place.placeId || (it.primaryText.equals(place.primaryText, ignoreCase = true) &&
                    it.lat == place.lat && it.lon == place.lon)
            }).take(12)
            prefs[Keys.RECENT_SEARCHES_JSON] = json.encodeToString(updated)
        }
    }

    suspend fun removeRecentSearch(placeId: String) {
        context.dataStore.edit { prefs ->
            val cur = prefs[Keys.RECENT_SEARCHES_JSON]?.let { raw ->
                runCatching { json.decodeFromString<List<PlaceSuggestion>>(raw) }.getOrDefault(emptyList())
            } ?: emptyList()
            prefs[Keys.RECENT_SEARCHES_JSON] = json.encodeToString(cur.filterNot { it.placeId == placeId })
        }
    }

    suspend fun clearSearchHistory() {
        context.dataStore.edit { it.remove(Keys.RECENT_SEARCHES_JSON) }
    }

    suspend fun setCustomTileKeyOrUrl(value: String) {
        context.dataStore.edit { it[Keys.CUSTOM_TILE_KEY_OR_URL] = value.trim() }
    }

    internal suspend fun restoreBackupSettings(settings: UserSettings) {
        context.dataStore.edit {
            it[Keys.VEHICLE_TYPE] = settings.vehicleType.name
            it[Keys.RECORDING_CONFIG] = settings.recordingConfig.name
            it[Keys.POWER_PROFILE] = settings.powerProfile.name
            it[Keys.UNIT_SYSTEM] = settings.unitSystem.name
            it[Keys.DEFAULT_COCKPIT_MODE] = settings.defaultCockpitMode.name
            it[Keys.KEEP_SCREEN_ON] = settings.keepScreenOn
            it[Keys.IMMERSIVE_MODE] = settings.immersiveMode
            it[Keys.PREFER_3D_MAP] = settings.prefer3dMap
            it[Keys.AUTO_RIDE_DETECTION] = settings.autoRideDetection
            it[Keys.TELEMETRY_CARDS] = settings.enabledTelemetryCards.map { card -> card.name }.toSet()
            it[Keys.CALIBRATION_JSON] = json.encodeToString(settings.calibration)
            it[Keys.ALTITUDE_REF_PREF] = settings.preferredAltitudeReference.name
        }
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(raw: String?, fallback: T): T {
        if (raw == null) return fallback
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }
}
