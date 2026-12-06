package com.roadsense.app

import android.app.Application
import androidx.room.Room
import com.roadsense.app.core.altitude.AltitudeEstimator
import com.roadsense.app.core.diagnostics.DiagnosticRecorder
import com.roadsense.app.core.fusion.SensorFusionEngine
import com.roadsense.app.core.navigation.FreeOsmRoutingClient
import com.roadsense.app.core.navigation.GoogleRoutesAndPlacesClient
import com.roadsense.app.core.navigation.NavigationEngine
import com.roadsense.app.core.perf.PerformanceLabEngine
import com.roadsense.app.core.road.RoadIntelligenceEngine
import com.roadsense.app.data.backup.RoadSenseBackup
import com.roadsense.app.data.db.RoadSenseDatabase
import com.roadsense.app.data.prefs.SettingsRepository
import com.roadsense.app.data.security.ApiKeyVault
import com.roadsense.app.data.security.ApiUsageTracker
import com.roadsense.app.hardware.inspector.HardwareInspector
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.power.PowerProfileManager
import com.roadsense.app.hardware.sensor.CentralizedSensorManager
import com.roadsense.app.map.OfflineRegionManager
import com.roadsense.app.map.OpenFreeMapConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil

class RoadSenseContainer(application: Application) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsRepository = SettingsRepository(application)
    val apiKeyVault = ApiKeyVault(application)
    val apiUsageTracker = ApiUsageTracker(application)
    val freeOsmClient by lazy { FreeOsmRoutingClient(application) }
    val googleMapAvailable by lazy {
        BuildConfig.GOOGLE_MAP_CONFIGURED &&
            com.google.android.gms.common.GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(application) == com.google.android.gms.common.ConnectionResult.SUCCESS
    }
    val googleRoutesClient by lazy { GoogleRoutesAndPlacesClient(application, apiKeyVault, apiUsageTracker) }
    val navigationEngine by lazy { NavigationEngine(googleRoutesClient, gnssEngine, appScope, freeOsmClient) }
    val powerProfileManager = PowerProfileManager(application).apply { startMonitoring() }
    val sensorManager = CentralizedSensorManager(application, powerProfileManager)
    val altitudeEstimator = AltitudeEstimator(application)
    val diagnosticRecorder = DiagnosticRecorder(application.cacheDir)
    val gnssEngine = GnssLocationEngine(application, powerProfileManager, appScope, altitudeEstimator)
    val hardwareInspector = HardwareInspector(sensorManager)

    val database: RoadSenseDatabase = Room.databaseBuilder(
        application,
        RoadSenseDatabase::class.java,
        "roadsense.db"
    )
        .addMigrations(RoadSenseDatabase.MIGRATION_1_2, RoadSenseDatabase.MIGRATION_2_3, RoadSenseDatabase.MIGRATION_3_4)
        .build()

    val backup = RoadSenseBackup(application.contentResolver, database, settingsRepository)

    val sensorFusionEngine = SensorFusionEngine(sensorManager, gnssEngine, appScope, diagnosticRecorder)
    val roadIntelligenceEngine = RoadIntelligenceEngine(sensorManager, gnssEngine, appScope)
    val performanceLabEngine = PerformanceLabEngine(gnssEngine, appScope)
    val offlineRegionManager by lazy { OfflineRegionManager(application) }

    init {
        appScope.launch {
            settingsRepository.settings
                .map { it.powerProfile }
                .distinctUntilChanged()
                .collect { profile ->
                    powerProfileManager.setPowerProfile(profile)
                }
        }
        // Reconcile active hardware subscriptions immediately whenever profile, thermal status, or system saver changes
        appScope.launch {
            powerProfileManager.state
                .map { Triple(it.powerProfile, it.thermalLevel, it.systemBatterySaver) }
                .distinctUntilChanged()
                .collect {
                    sensorManager.refreshPowerCaps()
                    gnssEngine.refreshProfile()
                }
        }
        appScope.launch {
            settingsRepository.settings
                .map { it.calibration }
                .distinctUntilChanged()
                .collect { cal ->
                    sensorFusionEngine.updateCalibration(cal)
                    roadIntelligenceEngine.updateCalibration(cal)
                }
        }
    }
}

class RoadSenseApp : Application() {
    lateinit var container: RoadSenseContainer
        private set

    override fun onCreate() {
        super.onCreate()
        MapLibre.getInstance(this)
        // Enforce OpenFreeMap custom User-Agent requirement
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", OpenFreeMapConfig.USER_AGENT)
                    .build()
                chain.proceed(req)
            }
            .build()
        HttpRequestUtil.setOkHttpClient(client)
        container = RoadSenseContainer(this)
    }
}
