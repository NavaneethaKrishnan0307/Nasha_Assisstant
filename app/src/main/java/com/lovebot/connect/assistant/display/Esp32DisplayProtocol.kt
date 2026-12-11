package com.lovebot.connect.assistant.display

import com.lovebot.connect.RobotExpression
import com.lovebot.connect.assistant.model.RichAssistantPayload
import org.json.JSONArray
import org.json.JSONObject

/**
 * Standard display protocol for the physical LoveBot ESP32-S3 robot.
 * Mirrors the Worker builder (cloudflare-worker/src/services/esp32Protocol.js)
 * so Android-local, Worker-direct and relay-forwarded messages are identical:
 *
 * { "type": "product_results", "status": "success", "title": "...",
 *   "requestId": "...", "results": [{name, price, platform, availability, detail}],
 *   "pagination": {...}, "speech": "...", "expression": "happy" }
 *
 * Only display-required fields are included — never URLs with tokens,
 * cookies, credentials or session data (those stay on the phone/PC).
 */
object Esp32DisplayProtocol {
    const val PAGE_SIZE = 4
    const val MAX_RESULTS = 12

    private data class DisplayResult(
        val name: String,
        val price: String? = null,
        val platform: String? = null,
        val availability: String? = null,
        val detail: String? = null
    )

    fun robotExpressionName(expression: RobotExpression): String = when (expression) {
        RobotExpression.IDLE -> "idle"
        RobotExpression.LISTENING -> "listening"
        RobotExpression.THINKING -> "thinking"
        RobotExpression.HAPPY -> "happy"
        RobotExpression.SPEAKING -> "speaking"
        RobotExpression.SLEEPING -> "idle"
    }

    fun formatPrice(value: Double?): String? {
        if (value == null || value <= 0.0 || !value.isFinite()) return null
        return if (value % 1.0 == 0.0) "₹${value.toLong()}" else "₹%.2f".format(value)
    }

    private fun clean(value: String?, maxChars: Int): String? {
        val text = value?.replace(Regex("[\\u0000-\\u001f\\u007f]+"), " ")?.replace(Regex("\\s+"), " ")?.trim()
        if (text.isNullOrEmpty()) return null
        return if (text.length > maxChars) text.take(maxChars - 1) + "…" else text
    }

    private fun detailOf(vararg parts: String?): String? =
        parts.mapNotNull { clean(it, 80) }.joinToString(" • ").ifEmpty { null }

    fun build(
        payload: RichAssistantPayload?,
        speech: String,
        expression: RobotExpression,
        requestId: String
    ): JSONObject {
        val expressionName = robotExpressionName(expression)
        val mapped = mapPayload(payload, speech, expressionName, requestId)
        if (mapped != null) return mapped
        return buildMessage(
            type = "general",
            title = "LoveBot",
            results = emptyList(),
            speech = speech,
            expression = expressionName,
            requestId = requestId,
            present = true
        )
    }

    fun buildLoading(requestId: String): JSONObject = buildMessage(
        type = "general",
        title = "LoveBot",
        results = emptyList(),
        speech = "",
        expression = "thinking",
        requestId = requestId,
        status = "loading",
        present = true
    )

    fun buildError(requestId: String, speech: String): JSONObject {
        val json = buildMessage(
            type = "error",
            title = "Error",
            results = emptyList(),
            speech = speech.ifBlank { "Something went wrong" },
            expression = "sad",
            requestId = requestId,
            status = "error",
            present = true
        )
        json.put("error", clean(speech, 120) ?: "error")
        return json
    }

    private fun mapPayload(
        payload: RichAssistantPayload?,
        speech: String,
        expressionName: String,
        requestId: String
    ): JSONObject? {
        if (payload == null) return null

        payload.busSeatMap?.let { seatMap ->
            val available = seatMap.seats.filter { it.isAvailable }
            if (available.isNotEmpty()) {
                return buildMessage(
                    type = "seat_layout",
                    title = "Select Seats",
                    results = available.map { s ->
                        DisplayResult(
                            name = "Seat ${s.seatNumber}",
                            price = formatPrice(s.fare),
                            platform = "redBus",
                            availability = if (s.ladiesSeat) "Ladies" else "Available",
                            detail = detailOf(
                                if (s.deck.equals("UPPER", ignoreCase = true)) "Upper deck" else "Lower deck",
                                if (s.isSleeper) "Sleeper" else "Seater"
                            )
                        )
                    },
                    speech = speech,
                    expression = "happy",
                    requestId = requestId,
                    present = true
                )
            }
        }

        payload.bookings?.let { bookings ->
            if (bookings.items.isNotEmpty()) {
                return buildMessage(
                    type = "bookings",
                    title = listOfNotNull("Bookings", bookings.platform).joinToString(" • "),
                    results = bookings.items.map { item ->
                        DisplayResult(
                            name = item.title ?: item.ref ?: "Booking",
                            price = null,
                            platform = bookings.platform,
                            availability = item.status,
                            detail = item.ref
                        )
                    },
                    speech = speech,
                    expression = "happy",
                    requestId = requestId,
                    present = true
                )
            }
        }

        payload.movieSeatMap?.let { seatMap ->
            val available = seatMap.seats.filter { it.isAvailable }
            if (available.isNotEmpty()) {
                return buildMessage(
                    type = "seat_layout",
                    title = listOfNotNull("Seats", seatMap.movieName).joinToString(" • "),
                    results = available.map { s ->
                        DisplayResult(
                            name = "Seat ${s.seatNumber}",
                            price = formatPrice(s.price),
                            platform = seatMap.theatreName ?: "District",
                            availability = s.category,
                            detail = detailOf(seatMap.showtime, s.category)
                        )
                    },
                    speech = speech,
                    expression = "happy",
                    requestId = requestId,
                    present = true
                )
            }
        }

        payload.reviews?.let { reviews ->
            val all = reviews.positives.map { it to "Positive" } + reviews.negatives.map { it to "Negative" }
            if (all.isNotEmpty()) {
                return buildMessage(
                    type = "product_reviews",
                    title = listOfNotNull("Reviews", reviews.platform).joinToString(" • "),
                    results = all.map { (review, label) ->
                        DisplayResult(
                            name = review.title ?: review.text.take(48),
                            price = null,
                            platform = reviews.platform,
                            availability = listOfNotNull(review.rating?.let { "★$it" }, label).joinToString(" "),
                            detail = review.text
                        )
                    },
                    speech = speech,
                    expression = "happy",
                    requestId = requestId,
                    present = true
                )
            }
        }

        payload.cartSummary?.let { cart ->
            if (cart.items.isNotEmpty()) {
                return buildMessage(
                    type = "cart_summary",
                    title = "Cart Summary",
                    results = cart.items.map { item ->
                        DisplayResult(
                            name = item.name,
                            price = formatPrice(item.price),
                            platform = item.platform,
                            availability = cart.totalText,
                            detail = cart.totalText
                        )
                    },
                    speech = speech,
                    expression = "happy",
                    requestId = requestId,
                    present = true
                )
            }
        }

        payload.priceComparison?.let { comparison ->
            if (comparison.items.isNotEmpty()) {
                val quickCommerce = comparison.domain == "quick_commerce"
                return buildMessage(
                    type = if (quickCommerce) "product_results" else "shopping_results",
                    title = if (quickCommerce) "Grocery Prices" else "Shopping Results",
                    results = comparison.items.map { item ->
                        DisplayResult(
                            name = item.productName,
                            price = formatPrice(item.productPrice),
                            platform = item.platform,
                            availability = item.availability,
                            detail = detailOf(item.quantity, item.variant, item.deliveryEstimate)
                        )
                    },
                    speech = speech,
                    expression = expressionName,
                    requestId = requestId,
                    present = true
                )
            }
        }

        if (payload.restaurants.isNotEmpty()) {
            return buildMessage(
                type = "food_results",
                title = "Food Options",
                results = payload.restaurants.map { r ->
                    DisplayResult(
                        name = r.name,
                        price = formatPrice(r.dishPrice),
                        platform = "Zomato",
                        availability = r.rating?.let { "★$it" } ?: r.availability,
                        detail = detailOf(r.cuisines, r.locality, r.matchingDish)
                    )
                },
                speech = speech,
                expression = expressionName,
                requestId = requestId,
                present = true
            )
        }

        if (payload.theatres.isNotEmpty()) {
            val showtimesByTheatre = payload.showtimes.groupBy { it.showId }
            return buildMessage(
                type = "movie_results",
                title = "Theatres & Shows",
                results = payload.theatres.map { t ->
                    val times = t.showtimes.filter { it.isNotBlank() }
                    DisplayResult(
                        name = t.name,
                        price = null,
                        platform = t.chain ?: "Cinema",
                        availability = times.take(4).joinToString(", ").ifEmpty { null },
                        detail = detailOf(t.locality ?: t.city, t.movieName)
                    )
                },
                speech = speech,
                expression = expressionName,
                requestId = requestId,
                present = true
            )
        }

        if (payload.movies.isNotEmpty()) {
            return buildMessage(
                type = "movie_results",
                title = "Movies",
                results = payload.movies.map { m ->
                    DisplayResult(
                        name = m.title,
                        price = null,
                        platform = m.theatreChain ?: "Cinema",
                        availability = m.showDate,
                        detail = detailOf(m.language, m.format, m.ageRating)
                    )
                },
                speech = speech,
                expression = expressionName,
                requestId = requestId,
                present = true
            )
        }

        if (payload.trains.isNotEmpty()) {
            return buildMessage(
                type = "train_results",
                title = "Trains",
                results = payload.trains.map { t ->
                    DisplayResult(
                        name = detailOf(t.trainNumber, t.trainName) ?: t.trainName,
                        price = t.fareRange?.let { if (it.startsWith("₹")) it else "₹$it" },
                        platform = "IRCTC",
                        availability = t.availabilityStatus,
                        detail = detailOf(
                            if (t.departureTime != null && t.arrivalTime != null) {
                                "${t.departureTime} → ${t.arrivalTime}"
                            } else {
                                t.departureTime
                            },
                            t.availableClasses.takeIf { it.isNotEmpty() }?.joinToString("/"),
                            t.duration
                        )
                    )
                },
                speech = speech,
                expression = expressionName,
                requestId = requestId,
                present = true
            )
        }

        if (payload.buses.isNotEmpty()) {
            return buildMessage(
                type = "bus_results",
                title = "Buses",
                results = payload.buses.map { b ->
                    DisplayResult(
                        name = detailOf(b.operator, b.busType) ?: b.operator,
                        price = formatPrice(b.fare),
                        platform = "redBus",
                        availability = b.availableSeats?.let { "$it seats" },
                        detail = detailOf(
                            if (b.departureTime != null && b.arrivalTime != null) {
                                "${b.departureTime} → ${b.arrivalTime}"
                            } else {
                                b.departureTime
                            },
                            b.duration,
                            b.boardingPoint?.takeIf { it != b.fromCity }?.let { "Board: $it" }
                        )
                    )
                },
                speech = speech,
                expression = expressionName,
                requestId = requestId,
                present = true
            )
        }

        payload.bookingSummary?.let { b ->
            return buildMessage(
                type = "booking_confirmation",
                title = "Booking",
                results = listOf(
                    DisplayResult(
                        name = detailOf(b.movieName ?: b.trainName ?: b.operator) ?: "Booking",
                        price = formatPrice(b.totalAmount ?: b.ticketPrice),
                        platform = b.provider,
                        availability = b.bookingState?.name,
                        detail = detailOf(b.date, b.showtime ?: b.departureTime, b.seats.takeIf { it.isNotEmpty() }?.joinToString(","))
                    )
                ),
                speech = speech,
                expression = "happy",
                requestId = requestId,
                present = true
            )
        }

        return null
    }

    private fun buildMessage(
        type: String,
        title: String,
        results: List<DisplayResult>,
        speech: String,
        expression: String,
        requestId: String,
        status: String? = null,
        present: Boolean = false
    ): JSONObject {
        val cleaned = results
            .mapNotNull { raw ->
                val name = clean(raw.name, 64) ?: return@mapNotNull null
                DisplayResult(
                    name = name,
                    price = raw.price?.let { clean(it, 20) },
                    platform = clean(raw.platform, 32),
                    availability = clean(raw.availability, 40),
                    detail = clean(raw.detail, 80)
                )
            }
            .take(MAX_RESULTS)
        val totalPages = maxOf(1, (cleaned.size + PAGE_SIZE - 1) / PAGE_SIZE)
        val resolvedStatus = status ?: if (cleaned.isEmpty() && type != "general") "empty" else "success"
        val json = JSONObject()
        json.put("type", type)
        json.put("status", resolvedStatus)
        json.put("title", clean(title, 48) ?: "LoveBot")
        json.put("requestId", clean(requestId, 40) ?: "")
        val array = JSONArray()
        // Send up to MAX_RESULTS; firmware paginates 4-per-screen locally.
        cleaned.forEach { r ->
            val obj = JSONObject()
            obj.put("name", r.name)
            r.price?.let { obj.put("price", it) }
            r.platform?.let { obj.put("platform", it) }
            r.availability?.let { obj.put("availability", it) }
            r.detail?.let { obj.put("detail", it) }
            array.put(obj)
        }
        json.put("results", array)
        if (totalPages > 1) {
            val pagination = JSONObject()
            pagination.put("page", 0)
            pagination.put("totalPages", totalPages)
            pagination.put("hasMore", true)
            pagination.put("nextPage", 1)
            pagination.put("totalResults", cleaned.size)
            json.put("pagination", pagination)
        }
        json.put("speech", clean(speech, 240) ?: "")
        json.put("expression", clean(expression, 16) ?: "idle")
        return json
    }
}
