package com.roadsense.app

import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.data.backup.BackupArchive
import com.roadsense.app.data.backup.BackupRecord
import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.TrackPointEntity
import com.roadsense.app.data.prefs.UserSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class RoadSenseBackupTest {
    @Test
    fun zipPreservesIdsAndProvenanceAndOmitsMapOverride() = runBlocking {
        val records = listOf(
            BackupRecord.Rides(listOf(RideEntity(id = 17, name = "Hill ride", vehicleType = "TWO_WHEELER", startTimeMs = 10))),
            BackupRecord.Points(listOf(TrackPointEntity(
                id = 41, rideId = 17, segmentIndex = 2, timestampMs = 11, lat = 0.0, lon = 0.0,
                altitudeM = -12.0, altitudeReferenceSystem = "MSL_ORTHOMETRIC",
                speedMs = 0f, speedMeasured = false, bearingDeg = 0f, accuracyM = 5f
            )))
        )
        val original = UserSettings(unitSystem = UnitSystem.IMPERIAL, customTileKeyOrUrl = "private-map-key")
        val bytes = ByteArrayOutputStream().also { stream ->
            BackupArchive.write(stream, original) { write -> records.forEach(write) }
        }.toByteArray()
        val restored = mutableListOf<BackupRecord>()
        val settings = BackupArchive.read(bytes.inputStream(), {}, restored::add)
        assertEquals(records, restored)
        assertEquals(original.copy(customTileKeyOrUrl = ""), settings)
        ZipInputStream(bytes.inputStream()).use { zip ->
            assertEquals("roadsense-backup.jsonl", zip.nextEntry.name)
            assertFalse(zip.readBytes().decodeToString().contains("private-map-key"))
        }
    }

    @Test
    fun interruptedArchiveCannotBeAcceptedAsComplete() = runBlocking {
        val stream = ByteArrayOutputStream()
        val failure = runCatching {
            BackupArchive.write(stream, UserSettings()) { write ->
                write(BackupRecord.Rides(listOf(RideEntity(id = 1, name = "Ride", vehicleType = "TWO_WHEELER", startTimeMs = 10))))
                error("Simulate an interrupted write")
            }
        }
        assertTrue(failure.isFailure)
        assertTrue(runCatching { BackupArchive.read(stream.toByteArray().inputStream(), {}) {} }.isFailure)
    }
}
