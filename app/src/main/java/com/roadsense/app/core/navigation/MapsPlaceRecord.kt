package com.roadsense.app.core.navigation

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** A Maps place share sometimes contains only a feature ID. Its page references the selected place record. */
internal object MapsPlaceRecord {
    private val previewHref = Regex("""<link\b[^>]*?\bhref\s*=\s*["'](/maps/preview/place\?[^"'<>]+)["']""", RegexOption.IGNORE_CASE)
    private const val MAX_BYTES = 1024L * 1024

    suspend fun lookup(client: OkHttpClient, place: DestinationInput.PlaceLink): DestinationInput.Pin? =
        withContext(Dispatchers.IO) {
            val page = read(client, place.url) ?: return@withContext null
            val preview = previewHref.findAll(page).mapNotNull { match ->
                place.url.resolve(match.groupValues[1].replace("&amp;", "&"))
            }.firstOrNull {
                it.isHttps && it.host == "www.google.com" && it.encodedPath == "/maps/preview/place" &&
                    it.queryParameter("pb")?.contains("!1s${place.featureId}!", ignoreCase = true) == true
            } ?: return@withContext null
            ensureActive()
            val body = read(client, preview) ?: return@withContext null
            val root = try {
                Json.parseToJsonElement(body.trimStart().removePrefix(")]}'").trimStart()) as? JsonArray
            } catch (_: SerializationException) {
                null
            }
            // The place record holds [location, feature ID, display name] at fields 9–11.
            val record = root?.getOrNull(6) as? JsonArray ?: return@withContext null
            val id = (record.getOrNull(10) as? JsonPrimitive)?.contentOrNull
            if (!place.featureId.equals(id, ignoreCase = true)) return@withContext null
            val location = record.getOrNull(9) as? JsonArray ?: return@withContext null
            val lat = (location.getOrNull(2) as? JsonPrimitive)?.doubleOrNull ?: return@withContext null
            val lon = (location.getOrNull(3) as? JsonPrimitive)?.doubleOrNull ?: return@withContext null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@withContext null
            val name = (record.getOrNull(11) as? JsonPrimitive)?.contentOrNull.orEmpty()
            DestinationInput.Pin(NavLatLng(lat, lon), name.ifBlank { place.label }.take(160).ifBlank { "Shared location" })
        }

    private fun read(client: OkHttpClient, url: HttpUrl): String? {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.code == 429 || response.code >= 500) throw IOException("Maps temporarily unavailable")
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            val source = body.source()
            if (body.contentLength() > MAX_BYTES || source.request(MAX_BYTES + 1)) return null
            return source.readUtf8()
        }
    }
}
