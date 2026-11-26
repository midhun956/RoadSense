package com.roadsense.app

import android.app.Application
import androidx.room.Room
import com.roadsense.app.core.fusion.SensorFusionEngine
import com.roadsense.app.core.perf.PerformanceLabEngine
import com.roadsense.app.core.road.RoadIntelligenceEngine
import com.roadsense.app.data.db.RoadSenseDatabase
import com.roadsense.app.data.prefs.SettingsRepository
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
    val powerProfileManager = PowerProfileManager(application).apply { startMonitoring() }
    val sensorManager = CentralizedSensorManager(application, powerProfileManager)
    val gnssEngine = GnssLocationEngine(application, powerProfileManager)
    val hardwareInspector = HardwareInspector(sensorManager)

    val database: RoadSenseDatabase = Room.databaseBuilder(
        application,
        RoadSenseDatabase::class.java,
        "roadsense.db"
    ).build()

    val sensorFusionEngine = SensorFusionEngine(sensorManager, gnssEngine, appScope)
    val roadIntelligenceEngine = RoadIntelligenceEngine(sensorManager, gnssEngine, appScope)
    val performanceLabEngine = PerformanceLabEngine()
    val offlineRegionManager by lazy { OfflineRegionManager(application) }

    init {
        appScope.launch {
            settingsRepository.settings
                .map { it.powerProfile }
                .distinctUntilChanged()
                .collect { profile ->
                    powerProfileManager.setPowerProfile(profile)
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
