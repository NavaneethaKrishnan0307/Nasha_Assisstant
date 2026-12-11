package com.lovebot.connect

import com.lovebot.connect.assistant.display.Esp32DisplayClient
import com.lovebot.connect.assistant.display.Esp32DisplayProtocol
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.model.BusCardItem
import com.lovebot.connect.assistant.model.PriceComparisonData
import com.lovebot.connect.assistant.model.PriceComparisonItem
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.model.TrainCardItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Esp32DisplayProtocolTest {

    private fun groceryPayload() = RichAssistantPayload(
        priceComparison = PriceComparisonData(
            domain = "quick_commerce",
            items = listOf(
                PriceComparisonItem(
                    platform = "Zepto",
                    productName = "Amul Taaza Toned Fresh Milk | Pouch",
                    quantity = "500 ml",
                    productPrice = 30.0,
                    availability = "In Stock",
                    productUrl = "https://www.zeptonow.com/search?token=secret"
                )
            )
        )
    )

    @Test
    fun build_mapsPriceComparisonToProductResultsWithoutUrls() {
        val json = Esp32DisplayProtocol.build(groceryPayload(), "Milk is 30 rupees", RobotExpression.SPEAKING, "req-1")
        assertEquals("product_results", json.getString("type"))
        assertEquals("success", json.getString("status"))
        assertEquals("req-1", json.getString("requestId"))
        assertEquals("speaking", json.getString("expression"))
        val first = json.getJSONArray("results").getJSONObject(0)
        assertEquals("₹30", first.getString("price"))
        assertEquals("Zepto", first.getString("platform"))
        assertEquals("500 ml", first.getString("detail"))
        assertFalse("payload must never leak product URLs/tokens", json.toString().contains("secret"))
        assertFalse("payload must never leak product URLs", json.toString().contains("zeptonow.com"))
    }

    @Test
    fun build_mapsTrainsAndBuses() {
        val trains = Esp32DisplayProtocol.build(
            RichAssistantPayload(
                trains = listOf(
                    TrainCardItem(
                        trainNumber = "12635",
                        trainName = "Vaigai SF Exp",
                        departureTime = "13:15",
                        arrivalTime = "20:30",
                        fareRange = "340",
                        availabilityStatus = "AVL 42"
                    )
                )
            ),
            "trains", RobotExpression.HAPPY, "r2"
        )
        assertEquals("train_results", trains.getString("type"))
        assertEquals("12635 • Vaigai SF Exp", trains.getJSONArray("results").getJSONObject(0).getString("name"))
        assertEquals("₹340", trains.getJSONArray("results").getJSONObject(0).getString("price"))

        val buses = Esp32DisplayProtocol.build(
            RichAssistantPayload(
                buses = listOf(
                    BusCardItem(
                        tripId = "1",
                        operator = "zingbus plus",
                        busType = "A/C Sleeper",
                        departureTime = "21:40",
                        arrivalTime = "06:30",
                        fare = 855.0,
                        availableSeats = 10
                    )
                )
            ),
            "buses", RobotExpression.HAPPY, "r3"
        )
        assertEquals("bus_results", buses.getString("type"))
        assertEquals("₹855", buses.getJSONArray("results").getJSONObject(0).getString("price"))
        assertEquals("10 seats", buses.getJSONArray("results").getJSONObject(0).getString("availability"))
    }

    @Test
    fun build_paginatesMoreThanPageSizeResults() {
        val items = (1..9).map { i ->
            PriceComparisonItem(platform = "Amazon", productName = "Product $i", productPrice = 100.0 * i)
        }
        val json = Esp32DisplayProtocol.build(
            RichAssistantPayload(priceComparison = PriceComparisonData(domain = "shopping", items = items)),
            "many", RobotExpression.HAPPY, "r4"
        )
        assertEquals(9, json.getJSONArray("results").length())
        val pagination = json.getJSONObject("pagination")
        assertEquals(3, pagination.getInt("totalPages"))
        assertTrue(pagination.getBoolean("hasMore"))
        assertEquals(1, pagination.getInt("nextPage"))
    }

    @Test
    fun buildGeneralAndErrorAndLoadingShapes() {
        val general = Esp32DisplayProtocol.build(null, "hello", RobotExpression.LISTENING, "r5")
        assertEquals("general", general.getString("type"))
        assertEquals("listening", general.getString("expression"))
        assertEquals("success", general.getString("status"))

        val loading = Esp32DisplayProtocol.buildLoading("r6")
        assertEquals("loading", loading.getString("status"))
        assertEquals("thinking", loading.getString("expression"))

        val error = Esp32DisplayProtocol.buildError("r7", "network down")
        assertEquals("error", error.getString("type"))
        assertEquals("sad", error.getString("expression"))
        assertEquals("network down", error.getString("error"))
    }

    @Test
    fun parseSuccessBody_stripsInternalTokensAndHtml() {
        val outcome = NashaAiApiService().parseSuccessBody(
            """{"reply":"<|channel|>thought <channel|>The price is 800 rupees.<br>Enjoy!"}"""
        )
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        assertEquals(
            "The price is 800 rupees. Enjoy!",
            (outcome as NashaAiApiService.ApiOutcome.Success).reply
        )
    }

    @Test
    fun build_mapsCartSummaryToCartSummaryType() {
        val payload = RichAssistantPayload(
            cartSummary = com.lovebot.connect.assistant.model.CartSummaryData(
                items = listOf(
                    com.lovebot.connect.assistant.model.CartSummaryItem(
                        name = "Amul Gold Special Fresh Milk | Pouch",
                        price = 38.0,
                        platform = "Zepto"
                    )
                ),
                totalText = "To pay ₹38"
            )
        )
        val json = Esp32DisplayProtocol.build(payload, "added to cart", RobotExpression.HAPPY, "rc1")
        assertEquals("cart_summary", json.getString("type"))
        assertEquals("₹38", json.getJSONArray("results").getJSONObject(0).getString("price"))
    }

    @Test
    fun parseSuccessBody_parsesCartSummary() {
        val outcome = NashaAiApiService().parseSuccessBody(
            """{"reply":"Added to cart","richPayload":{"cartSummary":{"items":[{"name":"Amul Gold","price":38,"platform":"Zepto"}],"totalText":"To pay ₹38","cartUrl":"https://zepto.com/cart"}}}"""
        )
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        val cart = (outcome as NashaAiApiService.ApiOutcome.Success).richPayload?.cartSummary
        assertEquals("Amul Gold", cart?.items?.firstOrNull()?.name)
        assertEquals(38.0, cart?.items?.firstOrNull()?.price ?: -1.0, 0.01)
        assertEquals("To pay ₹38", cart?.totalText)
    }

    @Test
    fun parseSuccessBody_parsesBusSeatMapScreenshot() {
        val outcome = NashaAiApiService().parseSuccessBody(
            """{"reply":"seats","richPayload":{"busSeatMap":{"tripId":"55986709","seatMapSupported":true,"seats":[{"seatNumber":"4W","row":0,"column":1,"deck":"LOWER","isSleeper":false,"status":"AVAILABLE","fare":450}],"screenshotBase64":"Zm9v"}}}"""
        )
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        val map = (outcome as NashaAiApiService.ApiOutcome.Success).richPayload?.busSeatMap
        assertEquals("Zm9v", map?.screenshotBase64)
        assertEquals("4W", map?.seats?.firstOrNull()?.seatNumber)
        assertEquals(true, map?.seats?.firstOrNull()?.isAvailable)
    }

    @Test
    fun parseSuccessBody_parsesReviewsAndBuilderMapsThem() {
        val outcome = NashaAiApiService().parseSuccessBody(
            """{"reply":"reviews","richPayload":{"reviews":{"platform":"Amazon India","url":"https://www.amazon.in/dp/B0TEST","positives":[{"rating":5,"title":"Great sound","text":"Loved it"}],"negatives":[{"rating":1,"title":"Poor battery","text":"Drains fast"}]}}}"""
        )
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        val success = outcome as NashaAiApiService.ApiOutcome.Success
        assertEquals("Great sound", success.richPayload?.reviews?.positives?.firstOrNull()?.title)
        val display = Esp32DisplayProtocol.build(success.richPayload, "reviews", RobotExpression.HAPPY, "rr1")
        assertEquals("product_reviews", display.getString("type"))
        assertEquals("Great sound", display.getJSONArray("results").getJSONObject(0).getString("name"))
    }

    @Test
    fun parseSuccessBody_parsesMovieSeatMapWithScreenshotAndBuilderMapsThem() {
        val outcome = NashaAiApiService().parseSuccessBody(
            """{"reply":"seats","richPayload":{"movieSeatMap":{"showId":"district|09:00 AM|Makkal Kaavalan|https://www.district.in/movies/pvr-CD1","movieName":"Makkal Kaavalan","theatreName":"PVR Sathyam","showtime":"09:00 AM","seatMapSupported":true,"totalSeats":2,"availableSeatsCount":1,"seats":[{"row":"L","seatNumber":"L3","column":3,"category":"Executive","price":183,"status":"AVAILABLE"},{"row":"L","seatNumber":"L5","column":5,"category":"Executive","price":183,"status":"OCCUPIED"}],"screenshotBase64":"ZmFrZS1zaG90","screenshotMime":"image/jpeg"}}}"""
        )
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        val success = outcome as NashaAiApiService.ApiOutcome.Success
        val seatMap = success.richPayload?.movieSeatMap
        assertEquals("L3", seatMap?.seats?.firstOrNull()?.seatNumber)
        assertEquals("ZmFrZS1zaG90", seatMap?.screenshotBase64)
        val display = Esp32DisplayProtocol.build(success.richPayload, "seats", RobotExpression.HAPPY, "rm1")
        assertEquals("seat_layout", display.getString("type"))
        assertEquals("Seat L3", display.getJSONArray("results").getJSONObject(0).getString("name"))
    }

    @Test
    fun parseSuccessBody_parsesBookingsAndBuilderMapsThem() {
        val outcome = NashaAiApiService().parseSuccessBody(
            """{"reply":"bookings","richPayload":{"bookings":{"platform":"redBus","ordersUrl":"https://www.redbus.in/mybookings","items":[{"ref":"TB12345678","title":"ATS Travels Chennai to Salem","status":"Upcoming","cancelAvailable":true}]}}}"""
        )
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        val success = outcome as NashaAiApiService.ApiOutcome.Success
        assertEquals("TB12345678", success.richPayload?.bookings?.items?.firstOrNull()?.ref)
        val display = Esp32DisplayProtocol.build(success.richPayload, "bookings", RobotExpression.HAPPY, "rb1")
        assertEquals("bookings", display.getString("type"))
        assertEquals("ATS Travels Chennai to Salem", display.getJSONArray("results").getJSONObject(0).getString("name"))
    }

    @Test
    fun client_postsDisplayJsonToEsp32Endpoint() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
        server.start()
        try {
            val host = server.url("/").toString().removePrefix("http://").trimEnd('/')
            val client = Esp32DisplayClient(hostProvider = { host })
            val json = Esp32DisplayProtocol.build(groceryPayload(), "hi", RobotExpression.HAPPY, "req-9")
            assertTrue(client.send(json))
            val recorded = server.takeRequest()
            assertEquals("/display", recorded.path)
            assertEquals("POST", recorded.method)
            assertTrue(recorded.body.readUtf8().contains("product_results"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun client_disabledOrUnreachableFailsSilently() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val host = server.url("/").toString().removePrefix("http://").trimEnd('/')
            val disabled = Esp32DisplayClient(hostProvider = { host }, enabledProvider = { false })
            assertFalse(disabled.send(Esp32DisplayProtocol.build(null, "x", RobotExpression.HAPPY, "r")))
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
        val unreachable = Esp32DisplayClient(hostProvider = { "127.0.0.1:1" })
        assertFalse(unreachable.send(Esp32DisplayProtocol.build(null, "x", RobotExpression.HAPPY, "r")))
    }
}
