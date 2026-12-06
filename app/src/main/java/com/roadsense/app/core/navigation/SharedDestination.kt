package com.roadsense.app.core.navigation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

internal sealed interface DestinationInput {
    data class Pin(val point: NavLatLng, val name: String = "Shared location") : DestinationInput
    data class ShortLink(val url: HttpUrl) : DestinationInput
    data class PlaceLink(val url: HttpUrl, val featureId: String, val label: String) : DestinationInput
    data class Invalid(val message: String) : DestinationInput
}

internal object SharedDestination {
    const val MAX_LENGTH = 16_384
    private const val number = """[+-]?(?:\d+(?:\.\d+)?|\.\d+)"""
    private val pair = Regex("""($number)(?:\s*,\s*|\s+)($number)(?:\s*\(([^()]*)\))?""")
    private val pinData = Regex("""!3d($number)!4d($number)(?=!|/|$)""")
    private val featureId = Regex("""!1s(0x[0-9a-f]{1,16}:0x[0-9a-f]{1,16})(?=!|/|$)""", RegexOption.IGNORE_CASE)
    private val link = Regex("""(?:https?://|(?:maps\.app\.goo\.gl|goo\.gl/maps)/)[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private const val dms = """(\d{1,3})°\s*(\d{1,2})['′]\s*(\d{1,2}(?:\.\d+)?)["″]\s*"""
    private val dmsPair = Regex("""$dms([NS])[,\s]+$dms([EW])""", RegexOption.IGNORE_CASE)
    private val missing = DestinationInput.Invalid("This link has no exact destination coordinates. Copy the pin’s latitude and longitude from Google Maps and paste them here.")
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).build()

    fun looksLikeLocation(text: String): Boolean {
        if (text.length > MAX_LENGTH) return false
        val s = text.trim().replace('−', '-')
        return s.startsWith("geo:", true) || link.containsMatchIn(s) ||
            s.lineSequence().map { it.trim() }.any { pair.matches(it) || dmsPair.matches(it) }
    }

    private fun point(lat: Double, lon: Double, label: String?): DestinationInput =
        if (lat in -90.0..90.0 && lon in -180.0..180.0)
            DestinationInput.Pin(NavLatLng(lat, lon), label?.trim()?.take(160)?.takeIf { it.isNotBlank() } ?: "Shared location")
        else DestinationInput.Invalid("Latitude must be between −90 and 90, and longitude between −180 and 180.")

    private fun coordinates(value: String?, label: String? = null): DestinationInput? {
        val s = value?.trim()?.replace('−', '-') ?: return null
        pair.matchEntire(s)?.groupValues?.let { return point(it[1].toDouble(), it[2].toDouble(), label ?: it[3]) }
        val parts = dmsPair.matchEntire(s)?.groupValues ?: return null
        fun degrees(i: Int): Double {
            val minutes = parts[i + 1].toDouble()
            val seconds = parts[i + 2].toDouble()
            if (minutes >= 60 || seconds >= 60) return Double.NaN
            val sign = if (parts[i + 3].uppercase() in listOf("S", "W")) -1 else 1
            return sign * (parts[i].toDouble() + minutes / 60 + seconds / 3600)
        }
        return point(degrees(1), degrees(5), label)
    }

    fun parse(text: String): DestinationInput {
        if (text.length > MAX_LENGTH) return DestinationInput.Invalid("Paste a single Maps link or coordinate pair.")
        val s = text.trim()
        coordinates(s)?.let { return it }
        if (s.startsWith("geo:", true)) {
            val q = s.substringAfter('?', "").split('&').firstOrNull { it.startsWith("q=") }
            if (q != null) return coordinates(runCatching { URLDecoder.decode(q.drop(2), "UTF-8") }.getOrNull()) ?: missing
            return coordinates(s.drop(4).substringBefore('?').substringBefore(';')) ?: missing
        }
        val separatePin = s.lineSequence().mapNotNull { coordinates(it) as? DestinationInput.Pin }.distinct().take(2).toList().singleOrNull()
        val match = link.find(s)
        if (match != null) {
            val raw = match.value.trimEnd('.', ';')
            val url = (if (raw.contains("://")) raw else "https://$raw").toHttpUrlOrNull()
                ?: return missing
            val result = fromUrl(url)
            return if (result is DestinationInput.Pin) result else separatePin ?: result
        }
        return separatePin ?: DestinationInput.Invalid("Paste a Google Maps link or coordinates such as 12.9716, 77.5946.")
    }

    private fun fromUrl(url: HttpUrl): DestinationInput {
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.port != HttpUrl.defaultPort(url.scheme)) return missing
        val path = url.pathSegments
        if (url.host == "maps.app.goo.gl" || (url.host == "goo.gl" && path.firstOrNull() == "maps") ||
            (url.host == "share.google" && path.firstOrNull() == "maps")) {
            return if (url.isHttps) DestinationInput.ShortLink(url) else missing
        }
        // Long links are decoded locally, including country-specific Google Maps domains.
        val domain = url.host.removePrefix("www.").removePrefix("maps.")
        if (!domain.matches(Regex("""google\.(?:com|cat|[a-z]{2}|(?:co|com)\.[a-z]{2})""")) ||
            (!url.host.startsWith("maps.") && path.firstOrNull() != "maps")) return missing

        val dir = path.indexOf("dir")
        val destination = url.queryParameter("destination") ?: url.queryParameter("daddr")
        if (destination != null) return coordinates(destination) ?: missing
        if (dir >= 0) {
            val stops = path.drop(dir + 1).takeWhile { !it.startsWith('@') && !it.startsWith("data=") }
            // The first path segment is the origin, even when it is empty.
            return coordinates(stops.drop(1).lastOrNull { it.isNotEmpty() }) ?: missing
        }
        for (key in listOf("query", "q")) coordinates(url.queryParameter(key))?.let { return it }
        val place = path.indexOf("place")
        val slug = if (place >= 0) path.getOrNull(place + 1)?.replace('+', ' ') else null
        val data = path.firstOrNull { it.startsWith("data=") } ?: url.queryParameter("data").orEmpty()
        val pin = pinData.findAll(data).toList().singleOrNull()
        if (pin != null) return point(pin.groupValues[1].toDouble(), pin.groupValues[2].toDouble(), slug)
        coordinates(slug)?.let { return it }
        if (place >= 0 && pinData.find(data) == null) {
            val id = featureId.findAll(data).map { it.groupValues[1] }.distinct().singleOrNull()
            if (id != null) {
                // Fetch place records only from the canonical Maps origin, including for regional links.
                val page = url.newBuilder().scheme("https").host("www.google.com").port(443)
                    .query(null).fragment(null).apply {
                        url.queryParameter("data")?.let { addQueryParameter("data", it) }
                    }.build()
                return DestinationInput.PlaceLink(page, id, slug.orEmpty().take(160))
            }
        }
        val search = path.indexOf("search")
        if (search >= 0) coordinates(path.getOrNull(search + 1))?.let { return it }
        // A place's @lat,lon is the camera position and can be far from its entrance.
        return missing
    }

    suspend fun resolve(
        text: String,
        lookup: suspend (DestinationInput.PlaceLink) -> DestinationInput.Pin? = { MapsPlaceRecord.lookup(client, it) },
        expand: suspend (HttpUrl) -> HttpUrl? = ::redirect
    ): DestinationInput {
        var result = parse(text)
        val visited = mutableSetOf<HttpUrl>()
        while (result is DestinationInput.ShortLink) {
            val url = result.url
            if (!visited.add(url) || visited.size > 4) return missing
            val next = try {
                expand(url)
            } catch (_: IOException) {
                return DestinationInput.Invalid("Couldn’t open the short link. Check your connection and retry, or paste the coordinates.")
            }
            result = next?.let(::fromUrl) ?: missing
        }
        if (result is DestinationInput.PlaceLink) {
            return try {
                lookup(result) ?: DestinationInput.Invalid("Google Maps shared a place, but its pin could not be verified. Try its Plus Code in Road search, or paste coordinates here.")
            } catch (_: IOException) {
                DestinationInput.Invalid("Couldn’t load the shared place. Check your connection and retry.")
            }
        }
        return result
    }

    private suspend fun redirect(url: HttpUrl): HttpUrl? = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            if (!response.isRedirect) null else response.header("Location")?.let(url::resolve)
        }
    }
}
