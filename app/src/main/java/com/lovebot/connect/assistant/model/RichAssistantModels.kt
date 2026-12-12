package com.lovebot.connect.assistant.model

import org.json.JSONArray
import org.json.JSONObject

enum class VerificationBadgeStatus(val displayLabel: String) {
    LIVE_VERIFIED("Live Verified"),
    PROVIDER_REPORTED("Provider Reported"),
    ESTIMATED("Estimated"),
    UNAVAILABLE("Unavailable"),
    STALE("Stale"),
    MOCK_TEST_DATA("Test Data");

    companion object {
        fun fromRaw(raw: String?): VerificationBadgeStatus = when (raw?.trim()?.uppercase()) {
            "LIVE_VERIFIED", "VERIFIED_LIVE" -> LIVE_VERIFIED
            "PROVIDER_REPORTED", "PROVIDER_DISPLAYED" -> PROVIDER_REPORTED
            "ESTIMATED" -> ESTIMATED
            "STALE" -> STALE
            "MOCK_TEST_DATA" -> MOCK_TEST_DATA
            else -> UNAVAILABLE
        }
    }
}

enum class AssistedBookingState(val displayLabel: String) {
    SEARCHING("Searching"),
    RESULTS_AVAILABLE("Results Available"),
    SELECTION_MADE("Selection Made"),
    AVAILABILITY_RECHECKED("Availability Re-checked"),
    AWAITING_USER_CONFIRMATION("Awaiting Confirmation"),
    OPENING_PROVIDER("Opening Provider"),
    USER_COMPLETING_CHECKOUT("Completing Checkout"),
    BOOKING_NOT_VERIFIED("Booking Not Verified"),
    BOOKING_CONFIRMED("Booking Confirmed");

    companion object {
        fun fromRaw(raw: String?): AssistedBookingState? = when (raw?.trim()?.uppercase()) {
            "SEARCHING" -> SEARCHING
            "RESULTS_AVAILABLE" -> RESULTS_AVAILABLE
            "SELECTION_MADE" -> SELECTION_MADE
            "AVAILABILITY_RECHECKED" -> AVAILABILITY_RECHECKED
            "AWAITING_USER_CONFIRMATION" -> AWAITING_USER_CONFIRMATION
            "OPENING_PROVIDER" -> OPENING_PROVIDER
            "USER_COMPLETING_CHECKOUT" -> USER_COMPLETING_CHECKOUT
            "BOOKING_NOT_VERIFIED" -> BOOKING_NOT_VERIFIED
            "BOOKING_CONFIRMED" -> BOOKING_CONFIRMED
            else -> null
        }
    }
}

data class MovieCardItem(
    val movieId: String,
    val title: String,
    val language: String? = null,
    val format: String? = null,
    val ageRating: String? = null,
    val duration: String? = null,
    val city: String? = null,
    val theatreChain: String? = null,
    val showDate: String? = null,
    val snippet: String? = null,
    val bookingUrl: String? = null,
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.PROVIDER_REPORTED
)

data class TheatreCardItem(
    val theatreId: String,
    val name: String,
    val chain: String? = null,
    val city: String? = null,
    val locality: String? = null,
    val address: String? = null,
    val movieName: String? = null,
    val showtimes: List<String> = emptyList(),
    val bookingUrl: String? = null,
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.PROVIDER_REPORTED
)

data class ShowtimeItem(
    val showId: String,
    val showtime: String,
    val language: String? = null,
    val format: String? = null,
    val categories: List<String> = emptyList(),
    val startingPrice: Double? = null,
    val availabilityStatus: String? = null,
    val bookingUrl: String? = null
)

data class MovieSeatItem(
    val row: String,
    val seatNumber: String,
    val column: Int = 0,
    val category: String = "Standard",
    val price: Double? = null,
    val status: String = "OCCUPIED"
) {
    val isAvailable: Boolean get() = status.equals("AVAILABLE", ignoreCase = true)
    val isRecliner: Boolean get() = category.contains("recliner", ignoreCase = true)
}

data class AdjacentSeatOption(
    val row: String,
    val category: String,
    val pricePerSeat: Double? = null,
    val seats: List<String> = emptyList()
)

data class MovieSeatMapData(
    val showId: String,
    val movieName: String? = null,
    val theatreName: String? = null,
    val showtime: String? = null,
    val seatMapSupported: Boolean = false,
    val totalSeats: Int = 0,
    val availableSeatsCount: Int = 0,
    val requestedTickets: Int = 2,
    val reclinerAvailable: Boolean = false,
    val adjacentOptions: List<AdjacentSeatOption> = emptyList(),
    val seats: List<MovieSeatItem> = emptyList(),
    val screenshotBase64: String? = null,
    val screenshotMime: String? = null,
    val bookingUrl: String? = null
)

data class TrainCardItem(
    val trainNumber: String,
    val trainName: String,
    val sourceStation: String? = null,
    val destinationStation: String? = null,
    val departureTime: String? = null,
    val arrivalTime: String? = null,
    val duration: String? = null,
    val availableClasses: List<String> = emptyList(),
    val fareRange: String? = null,
    val availabilityStatus: String? = null,
    val dateReadable: String? = null,
    val bookingUrl: String? = null,
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.PROVIDER_REPORTED
)

data class BusCardItem(
    val tripId: String,
    val operator: String,
    val busName: String? = null,
    val busType: String? = null,
    val fromCity: String? = null,
    val toCity: String? = null,
    val dateReadable: String? = null,
    val departureTime: String? = null,
    val arrivalTime: String? = null,
    val duration: String? = null,
    val boardingPoint: String? = null,
    val droppingPoint: String? = null,
    val fare: Double? = null,
    val availableSeats: Int? = null,
    val bookingUrl: String? = null,
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.PROVIDER_REPORTED
)

data class BusSeatItem(
    val seatNumber: String,
    val row: Int = 0,
    val column: Int = 0,
    val deck: String = "LOWER",
    val isSleeper: Boolean = false,
    val status: String = "OCCUPIED",
    val ladiesSeat: Boolean = false,
    val fare: Double? = null
) {
    val isAvailable: Boolean get() = status.equals("AVAILABLE", ignoreCase = true)
}

data class BusSeatMapData(
    val tripId: String,
    val seatMapSupported: Boolean = false,
    val maxSeatsPerTicket: Int = 6,
    val availableSeatsCount: Int = 0,
    val hasUpperDeck: Boolean = false,
    val seats: List<BusSeatItem> = emptyList(),
    val screenshotBase64: String? = null
)

data class LowestPriceHighlight(
    val platform: String,
    val productName: String,
    val productPrice: Double? = null,
    val deliveryFee: Double? = null,
    val totalEstimatedCost: Double? = null,
    val currency: String = "INR",
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.PROVIDER_REPORTED,
    val productUrl: String? = null
)

data class PriceComparisonItem(
    val platform: String,
    val productName: String,
    val quantity: String? = null,
    val variant: String? = null,
    val productPrice: Double? = null,
    val mrp: Double? = null,
    val discount: String? = null,
    val discountPercent: Int? = null,
    val deliveryFee: Double? = null,
    val taxes: Double? = null,
    val totalEstimatedCost: Double? = null,
    val priceDifferenceFromLowest: Double? = null,
    val currency: String = "INR",
    val availability: String? = null,
    val inStock: Boolean = false,
    val rating: Double? = null,
    val reviewCount: Int? = null,
    val merchant: String? = null,
    val deliveryEstimate: String? = null,
    val productUrl: String? = null,
    val imageUrl: String? = null,
    val urlConfidence: String? = null,
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.UNAVAILABLE
)

data class HighestDiscountHighlight(
    val platform: String,
    val productName: String,
    val discountPercent: Int,
    val discount: String? = null,
    val productPrice: Double? = null,
    val mrp: Double? = null,
    val currency: String = "INR",
    val productUrl: String? = null
)

data class PriceHistoryPoint(
    val timestamp: String,
    val price: Double,
    val platform: String? = null,
    val currency: String = "INR"
)

data class PriceHistoryData(
    val hasHistory: Boolean = false,
    val previousPrice: Double? = null,
    val currentPrice: Double? = null,
    val priceDifference: Double? = null,
    val percentageChange: Double? = null,
    val currency: String = "INR",
    val points: List<PriceHistoryPoint> = emptyList(),
    val note: String? = null
)

data class PriceComparisonData(
    val ok: Boolean = true,
    val domain: String = "shopping",
    val query: String = "",
    val location: String? = null,
    val lastCheckedAt: String? = null,
    val lastCheckedLabel: String? = null,
    val lowestVerifiedPrice: LowestPriceHighlight? = null,
    val highestDiscountOffer: HighestDiscountHighlight? = null,
    val priceHistory: PriceHistoryData? = null,
    val items: List<PriceComparisonItem> = emptyList(),
    val unavailablePlatforms: List<String> = emptyList()
)

data class RestaurantCardItem(
    val restaurantId: String,
    val name: String,
    val locality: String? = null,
    val cuisines: String? = null,
    val rating: Double? = null,
    val matchingDish: String? = null,
    val dishPrice: Double? = null,
    val deliveryCharge: Double? = null,
    val deliveryEta: String? = null,
    val availability: String? = null,
    val zomatoUrl: String? = null,
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.PROVIDER_REPORTED
)

data class BookingSummaryData(
    val serviceType: String,
    val provider: String,
    val movieName: String? = null,
    val city: String? = null,
    val theatreName: String? = null,
    val operator: String? = null,
    val busType: String? = null,
    val trainNumber: String? = null,
    val trainName: String? = null,
    val source: String? = null,
    val destination: String? = null,
    val fromCity: String? = null,
    val toCity: String? = null,
    val date: String? = null,
    val showtime: String? = null,
    val departureTime: String? = null,
    val travelClass: String? = null,
    val tickets: Int? = null,
    val passengers: Int? = null,
    val seats: List<String> = emptyList(),
    val seatCategory: String? = null,
    val ticketPrice: Double? = null,
    val fees: Double? = null,
    val taxes: Double? = null,
    val totalAmount: Double? = null,
    val currency: String = "INR",
    val verificationStatus: VerificationBadgeStatus = VerificationBadgeStatus.UNAVAILABLE,
    val bookingUrl: String? = null,
    val bookingState: AssistedBookingState? = null,
    val confirmationPrompt: String? = null
)

data class ProviderActionLink(
    val label: String,
    val url: String,
    val provider: String,
    val autoOpen: Boolean = false,
    /** Optional Android package (e.g. Zepto) to open the URL inside that app first. */
    val packageName: String? = null
)

data class ProductReviewItem(
    val rating: Double? = null,
    val title: String? = null,
    val text: String
)

data class ProductReviewsData(
    val platform: String? = null,
    val url: String? = null,
    val positives: List<ProductReviewItem> = emptyList(),
    val negatives: List<ProductReviewItem> = emptyList()
)

data class BookingListItem(
    val ref: String? = null,
    val title: String? = null,
    val status: String? = null,
    val cancelAvailable: Boolean = false
)

data class BookingsData(
    val platform: String? = null,
    val ordersUrl: String? = null,
    val items: List<BookingListItem> = emptyList()
)

data class CartSummaryItem(
    val name: String,
    val price: Double? = null,
    val platform: String? = null,
    val mrp: Double? = null,
    val discount: String? = null,
    val discountPercent: Int? = null,
    val quantity: String? = null,
    val imageUrl: String? = null,
    val productUrl: String? = null
)

data class CartSummaryData(
    val items: List<CartSummaryItem> = emptyList(),
    val totalText: String? = null,
    val cartUrl: String? = null,
    val purchaseId: String? = null,
    val provider: String? = null
)

data class RichAssistantPayload(
    val bookingState: AssistedBookingState? = null,
    val verificationStatus: VerificationBadgeStatus? = null,
    val lastCheckedAt: String? = null,
    val movies: List<MovieCardItem> = emptyList(),
    val theatres: List<TheatreCardItem> = emptyList(),
    val showtimes: List<ShowtimeItem> = emptyList(),
    val movieSeatMap: MovieSeatMapData? = null,
    val trains: List<TrainCardItem> = emptyList(),
    val buses: List<BusCardItem> = emptyList(),
    val busSeatMap: BusSeatMapData? = null,
    val priceComparison: PriceComparisonData? = null,
    val restaurants: List<RestaurantCardItem> = emptyList(),
    val bookingSummary: BookingSummaryData? = null,
    val providerAction: ProviderActionLink? = null,
    val cartSummary: CartSummaryData? = null,
    val reviews: ProductReviewsData? = null,
    val bookings: BookingsData? = null
) {
    val hasAnyVisualContent: Boolean
        get() = movies.isNotEmpty() ||
            theatres.isNotEmpty() ||
            showtimes.isNotEmpty() ||
            movieSeatMap != null ||
            trains.isNotEmpty() ||
            buses.isNotEmpty() ||
            busSeatMap != null ||
            priceComparison != null ||
            restaurants.isNotEmpty() ||
            bookingSummary != null ||
            providerAction != null ||
            cartSummary != null ||
            reviews != null ||
            bookings != null
}

private fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val v = optString(key, "").trim()
    return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
}

private fun JSONObject.optDoubleOrNull(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    val num = optDouble(key, Double.NaN)
    return if (num.isNaN() || num.isInfinite()) null else num
}

private fun JSONObject.optIntOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val num = optDouble(key, Double.NaN)
    return if (num.isNaN() || num.isInfinite()) null else num.toInt()
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        val raw = optString(i, "").trim()
        if (raw.isNotEmpty() && !raw.equals("null", ignoreCase = true)) {
            out.add(raw)
        }
    }
    return out
}

fun parseRichAssistantPayload(json: JSONObject?): RichAssistantPayload? {
    if (json == null || json.length() == 0) return null

    val movies = parseMovies(json.optJSONArray("movies"))
    val theatres = parseTheatres(json.optJSONArray("theatres"))
    val showtimes = parseShowtimes(json.optJSONArray("showtimes"))
    val movieSeatMap = parseMovieSeatMap(json.optJSONObject("movieSeatMap"))
    val trains = parseTrains(json.optJSONArray("trains"))
    val buses = parseBuses(json.optJSONArray("buses"))
    val busSeatMap = parseBusSeatMap(json.optJSONObject("busSeatMap"))
    val priceComparison = parsePriceComparison(json.optJSONObject("priceComparison"))
    val restaurants = parseRestaurants(json.optJSONArray("restaurants"))
    val bookingSummary = parseBookingSummary(json.optJSONObject("bookingSummary"))
    val providerAction = parseProviderAction(json.optJSONObject("providerAction"))
    val cartSummary = parseCartSummary(json.optJSONObject("cartSummary"))
    val reviews = parseProductReviews(json.optJSONObject("reviews"))
    val bookings = parseBookings(json.optJSONObject("bookings"))

    val payload = RichAssistantPayload(
        bookingState = AssistedBookingState.fromRaw(json.optStringOrNull("bookingState")),
        verificationStatus = json.optStringOrNull("verificationStatus")
            ?.let { VerificationBadgeStatus.fromRaw(it) },
        lastCheckedAt = json.optStringOrNull("lastCheckedAt"),
        movies = movies,
        theatres = theatres,
        showtimes = showtimes,
        movieSeatMap = movieSeatMap,
        trains = trains,
        buses = buses,
        busSeatMap = busSeatMap,
        priceComparison = priceComparison,
        restaurants = restaurants,
        bookingSummary = bookingSummary,
        providerAction = providerAction,
        cartSummary = cartSummary,
        reviews = reviews,
        bookings = bookings
    )

    return if (payload.hasAnyVisualContent || payload.bookingState != null) payload else null
}

private fun parseBookings(obj: JSONObject?): BookingsData? {
    if (obj == null) return null
    val arr = obj.optJSONArray("items") ?: return null
    val items = ArrayList<BookingListItem>()
    for (i in 0 until arr.length()) {
        val itemObj = arr.optJSONObject(i) ?: continue
        items.add(
            BookingListItem(
                ref = itemObj.optStringOrNull("ref"),
                title = itemObj.optStringOrNull("title"),
                status = itemObj.optStringOrNull("status"),
                cancelAvailable = itemObj.optBoolean("cancelAvailable", false)
            )
        )
    }
    if (items.isEmpty()) return null
    return BookingsData(
        platform = obj.optStringOrNull("platform"),
        ordersUrl = obj.optStringOrNull("ordersUrl"),
        items = items
    )
}

private fun parseProductReviews(obj: JSONObject?): ProductReviewsData? {
    if (obj == null) return null
    fun parseList(key: String): List<ProductReviewItem> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<ProductReviewItem>()
        for (i in 0 until arr.length()) {
            val itemObj = arr.optJSONObject(i) ?: continue
            val text = itemObj.optStringOrNull("text") ?: continue
            out.add(
                ProductReviewItem(
                    rating = itemObj.optDoubleOrNull("rating"),
                    title = itemObj.optStringOrNull("title"),
                    text = text
                )
            )
        }
        return out
    }
    val positives = parseList("positives")
    val negatives = parseList("negatives")
    if (positives.isEmpty() && negatives.isEmpty()) return null
    return ProductReviewsData(
        platform = obj.optStringOrNull("platform"),
        url = obj.optStringOrNull("url"),
        positives = positives,
        negatives = negatives
    )
}

private fun parseCartSummary(obj: JSONObject?): CartSummaryData? {
    if (obj == null) return null
    val arr = obj.optJSONArray("items") ?: return null
    val items = ArrayList<CartSummaryItem>()
    for (i in 0 until arr.length()) {
        val itemObj = arr.optJSONObject(i) ?: continue
        val name = itemObj.optStringOrNull("name") ?: continue
        items.add(
            CartSummaryItem(
                name = name,
                price = itemObj.optDoubleOrNull("price"),
                platform = itemObj.optStringOrNull("platform"),
                mrp = itemObj.optDoubleOrNull("mrp"),
                discount = itemObj.optStringOrNull("discount"),
                discountPercent = itemObj.optIntOrNull("discountPercent"),
                quantity = itemObj.optStringOrNull("quantity"),
                imageUrl = itemObj.optStringOrNull("imageUrl"),
                productUrl = itemObj.optStringOrNull("productUrl")
            )
        )
    }
    if (items.isEmpty()) return null
    return CartSummaryData(
        items = items,
        totalText = obj.optStringOrNull("totalText"),
        cartUrl = obj.optStringOrNull("cartUrl"),
        purchaseId = obj.optStringOrNull("purchaseId"),
        provider = obj.optStringOrNull("provider")
    )
}

private fun parseMovies(arr: JSONArray?): List<MovieCardItem> {
    if (arr == null) return emptyList()
    val list = ArrayList<MovieCardItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val title = obj.optStringOrNull("title") ?: continue
        list.add(
            MovieCardItem(
                movieId = obj.optStringOrNull("movieId") ?: "movie-${i + 1}",
                title = title,
                language = obj.optStringOrNull("language"),
                format = obj.optStringOrNull("format"),
                ageRating = obj.optStringOrNull("ageRating"),
                duration = obj.optStringOrNull("duration"),
                city = obj.optStringOrNull("city"),
                theatreChain = obj.optStringOrNull("theatreChain"),
                showDate = obj.optStringOrNull("showDate"),
                snippet = obj.optStringOrNull("snippet"),
                bookingUrl = obj.optStringOrNull("bookingUrl"),
                verificationStatus = VerificationBadgeStatus.fromRaw(obj.optStringOrNull("verificationStatus"))
            )
        )
    }
    return list
}

private fun parseTheatres(arr: JSONArray?): List<TheatreCardItem> {
    if (arr == null) return emptyList()
    val list = ArrayList<TheatreCardItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val name = obj.optStringOrNull("name") ?: continue
        list.add(
            TheatreCardItem(
                theatreId = obj.optStringOrNull("theatreId") ?: "theatre-${i + 1}",
                name = name,
                chain = obj.optStringOrNull("chain"),
                city = obj.optStringOrNull("city"),
                locality = obj.optStringOrNull("locality"),
                address = obj.optStringOrNull("address"),
                movieName = obj.optStringOrNull("movieName"),
                showtimes = obj.optJSONArray("showtimes").toStringList(),
                bookingUrl = obj.optStringOrNull("bookingUrl"),
                verificationStatus = VerificationBadgeStatus.fromRaw(obj.optStringOrNull("verificationStatus"))
            )
        )
    }
    return list
}

private fun parseShowtimes(arr: JSONArray?): List<ShowtimeItem> {
    if (arr == null) return emptyList()
    val list = ArrayList<ShowtimeItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val showtime = obj.optStringOrNull("showtime") ?: continue
        list.add(
            ShowtimeItem(
                showId = obj.optStringOrNull("showId") ?: "show-${i + 1}",
                showtime = showtime,
                language = obj.optStringOrNull("language"),
                format = obj.optStringOrNull("format"),
                categories = obj.optJSONArray("categories").toStringList(),
                startingPrice = obj.optDoubleOrNull("startingPrice"),
                availabilityStatus = obj.optStringOrNull("availabilityStatus"),
                bookingUrl = obj.optStringOrNull("bookingUrl")
            )
        )
    }
    return list
}

private fun parseMovieSeatMap(obj: JSONObject?): MovieSeatMapData? {
    if (obj == null) return null
    val showId = obj.optStringOrNull("showId") ?: return null
    val adjacentArr = obj.optJSONArray("adjacentOptions")
    val adjacentOptions = if (adjacentArr != null) {
        buildList {
            for (i in 0 until adjacentArr.length()) {
                val a = adjacentArr.optJSONObject(i) ?: continue
                add(
                    AdjacentSeatOption(
                        row = a.optStringOrNull("row") ?: "",
                        category = a.optStringOrNull("category") ?: "Standard",
                        pricePerSeat = a.optDoubleOrNull("pricePerSeat"),
                        seats = a.optJSONArray("seats").toStringList()
                    )
                )
            }
        }
    } else emptyList()

    val seatsArr = obj.optJSONArray("seats")
    val seats = if (seatsArr != null) {
        buildList {
            for (i in 0 until seatsArr.length()) {
                val s = seatsArr.optJSONObject(i) ?: continue
                val seatNum = s.optStringOrNull("seatNumber") ?: continue
                add(
                    MovieSeatItem(
                        row = s.optStringOrNull("row") ?: "",
                        seatNumber = seatNum,
                        column = s.optIntOrNull("column") ?: 0,
                        category = s.optStringOrNull("category") ?: "Standard",
                        price = s.optDoubleOrNull("price"),
                        status = s.optStringOrNull("status") ?: "OCCUPIED"
                    )
                )
            }
        }
    } else emptyList()

    return MovieSeatMapData(
        showId = showId,
        movieName = obj.optStringOrNull("movieName"),
        theatreName = obj.optStringOrNull("theatreName"),
        showtime = obj.optStringOrNull("showtime"),
        seatMapSupported = obj.optBoolean("seatMapSupported", seats.isNotEmpty()),
        totalSeats = obj.optIntOrNull("totalSeats") ?: seats.size,
        availableSeatsCount = obj.optIntOrNull("availableSeatsCount") ?: seats.count { it.isAvailable },
        requestedTickets = obj.optIntOrNull("requestedTickets") ?: 2,
        reclinerAvailable = obj.optBoolean("reclinerAvailable", false),
        adjacentOptions = adjacentOptions,
        seats = seats,
        screenshotBase64 = obj.optStringOrNull("screenshotBase64"),
        screenshotMime = obj.optStringOrNull("screenshotMime"),
        bookingUrl = obj.optStringOrNull("bookingUrl")
    )
}

private fun parseTrains(arr: JSONArray?): List<TrainCardItem> {
    if (arr == null) return emptyList()
    val list = ArrayList<TrainCardItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val number = obj.optStringOrNull("trainNumber") ?: ""
        val name = obj.optStringOrNull("trainName") ?: ""
        if (number.isEmpty() && name.isEmpty()) continue
        list.add(
            TrainCardItem(
                trainNumber = number,
                trainName = name.ifEmpty { "Train $number" },
                sourceStation = obj.optStringOrNull("sourceStation"),
                destinationStation = obj.optStringOrNull("destinationStation"),
                departureTime = obj.optStringOrNull("departureTime"),
                arrivalTime = obj.optStringOrNull("arrivalTime"),
                duration = obj.optStringOrNull("duration"),
                availableClasses = obj.optJSONArray("availableClasses").toStringList(),
                fareRange = obj.optStringOrNull("fareRange"),
                availabilityStatus = obj.optStringOrNull("availabilityStatus"),
                dateReadable = obj.optStringOrNull("dateReadable"),
                bookingUrl = obj.optStringOrNull("bookingUrl"),
                verificationStatus = VerificationBadgeStatus.fromRaw(obj.optStringOrNull("verificationStatus"))
            )
        )
    }
    return list
}

private fun parseBuses(arr: JSONArray?): List<BusCardItem> {
    if (arr == null) return emptyList()
    val list = ArrayList<BusCardItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val operator = obj.optStringOrNull("operator") ?: obj.optStringOrNull("busName") ?: continue
        list.add(
            BusCardItem(
                tripId = obj.optStringOrNull("tripId") ?: "bus-${i + 1}",
                operator = operator,
                busName = obj.optStringOrNull("busName"),
                busType = obj.optStringOrNull("busType"),
                fromCity = obj.optStringOrNull("fromCity"),
                toCity = obj.optStringOrNull("toCity"),
                dateReadable = obj.optStringOrNull("dateReadable"),
                departureTime = obj.optStringOrNull("departureTime"),
                arrivalTime = obj.optStringOrNull("arrivalTime"),
                duration = obj.optStringOrNull("duration"),
                boardingPoint = obj.optStringOrNull("boardingPoint"),
                droppingPoint = obj.optStringOrNull("droppingPoint"),
                fare = obj.optDoubleOrNull("fare"),
                availableSeats = obj.optIntOrNull("availableSeats"),
                bookingUrl = obj.optStringOrNull("bookingUrl"),
                verificationStatus = VerificationBadgeStatus.fromRaw(obj.optStringOrNull("verificationStatus"))
            )
        )
    }
    return list
}

private fun parseBusSeatMap(obj: JSONObject?): BusSeatMapData? {
    if (obj == null) return null
    val tripId = obj.optStringOrNull("tripId") ?: return null
    val seatsArr = obj.optJSONArray("seats")
    val seats = if (seatsArr != null) {
        buildList {
            for (i in 0 until seatsArr.length()) {
                val s = seatsArr.optJSONObject(i) ?: continue
                val seatNum = s.optStringOrNull("seatNumber") ?: continue
                add(
                    BusSeatItem(
                        seatNumber = seatNum,
                        row = s.optIntOrNull("row") ?: 0,
                        column = s.optIntOrNull("column") ?: 0,
                        deck = s.optStringOrNull("deck") ?: "LOWER",
                        isSleeper = s.optBoolean("isSleeper", false),
                        status = s.optStringOrNull("status") ?: "OCCUPIED",
                        ladiesSeat = s.optBoolean("ladiesSeat", false),
                        fare = s.optDoubleOrNull("fare")
                    )
                )
            }
        }
    } else emptyList()

    return BusSeatMapData(
        tripId = tripId,
        seatMapSupported = obj.optBoolean("seatMapSupported", seats.isNotEmpty()),
        maxSeatsPerTicket = obj.optIntOrNull("maxSeatsPerTicket") ?: 6,
        availableSeatsCount = obj.optIntOrNull("availableSeatsCount") ?: seats.count { it.isAvailable },
        hasUpperDeck = obj.optBoolean("hasUpperDeck", seats.any { it.deck.equals("UPPER", ignoreCase = true) }),
        seats = seats,
        screenshotBase64 = obj.optStringOrNull("screenshotBase64")
    )
}

private fun parsePriceComparison(obj: JSONObject?): PriceComparisonData? {
    if (obj == null) return null
    val lowestObj = obj.optJSONObject("lowestVerifiedPrice")
    val lowest = if (lowestObj != null) {
        val platform = lowestObj.optStringOrNull("platform")
        val name = lowestObj.optStringOrNull("productName")
        if (platform != null && name != null) {
            LowestPriceHighlight(
                platform = platform,
                productName = name,
                productPrice = lowestObj.optDoubleOrNull("productPrice"),
                deliveryFee = lowestObj.optDoubleOrNull("deliveryFee"),
                totalEstimatedCost = lowestObj.optDoubleOrNull("totalEstimatedCost"),
                currency = lowestObj.optStringOrNull("currency") ?: "INR",
                verificationStatus = VerificationBadgeStatus.fromRaw(lowestObj.optStringOrNull("verificationStatus")),
                productUrl = lowestObj.optStringOrNull("productUrl")
            )
        } else null
    } else null

    val highestDiscountObj = obj.optJSONObject("highestDiscountOffer")
    val highestDiscount = if (highestDiscountObj != null) {
        val platform = highestDiscountObj.optStringOrNull("platform")
        val name = highestDiscountObj.optStringOrNull("productName")
        val pct = highestDiscountObj.optIntOrNull("discountPercent")
        if (platform != null && name != null && pct != null && pct > 0) {
            HighestDiscountHighlight(
                platform = platform,
                productName = name,
                discountPercent = pct,
                discount = highestDiscountObj.optStringOrNull("discount"),
                productPrice = highestDiscountObj.optDoubleOrNull("productPrice"),
                mrp = highestDiscountObj.optDoubleOrNull("mrp"),
                currency = highestDiscountObj.optStringOrNull("currency") ?: "INR",
                productUrl = highestDiscountObj.optStringOrNull("productUrl")
            )
        } else null
    } else null

    val historyObj = obj.optJSONObject("priceHistory")
    val priceHistory = if (historyObj != null) {
        val ptsArr = historyObj.optJSONArray("points")
        val points = if (ptsArr != null) {
            buildList {
                for (i in 0 until ptsArr.length()) {
                    val pObj = ptsArr.optJSONObject(i) ?: continue
                    val ts = pObj.optStringOrNull("timestamp") ?: continue
                    val price = pObj.optDoubleOrNull("price") ?: continue
                    add(
                        PriceHistoryPoint(
                            timestamp = ts,
                            price = price,
                            platform = pObj.optStringOrNull("platform"),
                            currency = pObj.optStringOrNull("currency") ?: "INR"
                        )
                    )
                }
            }
        } else emptyList()

        PriceHistoryData(
            hasHistory = historyObj.optBoolean("hasHistory", false),
            previousPrice = historyObj.optDoubleOrNull("previousPrice"),
            currentPrice = historyObj.optDoubleOrNull("currentPrice"),
            priceDifference = historyObj.optDoubleOrNull("priceDifference"),
            percentageChange = historyObj.optDoubleOrNull("percentageChange"),
            currency = historyObj.optStringOrNull("currency") ?: "INR",
            points = points,
            note = historyObj.optStringOrNull("note")
        )
    } else null

    val itemsArr = obj.optJSONArray("items")
    val items = if (itemsArr != null) {
        buildList {
            for (i in 0 until itemsArr.length()) {
                val itObj = itemsArr.optJSONObject(i) ?: continue
                val platform = itObj.optStringOrNull("platform") ?: continue
                val name = itObj.optStringOrNull("productName") ?: continue
                add(
                    PriceComparisonItem(
                        platform = platform,
                        productName = name,
                        quantity = itObj.optStringOrNull("quantity"),
                        variant = itObj.optStringOrNull("variant"),
                        productPrice = itObj.optDoubleOrNull("productPrice"),
                        mrp = itObj.optDoubleOrNull("mrp"),
                        discount = itObj.optStringOrNull("discount"),
                        discountPercent = itObj.optIntOrNull("discountPercent"),
                        deliveryFee = itObj.optDoubleOrNull("deliveryFee"),
                        taxes = itObj.optDoubleOrNull("taxes"),
                        totalEstimatedCost = itObj.optDoubleOrNull("totalEstimatedCost"),
                        priceDifferenceFromLowest = itObj.optDoubleOrNull("priceDifferenceFromLowest"),
                        currency = itObj.optStringOrNull("currency") ?: "INR",
                        availability = itObj.optStringOrNull("availability"),
                        inStock = itObj.optBoolean("inStock", false),
                        rating = itObj.optDoubleOrNull("rating"),
                        reviewCount = itObj.optIntOrNull("reviewCount"),
                        merchant = itObj.optStringOrNull("merchant"),
                        deliveryEstimate = itObj.optStringOrNull("deliveryEstimate"),
                        productUrl = itObj.optStringOrNull("productUrl"),
                        imageUrl = itObj.optStringOrNull("imageUrl"),
                        urlConfidence = itObj.optStringOrNull("urlConfidence"),
                        verificationStatus = VerificationBadgeStatus.fromRaw(itObj.optStringOrNull("verificationStatus"))
                    )
                )
            }
        }
    } else emptyList()

    if (items.isEmpty() && lowest == null && priceHistory == null) return null

    return PriceComparisonData(
        ok = obj.optBoolean("ok", true),
        domain = obj.optStringOrNull("domain") ?: "shopping",
        query = obj.optStringOrNull("query") ?: "",
        location = obj.optStringOrNull("location"),
        lastCheckedAt = obj.optStringOrNull("lastCheckedAt"),
        lastCheckedLabel = obj.optStringOrNull("lastCheckedLabel"),
        lowestVerifiedPrice = lowest,
        highestDiscountOffer = highestDiscount,
        priceHistory = priceHistory,
        items = items,
        unavailablePlatforms = obj.optJSONArray("unavailablePlatforms").toStringList()
    )
}

private fun parseRestaurants(arr: JSONArray?): List<RestaurantCardItem> {
    if (arr == null) return emptyList()
    val list = ArrayList<RestaurantCardItem>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val name = obj.optStringOrNull("name") ?: continue
        list.add(
            RestaurantCardItem(
                restaurantId = obj.optStringOrNull("restaurantId") ?: "rest-${i + 1}",
                name = name,
                locality = obj.optStringOrNull("locality"),
                cuisines = obj.optStringOrNull("cuisines"),
                rating = obj.optDoubleOrNull("rating"),
                matchingDish = obj.optStringOrNull("matchingDish"),
                dishPrice = obj.optDoubleOrNull("dishPrice"),
                deliveryCharge = obj.optDoubleOrNull("deliveryCharge"),
                deliveryEta = obj.optStringOrNull("deliveryEta"),
                availability = obj.optStringOrNull("availability"),
                zomatoUrl = obj.optStringOrNull("zomatoUrl"),
                verificationStatus = VerificationBadgeStatus.fromRaw(obj.optStringOrNull("verificationStatus"))
            )
        )
    }
    return list
}

private fun parseBookingSummary(obj: JSONObject?): BookingSummaryData? {
    if (obj == null) return null
    val serviceType = obj.optStringOrNull("serviceType") ?: return null
    val provider = obj.optStringOrNull("provider") ?: return null
    return BookingSummaryData(
        serviceType = serviceType,
        provider = provider,
        movieName = obj.optStringOrNull("movieName"),
        city = obj.optStringOrNull("city"),
        theatreName = obj.optStringOrNull("theatreName"),
        operator = obj.optStringOrNull("operator"),
        busType = obj.optStringOrNull("busType"),
        trainNumber = obj.optStringOrNull("trainNumber"),
        trainName = obj.optStringOrNull("trainName"),
        source = obj.optStringOrNull("source"),
        destination = obj.optStringOrNull("destination"),
        fromCity = obj.optStringOrNull("fromCity"),
        toCity = obj.optStringOrNull("toCity"),
        date = obj.optStringOrNull("date"),
        showtime = obj.optStringOrNull("showtime"),
        departureTime = obj.optStringOrNull("departureTime"),
        travelClass = obj.optStringOrNull("travelClass"),
        tickets = obj.optIntOrNull("tickets"),
        passengers = obj.optIntOrNull("passengers"),
        seats = obj.optJSONArray("seats").toStringList(),
        seatCategory = obj.optStringOrNull("seatCategory"),
        ticketPrice = obj.optDoubleOrNull("ticketPrice"),
        fees = obj.optDoubleOrNull("fees"),
        taxes = obj.optDoubleOrNull("taxes"),
        totalAmount = obj.optDoubleOrNull("totalAmount"),
        currency = obj.optStringOrNull("currency") ?: "INR",
        verificationStatus = VerificationBadgeStatus.fromRaw(obj.optStringOrNull("verificationStatus")),
        bookingUrl = obj.optStringOrNull("bookingUrl"),
        bookingState = AssistedBookingState.fromRaw(obj.optStringOrNull("bookingState")),
        confirmationPrompt = obj.optStringOrNull("confirmationPrompt")
    )
}

private fun parseProviderAction(obj: JSONObject?): ProviderActionLink? {
    if (obj == null) return null
    val url = obj.optStringOrNull("url") ?: return null
    val label = obj.optStringOrNull("label") ?: "Open Official Provider"
    val provider = obj.optStringOrNull("provider") ?: "Provider"
    return ProviderActionLink(
        label = label,
        url = url,
        provider = provider,
        autoOpen = obj.optBoolean("autoOpen", false),
        packageName = obj.optStringOrNull("packageName")
    )
}
