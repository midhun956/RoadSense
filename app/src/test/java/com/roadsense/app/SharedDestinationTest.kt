package com.roadsense.app

import com.roadsense.app.core.navigation.DestinationInput
import com.roadsense.app.core.navigation.NavLatLng
import com.roadsense.app.core.navigation.SharedDestination
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import com.roadsense.app.core.navigation.MapsPlaceRecord
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SharedDestinationTest {
    private fun pin(text: String) = SharedDestination.parse(text) as DestinationInput.Pin
    private val publicPin = "https://www.google.com/maps/place/Bistro+Cameo/@12.9745625,77.5920489,1046m/data=!3m1!1e3!4m7!3m6!1s0x3bae179474f069af:0x40a1e46f23e76579!8m2!3d12.9744003!4d77.596875!16s%2Fg%2F11m_4gmk9c"

    @Test fun pinWinsOverCameraCenterAndKeepsPlaceName() {
        val resolved = pin(publicPin)
        assertEquals("Bistro Cameo", resolved.name)
        assertEquals(NavLatLng(12.9744003, 77.596875), resolved.point)
        assertTrue(SharedDestination.parse("https://www.google.com/maps/place/Museum/@10,20,17z") is DestinationInput.Invalid)
    }

    @Test fun coordinateFormatsAndGeoUrisRetainSignsAndPrecision() {
        assertEquals(NavLatLng(-12.975, 77.5), pin("−12.975, 77.5").point)
        assertEquals(NavLatLng(-12.975, 77.5), pin("12°58′30″S 77°30′0″E").point)
        val geo = pin("geo:0,0?q=-12.975%2C77.5(Museum)")
        assertEquals("Museum", geo.name)
        assertEquals(NavLatLng(-12.975, 77.5), geo.point)
        assertEquals(NavLatLng(0.0, 0.0), pin("geo:0,0").point)
        assertTrue(SharedDestination.parse("geo:0,0?q=Museum") is DestinationInput.Invalid)
        assertTrue(SharedDestination.parse("91, -181") is DestinationInput.Invalid)
        assertFalse(SharedDestination.looksLikeLocation("Cafe Coffee Day"))
    }

    @Test fun directionsUseDestinationAndNeverSubstituteAnOrigin() {
        val expected = NavLatLng(3.0, 4.0)
        assertEquals(expected, pin("https://www.google.co.in/maps/dir/?api=1&origin=1,2&destination=3%2C4").point)
        assertEquals(expected, pin("https://www.google.com/maps/dir/1,2/3,4/@9,10,12z").point)
        assertTrue(SharedDestination.parse("https://www.google.com/maps/dir/1,2/Museum/@9,10,12z") is DestinationInput.Invalid)
        assertEquals(expected, pin("https://maps.google.com/?q=3,4").point)
    }

    @Test fun shareTextAndShortLinksResolveWithoutCallingPlaceSearch() = runBlocking {
        val short = "https://maps.app.goo.gl/HfbVxdZaXHoGjQuq8"
        var requests = 0
        assertEquals(pin(publicPin), SharedDestination.resolve("Bistro Cameo\n$short") {
            requests++
            assertEquals(short, it.toString())
            publicPin.toHttpUrl()
        })
        assertEquals(1, requests)
        assertTrue(SharedDestination.looksLikeLocation("Meeting point\n12, 77"))
        assertEquals(NavLatLng(12.0, 77.0), pin("12, 77\n$short").point)
    }

    @Test fun unsupportedHostsRedirectLoopsAndOfflineLinksHaveEditableErrors() = runBlocking {
        val short = "https://maps.app.goo.gl/test"
        assertTrue(SharedDestination.resolve(short) { it } is DestinationInput.Invalid)
        assertTrue(SharedDestination.resolve(short) { throw IOException() } is DestinationInput.Invalid)
        var requests = 0
        assertTrue(SharedDestination.resolve(short) {
            requests++
            "https://elsewhere.example/maps?q=1,2".toHttpUrl()
        } is DestinationInput.Invalid)
        assertEquals(1, requests)
        assertTrue(SharedDestination.resolve("https://maps.app.goo.gl.elsewhere.example/test") {
            error("Unrelated host must never be contacted")
        } is DestinationInput.Invalid)
    }

    @Test fun identifierOnlySharesResolveTheShopPinAndRequireAMatchingRecord() = runBlocking {
        val id = "0x3b07cd96b9ffc45b:0xd26c7fdc8810cc92"
        val longUrl = "https://www.google.com/maps/place/Centreal+Bazaar+Pala/data=!4m2!3m1!1s$id!18m1!1e1?entry=gps"
        val page = """<link href="/maps/preview/place?q=Centreal+Bazaar&amp;pb=%211m15%211s$id%212sCentreal" as="fetch">
            <meta property="og:image" content="https://maps.google.com/maps/api/staticmap?center=10.97018245,76.1641825">"""
        var recordId = id
        var document = page
        val requests = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            assertEquals("www.google.com", url.host)
            requests += url.encodedPath
            val body = if (url.encodedPath == "/maps/preview/place") {
                assertTrue(url.queryParameter("pb")!!.contains(id))
                ")]}'\n[null,null,null,null,null,null,[null,null,null,null,null,null,null,null,null,[null,null,9.7117048,76.6950393],\"$recordId\",\"Centreal Bazaar Pala\"]]"
            } else document
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(body.toResponseBody()).build()
        }.build()
        val result = SharedDestination.resolve("https://maps.app.goo.gl/iiqnPtD8dy7xBzbm6",
            lookup = { MapsPlaceRecord.lookup(http, it) }, expand = { longUrl.toHttpUrl() })
        assertEquals(DestinationInput.Pin(NavLatLng(9.7117048, 76.6950393), "Centreal Bazaar Pala"), result)
        assertEquals(2, requests.size)
        val link = SharedDestination.parse(longUrl) as DestinationInput.PlaceLink
        recordId = "0x1:0x2"
        assertNull(MapsPlaceRecord.lookup(http, link))
        document = page.replace("/maps/preview/place?", "https://unrelated.example/maps/preview/place?")
        val count = requests.size
        assertNull(MapsPlaceRecord.lookup(http, link))
        assertEquals(count + 1, requests.size)
    }

    @Test fun localPlusCodesStayInTheRoadSearchField() {
        assertFalse(SharedDestination.looksLikeLocation("PM6W+M2 Pala, Kerala"))
    }
}
