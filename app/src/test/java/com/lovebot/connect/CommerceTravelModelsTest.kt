package com.lovebot.connect

import com.lovebot.connect.assistant.model.AssistantMessage
import com.lovebot.connect.assistant.model.AssistedBookingState
import com.lovebot.connect.assistant.model.ProviderActionLink
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.model.VerificationBadgeStatus
import com.lovebot.connect.assistant.model.VoiceSettings
import com.lovebot.connect.assistant.network.NashaAiApiService
import com.lovebot.connect.assistant.repository.AssistantRepository
import com.lovebot.connect.assistant.repository.NashaAiRepository
import com.lovebot.connect.assistant.repository.NashaAiResult
import com.lovebot.connect.assistant.viewmodel.VoiceAssistantViewModel
import com.lovebot.connect.assistant.voice.SpeechCallbacks
import com.lovebot.connect.assistant.voice.SpeechClient
import com.lovebot.connect.assistant.voice.TtsClient
import com.lovebot.connect.assistant.voice.VoiceSettingsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CommerceTravelModelsTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun parseSuccessBody_keepsBackwardsCompatibilityWithoutRichPayload() {
        val api = NashaAiApiService()
        val outcome = api.parseSuccessBody("""{"reply":"Hello!","deviceAction":null}""")
        assertTrue(outcome is NashaAiApiService.ApiOutcome.Success)
        val success = outcome as NashaAiApiService.ApiOutcome.Success
        assertEquals("Hello!", success.reply)
        assertNull(success.deviceAction)
        assertNull(success.richPayload)
    }

    @Test
    fun parseSuccessBody_parsesMovieAndSeatMapRichPayload() {
        val api = NashaAiApiService()
        val raw = """
            {
              "reply": "Found seats for Pushpa 2 at PVR Velachery.",
              "richPayload": {
                "bookingState": "SELECTION_MADE",
                "verificationStatus": "LIVE_VERIFIED",
                "lastCheckedAt": "8 Dec, 10:30 am",
                "movies": [
                  {
                    "movieId": "mov-1",
                    "title": "Pushpa 2",
                    "language": "Tamil",
                    "format": "2D",
                    "city": "Chennai",
                    "theatreChain": "PVR",
                    "verificationStatus": "LIVE_VERIFIED"
                  }
                ],
                "movieSeatMap": {
                  "showId": "show-99",
                  "movieName": "Pushpa 2",
                  "theatreName": "PVR Velachery",
                  "showtime": "7:30 PM",
                  "seatMapSupported": true,
                  "totalSeats": 4,
                  "availableSeatsCount": 3,
                  "requestedTickets": 2,
                  "reclinerAvailable": true,
                  "adjacentOptions": [
                    { "row": "A", "category": "Recliner", "pricePerSeat": 420, "seats": ["A1", "A2"] }
                  ],
                  "seats": [
                    { "row": "A", "seatNumber": "A1", "column": 1, "category": "Recliner", "price": 420, "status": "AVAILABLE" },
                    { "row": "A", "seatNumber": "A2", "column": 2, "category": "Recliner", "price": 420, "status": "AVAILABLE" },
                    { "row": "A", "seatNumber": "A3", "column": 3, "category": "Recliner", "price": 420, "status": "OCCUPIED" }
                  ],
                  "bookingUrl": "https://www.pvrcinemas.com/"
                }
              }
            }
        """.trimIndent()

        val outcome = api.parseSuccessBody(raw) as NashaAiApiService.ApiOutcome.Success
        val rp = outcome.richPayload
        assertNotNull(rp)
        assertEquals(AssistedBookingState.SELECTION_MADE, rp?.bookingState)
        assertEquals(VerificationBadgeStatus.LIVE_VERIFIED, rp?.verificationStatus)
        assertEquals("8 Dec, 10:30 am", rp?.lastCheckedAt)
        assertEquals(1, rp?.movies?.size)
        assertEquals("Pushpa 2", rp?.movies?.first()?.title)

        val seatMap = rp?.movieSeatMap
        assertNotNull(seatMap)
        assertTrue(seatMap!!.seatMapSupported)
        assertTrue(seatMap.reclinerAvailable)
        assertEquals(listOf("A1", "A2"), seatMap.adjacentOptions.first().seats)
        assertTrue(seatMap.seats[0].isAvailable)
        assertTrue(seatMap.seats[0].isRecliner)
        assertFalse(seatMap.seats[2].isAvailable)
    }

    @Test
    fun parseSuccessBody_parsesTrainsBusesQuickCommerceAndZomato() {
        val api = NashaAiApiService()
        val raw = """
            {
              "reply": "Here are verified comparison results.",
              "richPayload": {
                "bookingState": "AWAITING_USER_CONFIRMATION",
                "trains": [
                  {
                    "trainNumber": "12675",
                    "trainName": "Kovai Express",
                    "sourceStation": "MAS",
                    "destinationStation": "CBE",
                    "departureTime": "06:10",
                    "arrivalTime": "14:05",
                    "availableClasses": ["CC", "2S"],
                    "verificationStatus": "LIVE_VERIFIED"
                  }
                ],
                "buses": [
                  {
                    "tripId": "trip-1",
                    "operator": "IntrCity SmartBus",
                    "busType": "AC Sleeper",
                    "fare": 899,
                    "availableSeats": 14,
                    "verificationStatus": "LIVE_VERIFIED"
                  }
                ],
                "busSeatMap": {
                  "tripId": "trip-1",
                  "seatMapSupported": true,
                  "availableSeatsCount": 1,
                  "hasUpperDeck": true,
                  "seats": [
                    { "seatNumber": "U1", "row": 1, "column": 1, "deck": "UPPER", "isSleeper": true, "status": "AVAILABLE", "ladiesSeat": true, "fare": 899 }
                  ]
                },
                "priceComparison": {
                  "ok": true,
                  "domain": "quick_commerce",
                  "query": "Amul Taaza Milk 500 ml",
                  "location": "T. Nagar, Chennai (600017)",
                  "lastCheckedLabel": "8 Dec, 10:35 am",
                  "lowestVerifiedPrice": {
                    "platform": "Zepto",
                    "productName": "Amul Taaza Milk 500 ml",
                    "productPrice": 27,
                    "deliveryFee": 0,
                    "totalEstimatedCost": 27,
                    "verificationStatus": "LIVE_VERIFIED",
                    "productUrl": "https://www.zeptonow.com/"
                  },
                  "items": [
                    {
                      "platform": "Zepto",
                      "productName": "Amul Taaza Milk",
                      "quantity": "500 ml",
                      "productPrice": 27,
                      "deliveryFee": 0,
                      "totalEstimatedCost": 27,
                      "availability": "In Stock",
                      "inStock": true,
                      "deliveryEstimate": "10 mins",
                      "verificationStatus": "LIVE_VERIFIED"
                    }
                  ],
                  "unavailablePlatforms": ["Swiggy Instamart"]
                },
                "restaurants": [
                  {
                    "restaurantId": "r-1",
                    "name": "Buhari Hotel",
                    "locality": "Mount Road, Chennai",
                    "cuisines": "Biryani, South Indian",
                    "rating": 4.3,
                    "matchingDish": "Chicken Biryani",
                    "dishPrice": 320,
                    "zomatoUrl": "https://www.zomato.com/"
                  }
                ],
                "bookingSummary": {
                  "serviceType": "movie",
                  "provider": "PVR INOX",
                  "movieName": "Pushpa 2",
                  "tickets": 2,
                  "seats": ["A1", "A2"],
                  "ticketPrice": 420,
                  "fees": 60,
                  "taxes": 15,
                  "totalAmount": 915,
                  "verificationStatus": "LIVE_VERIFIED",
                  "bookingUrl": "https://www.pvrcinemas.com/",
                  "confirmationPrompt": "Continue?"
                },
                "providerAction": {
                  "label": "Continue to Official PVR INOX",
                  "url": "https://www.pvrcinemas.com/",
                  "provider": "PVR INOX",
                  "autoOpen": true,
                  "packageName": "com.zeptoconsumerapp"
                }
              }
            }
        """.trimIndent()

        val outcome = api.parseSuccessBody(raw) as NashaAiApiService.ApiOutcome.Success
        val rp = outcome.richPayload!!
        assertEquals("12675", rp.trains.first().trainNumber)
        assertEquals("IntrCity SmartBus", rp.buses.first().operator)
        assertTrue(rp.busSeatMap!!.hasUpperDeck)
        assertTrue(rp.busSeatMap.seats.first().ladiesSeat)
        assertEquals("quick_commerce", rp.priceComparison!!.domain)
        assertEquals("Zepto", rp.priceComparison.lowestVerifiedPrice!!.platform)
        assertEquals(listOf("Swiggy Instamart"), rp.priceComparison.unavailablePlatforms)
        assertEquals("Buhari Hotel", rp.restaurants.first().name)
        assertEquals(915.0, rp.bookingSummary!!.totalAmount!!, 0.01)
        assertTrue(rp.providerAction!!.autoOpen)
        assertEquals("com.zeptoconsumerapp", rp.providerAction!!.packageName)
    }

    @Test
    fun repository_propagatesRichPayloadFromWorkerResponse() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "reply": "Found 1 train.",
                      "richPayload": {
                        "bookingState": "RESULTS_AVAILABLE",
                        "trains": [{ "trainNumber": "12609", "trainName": "Chennai Express" }]
                      }
                    }
                    """.trimIndent()
                )
        )
        server.start()
        try {
            val repo = NashaAiRepository(
                apiService = NashaAiApiService(endpointUrl = server.url("/").toString()),
                isNetworkAvailable = { true }
            )
            val result = repo.sendMessage("Trains from Chennai to Bengaluru")
            assertTrue(result is NashaAiResult.Success)
            val success = result as NashaAiResult.Success
            assertEquals("Found 1 train.", success.reply)
            assertEquals("12609", success.richPayload?.trains?.firstOrNull()?.trainNumber)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun viewModel_attachesRichPayloadWithoutAlteringSpokenTextAndTracksProviderReturn() = runTest {
        val tts = FakeTtsClient()
        val speech = FakeSpeechClient()
        val samplePayload = RichAssistantPayload(
            bookingState = AssistedBookingState.AWAITING_USER_CONFIRMATION,
            providerAction = ProviderActionLink(
                label = "Continue to Official PVR INOX",
                url = "https://www.pvrcinemas.com/",
                provider = "PVR INOX",
                autoOpen = false
            )
        )
        val repo = FakeAssistantRepository { _, _ ->
            NashaAiResult.Success(
                reply = "Would you like me to continue to PVR INOX?",
                richPayload = samplePayload
            )
        }
        val viewModel = VoiceAssistantViewModel(
            repository = repo,
            voiceSettingsProvider = FakeSettingsProvider(),
            speechClient = speech,
            ttsClient = tts,
            happyResetDelayMs = 0L
        )

        viewModel.submitUserPrompt("Continue with seats A1 and A2")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("Would you like me to continue to PVR INOX?", tts.lastSpokenText)
        assertEquals(2, state.messages.size)
        assertEquals(samplePayload, state.messages.last().richPayload)
        assertEquals(AssistedBookingState.AWAITING_USER_CONFIRMATION, state.activeBookingState)

        // User taps Continue to provider -> leaves app (ON_STOP / onScreenExit) -> returns (ON_RESUME)
        val action = samplePayload.providerAction!!
        viewModel.markProviderOpened(action)
        assertEquals(AssistedBookingState.USER_COMPLETING_CHECKOUT, viewModel.uiState.value.activeBookingState)

        viewModel.onScreenExit()
        assertNotNull(viewModel.uiState.value.pendingProviderReturnVerification)

        viewModel.onReturnedFromProviderApp()
        assertEquals(AssistedBookingState.BOOKING_NOT_VERIFIED, viewModel.uiState.value.activeBookingState)

        viewModel.confirmOrDismissProviderReturn(completed = true)
        assertEquals(AssistedBookingState.BOOKING_CONFIRMED, viewModel.uiState.value.activeBookingState)
        assertNull(viewModel.uiState.value.pendingProviderReturnVerification)
    }

    @Test
    fun parseSuccessBody_parsesPriceComparisonMetricsAndPriceHistory() {
        val api = NashaAiApiService()
        val raw = """
            {
              "reply": "Lowest price on Myntra is 799 INR.",
              "richPayload": {
                "priceComparison": {
                  "ok": true,
                  "domain": "shopping",
                  "query": "Cotton Kurta",
                  "lowestVerifiedPrice": {
                    "platform": "Myntra",
                    "productName": "Cotton Kurta",
                    "productPrice": 799,
                    "deliveryFee": 0,
                    "totalEstimatedCost": 799,
                    "verificationStatus": "LIVE_VERIFIED"
                  },
                  "highestDiscountOffer": {
                    "platform": "Myntra",
                    "productName": "Cotton Kurta",
                    "discountPercent": 50,
                    "discount": "50% off",
                    "productPrice": 799,
                    "mrp": 1599,
                    "productUrl": "https://www.myntra.com/"
                  },
                  "priceHistory": {
                    "hasHistory": true,
                    "previousPrice": 999,
                    "currentPrice": 799,
                    "priceDifference": -200,
                    "percentageChange": -20.02,
                    "currency": "INR",
                    "points": [
                      { "timestamp": "2026-12-06T10:00:00Z", "price": 999, "platform": "Meesho" },
                      { "timestamp": "2026-12-07T10:00:00Z", "price": 799, "platform": "Myntra" }
                    ]
                  },
                  "items": [
                    {
                      "platform": "Myntra",
                      "productName": "Cotton Kurta",
                      "productPrice": 799,
                      "mrp": 1599,
                      "discount": "50% off",
                      "discountPercent": 50,
                      "deliveryFee": 0,
                      "totalEstimatedCost": 799,
                      "priceDifferenceFromLowest": 0,
                      "rating": 4.4,
                      "reviewCount": 320,
                      "merchant": "Myntra Fashion",
                      "imageUrl": "https://assets.myntassets.com/kurta.jpg",
                      "availability": "In Stock",
                      "inStock": true,
                      "verificationStatus": "LIVE_VERIFIED"
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val outcome = api.parseSuccessBody(raw) as NashaAiApiService.ApiOutcome.Success
        val cmp = outcome.richPayload?.priceComparison
        assertNotNull(cmp)
        assertEquals(50, cmp!!.highestDiscountOffer?.discountPercent)
        assertEquals(50, cmp.items.first().discountPercent)
        assertEquals(4.4, cmp.items.first().rating!!, 0.01)
        assertEquals(320, cmp.items.first().reviewCount)
        assertEquals("Myntra Fashion", cmp.items.first().merchant)
        assertEquals(0.0, cmp.items.first().priceDifferenceFromLowest!!, 0.01)
        val history = cmp.priceHistory!!
        assertTrue(history.hasHistory)
        assertEquals(999.0, history.previousPrice!!, 0.01)
        assertEquals(799.0, history.currentPrice!!, 0.01)
        assertEquals(2, history.points.size)
    }

    @Test
    fun parseSuccessBody_parsesPriceHistoryOnlyPayloadWithSingleSnapshot() {
        val api = NashaAiApiService()
        val raw = """
            {
              "reply": "Only one price snapshot has been recorded so far.",
              "richPayload": {
                "priceComparison": {
                  "ok": true,
                  "domain": "shopping",
                  "query": "Sony WH-1000XM5",
                  "items": [],
                  "priceHistory": {
                    "hasHistory": false,
                    "previousPrice": null,
                    "currentPrice": 26990,
                    "currency": "INR",
                    "points": [
                      { "timestamp": "2026-12-07T10:00:00Z", "price": 26990, "platform": "Amazon India" }
                    ],
                    "note": "Only a single price snapshot has been recorded so far."
                  }
                }
              }
            }
        """.trimIndent()

        val outcome = api.parseSuccessBody(raw) as NashaAiApiService.ApiOutcome.Success
        val cmp = outcome.richPayload?.priceComparison
        assertNotNull(cmp)
        val history = cmp!!.priceHistory!!
        assertFalse(history.hasHistory)
        assertNull(history.previousPrice)
        assertEquals(26990.0, history.currentPrice!!, 0.01)
    }

    private class FakeSettingsProvider : VoiceSettingsProvider {
        override fun getVoiceSettings(): VoiceSettings = VoiceSettings()
    }

    private class FakeAssistantRepository(
        private val handler: suspend (String, List<AssistantMessage>) -> NashaAiResult
    ) : AssistantRepository {
        override suspend fun sendMessage(
            message: String,
            sessionHistory: List<AssistantMessage>
        ): NashaAiResult = handler(message, sessionHistory)
    }

    private class FakeSpeechClient : SpeechClient {
        override fun isRecognitionAvailable(): Boolean = true
        override fun startListening(languageTag: String, callbacks: SpeechCallbacks) = Unit
        override fun cancelListening() = Unit
        override fun destroy() = Unit
    }

    private class FakeTtsClient : TtsClient {
        var lastSpokenText: String? = null
        override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
        override fun speak(
            text: String,
            settings: VoiceSettings,
            onStart: () -> Unit,
            onDone: () -> Unit,
            onError: (String) -> Unit
        ) {
            lastSpokenText = text
            onStart()
            onDone()
        }
        override fun stop() = Unit
        override fun shutdown() = Unit
    }
}
