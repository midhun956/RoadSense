package com.roadsense.app

import android.view.Surface
import com.roadsense.app.core.navigation.*
import com.roadsense.app.ui.components.screenHeading
import com.roadsense.app.ui.components.smoothCameraBearing
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CompassAndCategoryTest {
    @Test fun compassRespondsToOrientationWithoutAnyGpsMotion() {
        val flatNorth = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val flatEast = floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f)
        val uprightNorth = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        assertEquals(0f, screenHeading(flatNorth, Surface.ROTATION_0), 0.01f)
        assertEquals(90f, screenHeading(flatEast, Surface.ROTATION_0), 0.01f)
        assertEquals(90f, screenHeading(flatNorth, Surface.ROTATION_90), 0.01f)
        assertEquals(270f, screenHeading(flatNorth, Surface.ROTATION_270), 0.01f)
        assertEquals(0f, screenHeading(uprightNorth, Surface.ROTATION_0), 0.01f)
        assertTrue(smoothCameraBearing(359f, 1f, 0.02) > 359f)
    }

    @Test fun categorySearchReadsPointCoordinatesAndUsesPreciseAmenityTypes() = runBlocking {
        // A z14 tile with a cafe and a nursing home classified under the broad hospital class.
        val tile = Base64.getDecoder().decode("GpEBCgNwb2kSEwgBEgYAAAEBAgIYASIFCYAggCASEwgCEgYAAwEEAgUYASIFCYQghCAaBWNsYXNzGghzdWJjbGFzcxoEbmFtZSIGCgRjYWZlIgYKBGNhZmUiCwoJVGVzdCBDYWZlIgoKCGhvc3BpdGFsIg4KDG51cnNpbmdfaG9tZSILCglUZXN0IEhvbWUogCB4Ag==")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val body = when (path) {
                "/planet" -> """{"tiles":["https://example.org/{z}/{x}/{y}.pbf"]}""".encodeToByteArray()
                "/14/8192/8192.pbf" -> tile
                else -> byteArrayOf()
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (body.isEmpty()) 404 else 200).message("Fixture")
                .body(body.toResponseBody("application/octet-stream".toMediaType())).build()
        }.build()
        val search = NearbyCategorySearch(client)
        val location = NavLatLng(-0.01, 0.01)
        val cafe = (search.search(PlaceCategory.CAFE, location.lat, location.lon) as NavApiResult.Success).data.single()
        assertEquals("Test Cafe", cafe.primaryText)
        assertEquals(-0.010986, cafe.lat!!, 0.000001)
        assertEquals(0.010986, cafe.lon!!, 0.000001)
        assertTrue(cafe.distanceMeters in 150..160)
        val hospitals = search.search(PlaceCategory.HOSPITAL, location.lat, location.lon) as NavApiResult.Success
        assertTrue(hospitals.data.isEmpty())
        val landmark = search.searchNames("Test Hmoe", location.lat, location.lon, landmarks = true) as NavApiResult.Success
        assertEquals("Test Home", landmark.data.single().primaryText)
    }
}
