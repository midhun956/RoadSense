package com.roadsense.app.core.navigation

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

internal object PlaceNames {
    fun key(name: String): String = Normalizer.normalize(name.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .filter { it.isLetterOrDigit() }

    // Short queries have too little information for a useful spelling correction.
    fun score(query: String, name: String): Int {
        if (query == name) return 0
        if (query.length < 3 || query.length > 80) return Int.MAX_VALUE
        val limit = when (query.length) {
            in 3..4 -> 0
            in 5..6 -> 1
            else -> 2
        }
        val completion = if (name.startsWith(query) && name.length - query.length <= 4) 3 else Int.MAX_VALUE
        if (abs(name.length - query.length) > limit || limit == 0) return completion
        var previous = IntArray(name.length + 1) { it }
        var older = IntArray(previous.size)
        var row = IntArray(previous.size)
        for (i in 1..query.length) {
            row[0] = i
            var best = i
            for (j in 1..name.length) {
                val substitution = if (query[i - 1] == name[j - 1]) 0 else 1
                row[j] = minOf(row[j - 1] + 1, previous[j] + 1, previous[j - 1] + substitution)
                if (i > 1 && j > 1 && query[i - 1] == name[j - 2] && query[i - 2] == name[j - 1])
                    row[j] = minOf(row[j], older[j - 2] + 1)
                best = minOf(best, row[j])
            }
            if (best > limit) return completion
            val spare = older
            older = previous
            previous = row
            row = spare
        }
        return previous.last().takeIf { it <= limit } ?: completion
    }

    private val wordBoundary = Regex("""[^\p{L}\p{M}\p{N}]+""")

    fun nameScore(queryKey: String, label: String): Int {
        if (queryKey.isEmpty()) return Int.MAX_VALUE
        val whole = score(queryKey, key(label))
        if (whole == 0 || queryKey.length < 3) return whole
        // Match consecutive words so “Centreal” also finds “Centreal Bazaar Pala”.
        val words = label.split(wordBoundary).filter { it.isNotEmpty() }.map(::key)
        var best = whole
        for (start in words.indices) {
            val phrase = StringBuilder()
            for (end in start until words.size) {
                phrase.append(words[end])
                if (phrase.length > queryKey.length + 4) break
                best = minOf(best, score(queryKey, phrase.toString()))
                if (best == 0) return best
            }
        }
        return best
    }

    fun merge(query: String, candidates: List<PlaceSuggestion>): List<PlaceSuggestion> {
        val wanted = key(query.substringBefore(','))
        val sorted = candidates.distinctBy { it.placeId }.map { it to nameScore(wanted, it.primaryText) }.sortedWith(
            compareBy<Pair<PlaceSuggestion, Int>> { it.second == Int.MAX_VALUE }
                .thenBy { it.first.isAdministrativeArea }
                .thenBy { it.first.distanceMeters ?: Int.MAX_VALUE }
                .thenBy { it.second }
                .thenBy { if (it.first.placeId.startsWith("town_") || it.first.placeId.startsWith("osm_place_")) 0 else 1 }
        )
        val results = mutableListOf<PlaceSuggestion>()
        for ((place) in sorted) {
            val duplicate = results.any { found ->
                key(found.primaryText) == key(place.primaryText) && found.lat != null && found.lon != null &&
                    place.lat != null && place.lon != null &&
                    RouteGeometry.haversineMeters(found.lat, found.lon, place.lat, place.lon) < 250
            }
            if (!duplicate) results.add(place)
            if (results.size == 12) break
        }
        return results
    }
}

internal class TownSearch(private val context: Context) {
    // An interrupted extraction leaves only the temporary file. The next open retries it.
    private val db by lazy {
        val file = File(context.noBackupFilesDir, "towns-v1.db")
        if (!file.exists()) {
            val tmp = File.createTempFile("towns", ".tmp", context.noBackupFilesDir)
            try {
                // Android's asset merger expands the .gz source and packages it under its .db name.
                context.assets.open("towns-v1.db").use { asset ->
                    tmp.outputStream().use { asset.copyTo(it) }
                }
                if (!tmp.renameTo(file) && !file.exists()) throw java.io.IOException("Cannot install town index")
            } finally {
                tmp.delete()
            }
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    }

    fun search(text: String, lat: Double?, lon: Double?): List<PlaceSuggestion> {
        val query = PlaceNames.key(text.substringBefore(','))
        if (query.length !in 3..80) return emptyList()
        val qualifiers = text.split(',').drop(1).map { PlaceNames.key(it) }.filter { it.isNotEmpty() }
        val matches = mutableListOf<Triple<Int, Long, PlaceSuggestion>>()
        // Both ends are indexed so a typo in the first two letters can still match the town.
        val sql = """SELECT s.key,t.id,t.name,t.region,t.country,t.lat,t.lon,t.population
            FROM spelling s JOIN town t ON t.id=s.town_id
            WHERE (substr(s.key,1,2)=? OR substr(s.key,-2)=?)
            AND length(s.key) BETWEEN CAST(? AS INTEGER) AND CAST(? AS INTEGER)"""
        db.rawQuery(sql, arrayOf(query.take(2), query.takeLast(2), (query.length - 2).toString(), (query.length + 4).toString())).use { rows ->
            while (rows.moveToNext()) {
                val score = PlaceNames.score(query, rows.getString(0))
                if (score == Int.MAX_VALUE) continue
                val country = rows.getString(4)
                val region = listOf(rows.getString(3), Locale.forLanguageTag("und-$country").displayCountry)
                    .filter { it.isNotBlank() }.joinToString(", ")
                if (qualifiers.any { it !in PlaceNames.key(region) && it != country.lowercase(Locale.ROOT) }) continue
                val y = rows.getDouble(5)
                val x = rows.getDouble(6)
                val distance = if (lat != null && lon != null) RouteGeometry.haversineMeters(lat, lon, y, x).toInt() else null
                val item = PlaceSuggestion("town_${rows.getLong(1)}", rows.getString(2), "Locality · $region", y, x, distance)
                matches.add(Triple(score, rows.getLong(7), item))
            }
        }
        return matches.sortedWith(compareBy<Triple<Int, Long, PlaceSuggestion>> { it.third.distanceMeters ?: Int.MAX_VALUE }
            .thenBy { it.first }.thenByDescending { it.second })
            .distinctBy { it.third.placeId }.take(8).map { it.third }
    }
}
