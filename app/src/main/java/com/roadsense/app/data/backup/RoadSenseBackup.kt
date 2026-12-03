package com.roadsense.app.data.backup

import android.content.ContentResolver
import android.net.Uri
import androidx.room.withTransaction
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.data.db.FuelLogEntity
import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.RoadEventEntity
import com.roadsense.app.data.db.RoadSenseDatabase
import com.roadsense.app.data.db.TrackPointEntity
import com.roadsense.app.data.prefs.SettingsRepository
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.service.RideRecordingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class RoadSenseBackup(
    private val resolver: ContentResolver,
    private val database: RoadSenseDatabase,
    private val settings: SettingsRepository
) {
    private val operations = Mutex()

    suspend fun save(uri: Uri): Unit = withContext(Dispatchers.IO) {
        operations.withLock {
            requireIdle()
            val preferences = settings.settings.first()
            val output = resolver.openOutputStream(uri, "wt") ?: error("Could not open backup destination.")
            BackupArchive.write(output, preferences) { write ->
                database.withTransaction {
                    requireIdle()
                    val dao = database.backupDao()
                    writePages(dao::rides, RideEntity::id) { write(BackupRecord.Rides(it)) }
                    writePages(dao::points, TrackPointEntity::id) { write(BackupRecord.Points(it)) }
                    writePages(dao::events, RoadEventEntity::id) { write(BackupRecord.Events(it)) }
                    writePages(dao::fuelLogs, FuelLogEntity::id) { write(BackupRecord.Fuel(it)) }
                }
            }
        }
    }

    suspend fun restore(uri: Uri): Unit = withContext(Dispatchers.IO) {
        operations.withLock {
            requireIdle()
            var settingsBeforeRestore: UserSettings? = null
            try {
                database.withTransaction {
                    requireIdle()
                    val dao = database.backupDao()
                    val input = resolver.openInputStream(uri) ?: error("Could not open backup file.")
                    val preferences = BackupArchive.read(input, onHeader = {
                        // Deleting rides also deletes their track points and road events.
                        dao.clearRides()
                        dao.clearFuelLogs()
                    }) { record ->
                        when (record) {
                            is BackupRecord.Header, BackupRecord.End -> error("Unexpected backup record.")
                            is BackupRecord.Rides -> dao.insertRides(record.rows.map { ride ->
                                if (ride.isActive) ride.copy(
                                    isActive = false,
                                    recoveryState = if (ride.recoveryState == "PAUSED") "PAUSED" else "INTERRUPTED"
                                ) else ride
                            })
                            is BackupRecord.Points -> dao.insertPoints(record.rows)
                            is BackupRecord.Events -> database.roadEventDao().insertEvents(record.rows)
                            is BackupRecord.Fuel -> dao.insertFuelLogs(record.rows)
                        }
                    }
                    requireIdle()
                    withContext(NonCancellable) {
                        val oldSettings = settings.settings.first()
                        settings.restoreBackupSettings(preferences)
                        settingsBeforeRestore = oldSettings
                    }
                }
            } catch (failure: Throwable) {
                settingsBeforeRestore?.let { oldSettings ->
                    withContext(NonCancellable) {
                        runCatching { settings.restoreBackupSettings(oldSettings) }
                            .onFailure(failure::addSuppressed)
                    }
                }
                throw failure
            }
        }
    }

    private fun requireIdle() {
        check(RideRecordingService.stats.value.state == RecordingState.IDLE) {
            "Finish the active ride before backing up or restoring."
        }
    }

    private suspend fun <T> writePages(
        fetch: suspend (Long, Int) -> List<T>,
        id: (T) -> Long,
        write: (List<T>) -> Unit
    ) {
        var afterId = 0L
        while (true) {
            val rows = fetch(afterId, BackupArchive.PAGE_SIZE)
            if (rows.isEmpty()) return
            write(rows)
            afterId = id(rows.last())
        }
    }
}

@Serializable
internal sealed interface BackupRecord {
    @Serializable
    @SerialName("header")
    data class Header(val version: Int, val settings: UserSettings) : BackupRecord

    @Serializable
    @SerialName("rides")
    data class Rides(val rows: List<RideEntity>) : BackupRecord

    @Serializable
    @SerialName("points")
    data class Points(val rows: List<TrackPointEntity>) : BackupRecord

    @Serializable
    @SerialName("events")
    data class Events(val rows: List<RoadEventEntity>) : BackupRecord

    @Serializable
    @SerialName("fuel")
    data class Fuel(val rows: List<FuelLogEntity>) : BackupRecord

    @Serializable
    @SerialName("end")
    data object End : BackupRecord
}

internal object BackupArchive {
    const val PAGE_SIZE = 256
    private const val VERSION = 1
    private const val ENTRY = "roadsense-backup.jsonl"
    private const val MAX_LINE_CHARS = 2 * 1024 * 1024
    private const val MAX_ARCHIVE_CHARS = 512L * 1024 * 1024
    private val json = Json { encodeDefaults = true }

    suspend fun write(
        output: OutputStream,
        settings: UserSettings,
        content: suspend ((BackupRecord) -> Unit) -> Unit
    ) {
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(ENTRY))
            val writer = BufferedWriter(zip.writer(Charsets.UTF_8))
            var charactersWritten = 0L
            fun writeRecord(record: BackupRecord) {
                val line = json.encodeToString<BackupRecord>(record)
                require(line.length <= MAX_LINE_CHARS) { "A backup record is too large." }
                charactersWritten += line.length + 1L
                require(charactersWritten <= MAX_ARCHIVE_CHARS) { "The backup exceeds the size limit." }
                writer.appendLine(line)
            }
            writeRecord(BackupRecord.Header(VERSION, settings))
            content(::writeRecord)
            writeRecord(BackupRecord.End)
            writer.flush()
            zip.closeEntry()
        }
    }

    suspend fun read(
        input: InputStream,
        onHeader: suspend () -> Unit,
        consume: suspend (BackupRecord) -> Unit
    ): UserSettings {
        return ZipInputStream(input.buffered()).use { zip ->
            require(zip.nextEntry?.name == ENTRY) { "Choose a RoadSense backup ZIP." }
            val reader = zip.bufferedReader(Charsets.UTF_8)
            var charactersRead = 0L
            fun nextRecord(): BackupRecord {
                val line = readLine(reader)
                charactersRead += line.length + 1L
                require(charactersRead <= MAX_ARCHIVE_CHARS) { "The backup exceeds the size limit." }
                return json.decodeFromString<BackupRecord>(line)
            }
            val header = nextRecord() as? BackupRecord.Header ?: error("Backup header is missing.")
            require(header.version == VERSION) { "This backup version is not supported." }
            onHeader()
            while (true) {
                val record = nextRecord()
                if (record == BackupRecord.End) break
                require(record !is BackupRecord.Header) { "Unexpected backup header." }
                validateIds(record)
                consume(record)
            }
            // Reading through EOF checks the ZIP entry checksum before Room commits.
            require(reader.read() == -1 && zip.nextEntry == null) { "Unexpected data after backup." }
            header.settings
        }
    }

    private fun readLine(reader: BufferedReader): String {
        val line = StringBuilder()
        while (true) {
            val character = reader.read()
            check(character != -1) { "Backup is incomplete." }
            if (character == '\n'.code) break
            require(line.length < MAX_LINE_CHARS) { "A backup record is too large." }
            line.append(character.toChar())
        }
        return line.toString()
    }

    private fun validateIds(record: BackupRecord) {
        val ids = when (record) {
            is BackupRecord.Rides -> record.rows.map(RideEntity::id)
            is BackupRecord.Points -> record.rows.map(TrackPointEntity::id)
            is BackupRecord.Events -> record.rows.map(RoadEventEntity::id)
            is BackupRecord.Fuel -> record.rows.map(FuelLogEntity::id)
            is BackupRecord.Header, BackupRecord.End -> error("Unexpected backup record.")
        }
        require(ids.size in 1..PAGE_SIZE && ids.all { it > 0L }) { "Invalid backup record IDs." }
    }
}
