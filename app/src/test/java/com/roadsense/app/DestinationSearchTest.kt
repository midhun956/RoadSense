package com.roadsense.app

import com.roadsense.app.core.navigation.*
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class DestinationSearchTest {
    @Test fun misspellingsAccentsAndTranspositionsMatchWithoutMatchingUnrelatedShortNames() {
        for (query in listOf("alappuza", "alapuza", "alappuzah", "xlappuzha")) {
            assertTrue(query, PlaceNames.nameScore(query, "Alappuzha") in 1..2)
        }
        assertEquals(0, PlaceNames.nameScore("saopaulo", "São Paulo"))
        assertEquals(Int.MAX_VALUE, PlaceNames.nameScore("pala", "Pune"))
        assertEquals(0, PlaceNames.nameScore("edappady", "Idappadi (Edappady)"))
    }

    @Test fun localTownBeatsAnAreaCenterAndDistinctSameNamedTownsRemainSelectable() {
        val town = PlaceSuggestion("town_1", "Alappuzha", "Locality · Kerala", 9.49, 76.3264, 60_000)
        val area = PlaceSuggestion("device_1", "Alappuzha", "District, Kerala", 9.4, 76.4, 55_000, isAdministrativeArea = true)
        val duplicate = town.copy(placeId = "device_2", lat = 9.4901)
        val otherTown = town.copy(placeId = "town_2", lat = 11.0, distanceMeters = 190_000)
        assertEquals(listOf(town, otherTown, area), PlaceNames.merge("alappuza", listOf(area, duplicate, otherTown, town)))
    }

    @Test fun nearbyMatchingBranchesLeadEvenWhenADistantNameIsAnExactMatch() {
        val near = PlaceSuggestion("shop1", "Centreal Bazaar Pala", "", distanceMeters = 1300)
        val far = PlaceSuggestion("shop2", "Centreal Bazaar", "", distanceMeters = 32_000)
        val unknown = far.copy(placeId = "shop3", distanceMeters = null)
        val unrelated = far.copy(placeId = "shop4", primaryText = "Cafe", distanceMeters = 10)
        assertEquals(listOf(near, far, unknown, unrelated),
            PlaceNames.merge("central bazaar", listOf(unknown, unrelated, far, near)))
        assertEquals(listOf(near, far), PlaceNames.merge("centreal", listOf(far, near)))
    }

    @Test fun typedAndSubmittedBusinessSearchFindThePalaShopInItsRealTile() = runBlocking {
        // Centreal Bazaar from OpenFreeMap z14/11682/7747, © OpenStreetMap contributors.
        val tile = Base64.getDecoder().decode("GmgKA3BvaRIYCIWq55mdAxIGAAABAQICGAEiBQmqHqQ4GgRuYW1lGghzdWJjbGFzcxoFY2xhc3MiEQoPQ2VudHJlYWwgQmF6YWFyIg0KC3N1cGVybWFya2V0IgkKB2dyb2NlcnkogCB4Ag==")
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val body = when (path) {
                "/planet" -> """{"tiles":["https://example.org/{z}/{x}/{y}.pbf"]}""".encodeToByteArray()
                "/14/11682/7747.pbf" -> tile
                else -> byteArrayOf()
            }
            Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1)
                .message("Fixture").body(body.toResponseBody()).build()
        }.build()
        val map = NearbyCategorySearch(http)
        val typed = map.searchNames("centreal", 9.71, 76.71, landmarks = true) as NavApiResult.Success
        assertEquals("Centreal Bazaar", typed.data.single().primaryText)
        val submitted = map.searchNames("centreal bazaar", 9.71, 76.7355, landmarks = true, wider = true) as NavApiResult.Success
        val shop = submitted.data.single()
        assertTrue(shop.distanceMeters in 4300..4600)
        assertEquals(9.71167, shop.lat!!, 0.00001)
        assertEquals(76.69498, shop.lon!!, 0.00001)
    }

    @Test fun submittedSearchFindsTheRealEdappadyVillageByItsAlternateSpelling() = runBlocking {
        // The place feature from OpenFreeMap z12/2920/1936, © OpenStreetMap contributors.
        val tile = Base64.getDecoder().decode("GnQKBXBsYWNlEhcI2+3ssWwSBgAAAQECAhgBIgUJ9jP0PxoEbmFtZRoHbmFtZTplbhoFY2xhc3MiFQoTSWRhcHBhZGkgKGVkYXBwYWR5KSIVChNJZGFwcGFkaSAoRWRhcHBhZHkpIgkKB3ZpbGxhZ2UogCB4Ag==")
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (chain.request().url.encodedPath) {
                "/planet" -> """{"tiles":["https://example.org/{z}/{x}/{y}.pbf"]}""".encodeToByteArray()
                "/12/2920/1936.pbf" -> tile
                else -> byteArrayOf()
            }
            Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1)
                .message("Fixture").body(body.toResponseBody()).build()
        }.build()
        val result = NearbyCategorySearch(http).searchNames("Edapady", 9.71, 76.69)
        val place = (result as NavApiResult.Success).data.single()
        assertEquals("Idappadi (Edappady)", place.primaryText)
        assertEquals(9.70917, place.lat!!, 0.00004)
        assertEquals(76.71194, place.lon!!, 0.00004)
    }

    @Test fun routingKeepsTheRequestedPinAndUsesTheLastDrivablePointForArrival() {
        val pin = NavLatLng(9.700, 76.710)
        val lastRoadPoint = NavLatLng(9.702, 76.710)
        val route = NavRoute("OSM_DRIVE", 1000, 120, 120, listOf(NavLatLng(9.71, 76.71), lastRoadPoint),
            emptyList(), emptyList(), "Edappady", pin)
        assertEquals(lastRoadPoint, route.roadEndpoint)
        assertEquals(pin, route.destination)
        assertTrue(route.accessDistanceMeters in 221..223)
    }
}
