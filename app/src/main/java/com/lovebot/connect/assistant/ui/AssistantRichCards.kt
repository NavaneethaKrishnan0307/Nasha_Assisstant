package com.lovebot.connect.assistant.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.TrendingDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.DirectionsBus
import androidx.compose.material.icons.filled.DirectionsTransit
import androidx.compose.material.icons.filled.EventSeat
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocalGroceryStore
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lovebot.connect.assistant.model.AssistedBookingState
import com.lovebot.connect.assistant.model.BookingSummaryData
import com.lovebot.connect.assistant.model.BusCardItem
import com.lovebot.connect.assistant.model.BusSeatMapData
import com.lovebot.connect.assistant.model.MovieCardItem
import com.lovebot.connect.assistant.model.MovieSeatMapData
import com.lovebot.connect.assistant.model.PriceComparisonData
import com.lovebot.connect.assistant.model.PriceComparisonItem
import com.lovebot.connect.assistant.model.PriceHistoryData
import com.lovebot.connect.assistant.model.ProviderActionLink
import com.lovebot.connect.assistant.model.RestaurantCardItem
import com.lovebot.connect.assistant.model.RichAssistantPayload
import com.lovebot.connect.assistant.model.ShowtimeItem
import com.lovebot.connect.assistant.model.TheatreCardItem
import com.lovebot.connect.assistant.model.TrainCardItem
import com.lovebot.connect.assistant.model.VerificationBadgeStatus
import java.util.Locale

@Composable
fun AssistantRichPayloadView(
    payload: RichAssistantPayload,
    isDarkMode: Boolean,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    borderColor: Color,
    isSendingRequest: Boolean,
    onSendPrompt: (String) -> Unit,
    onOpenProviderUrl: (ProviderActionLink) -> Unit
) {
    val accentBg = if (isDarkMode) Color(0xFF352A48) else Color(0xFFE9DDFF)
    val mutedText = textColor.copy(alpha = 0.72f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        payload.cartSummary?.let { cart ->
            CartSummaryCard(
                cart = cart,
                surfaceColor = surfaceColor,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                onOpenCart = {
                    cart.cartUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        onOpenProviderUrl(ProviderActionLink("Review Cart", url, "Cart"))
                    }
                },
                onConfirm = { onSendPrompt("Yes") }
            )
        }

        payload.bookings?.let { bookings ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = surfaceColor,
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(
                        text = listOfNotNull("My Bookings", bookings.platform).joinToString(" • "),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryColor
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    bookings.items.forEach { item ->
                        Text(
                            text = item.title ?: item.ref ?: "Booking",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        val meta = listOfNotNull(
                            item.ref?.let { "Ref: $it" },
                            item.status,
                            if (item.cancelAvailable) "Cancellable" else null
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(text = meta, fontSize = 11.sp, color = mutedText)
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    bookings.ordersUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        Text(
                            text = "Open bookings page",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = primaryColor,
                            modifier = Modifier.clickable {
                                onOpenProviderUrl(ProviderActionLink("Open Bookings", url, bookings.platform ?: "Provider"))
                            }
                        )
                    }
                }
            }
        }

        payload.reviews?.let { reviews ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = surfaceColor,
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(
                        text = listOfNotNull("Reviews", reviews.platform).joinToString(" • "),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryColor
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    reviews.positives.forEach { review ->
                        Text(
                            text = "★ Positive${review.rating?.let { " $it" } ?: ""}${review.title?.let { ": $it" } ?: ""}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        Text(
                            text = review.text,
                            fontSize = 12.sp,
                            color = mutedText,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    reviews.negatives.forEach { review ->
                        Text(
                            text = "★ Negative${review.rating?.let { " $it" } ?: ""}${review.title?.let { ": $it" } ?: ""}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        Text(
                            text = review.text,
                            fontSize = 12.sp,
                            color = mutedText,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                }
            }
        }

        if (payload.movies.isNotEmpty()) {
            MovieResultsCard(
                movies = payload.movies,
                verificationStatus = payload.verificationStatus,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onSelectMovie = { movie ->
                    onSendPrompt("Select movie \"${movie.title}\"")
                },
                onOpenUrl = { url, title ->
                    onOpenProviderUrl(ProviderActionLink("Open $title", url, "Movie Provider"))
                }
            )
        }

        if (payload.theatres.isNotEmpty()) {
            TheatreResultsCard(
                theatres = payload.theatres,
                verificationStatus = payload.verificationStatus,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onSelectTheatre = { theatre ->
                    onSendPrompt("Select theatre \"${theatre.name}\"")
                },
                onOpenUrl = { url, name ->
                    onOpenProviderUrl(ProviderActionLink("Open $name", url, "Movie Provider"))
                }
            )
        }

        if (payload.showtimes.isNotEmpty()) {
            ShowtimesCard(
                showtimes = payload.showtimes,
                verificationStatus = payload.verificationStatus,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onSelectShowtime = { show ->
                    onSendPrompt("Check seats for show ${show.showId} at ${show.showtime}")
                }
            )
        }

        payload.movieSeatMap?.let { seatMap ->
            MovieSeatMapCard(
                seatMap = seatMap,
                verificationStatus = payload.verificationStatus ?: VerificationBadgeStatus.LIVE_VERIFIED,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onValidateSeats = { selected ->
                    onSendPrompt("Validate seats ${selected.joinToString(", ")} for show ${seatMap.showId}")
                },
                onOpenOfficial = { url ->
                    onOpenProviderUrl(
                        ProviderActionLink("Select Seats on Official Booking Page", url, "BookMyShow / PVR")
                    )
                }
            )
        }

        if (payload.trains.isNotEmpty()) {
            val isSuburbanSchedule = payload.trains.any {
                it.bookingUrl?.contains("sr.indianrailways.gov.in", ignoreCase = true) == true
            }
            TrainResultsCard(
                trains = payload.trains,
                verificationStatus = payload.verificationStatus,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onSelectTrain = { train ->
                    if (isSuburbanSchedule) {
                        onSendPrompt("Show the complete route of train number ${train.trainNumber}")
                    } else {
                        onSendPrompt("Check booking details for train ${train.trainNumber} ${train.trainName}")
                    }
                },
                onOpenUrl = { url ->
                    if (isSuburbanSchedule || url.contains("sr.indianrailways.gov.in", ignoreCase = true)) {
                        onOpenProviderUrl(ProviderActionLink("Southern Railway Timetable", url, "Southern Railway"))
                    } else {
                        onOpenProviderUrl(ProviderActionLink("Open Official IRCTC", url, "IRCTC"))
                    }
                }
            )
        }

        if (payload.buses.isNotEmpty()) {
            BusResultsCard(
                buses = payload.buses,
                verificationStatus = payload.verificationStatus,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onSelectBus = { bus ->
                    onSendPrompt("Check seats for bus trip ${bus.tripId} (${bus.operator})")
                },
                onOpenUrl = { url ->
                    onOpenProviderUrl(ProviderActionLink("Open on redBus", url, "redBus"))
                }
            )
        }

        payload.busSeatMap?.let { busMap ->
            BusSeatLayoutCard(
                seatMap = busMap,
                verificationStatus = payload.verificationStatus ?: VerificationBadgeStatus.LIVE_VERIFIED,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onContinueSeats = { selected ->
                    onSendPrompt("Get bus booking summary for trip ${busMap.tripId} with seats ${selected.joinToString(", ")}")
                }
            )
        }

        payload.priceComparison?.let { comparison ->
            PriceComparisonTableCard(
                comparison = comparison,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                onOpenUrl = { url, platform ->
                    onOpenProviderUrl(ProviderActionLink("Open $platform", url, platform))
                },
                onOrderItem = { item ->
                    onSendPrompt(buildOrderPrompt(item))
                }
            )
        }

        if (payload.restaurants.isNotEmpty()) {
            ZomatoRestaurantsCard(
                restaurants = payload.restaurants,
                verificationStatus = payload.verificationStatus,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                onOpenRestaurant = { rest ->
                    val url = rest.zomatoUrl ?: "https://www.zomato.com/"
                    onOpenProviderUrl(ProviderActionLink("Open ${rest.name} on Zomato", url, "Zomato"))
                }
            )
        }

        payload.bookingSummary?.let { summary ->
            BookingConfirmationSummaryCard(
                summary = summary,
                lastCheckedAt = payload.lastCheckedAt,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                accentBg = accentBg,
                primaryColor = primaryColor,
                textColor = textColor,
                mutedText = mutedText,
                borderColor = borderColor,
                enabled = !isSendingRequest,
                onContinueOfficial = {
                    val url = summary.bookingUrl
                    if (!url.isNullOrBlank()) {
                        onOpenProviderUrl(
                            ProviderActionLink(
                                label = "Continue to ${summary.provider}",
                                url = url,
                                provider = summary.provider
                            )
                        )
                    } else {
                        onSendPrompt("Yes, continue to official ${summary.provider} booking page")
                    }
                },
                onCancel = {
                    onSendPrompt("Cancel this booking selection")
                }
            )
        }

        val standaloneAction = payload.providerAction
        if (standaloneAction != null && payload.bookingSummary == null) {
            ProviderActionCard(
                action = standaloneAction,
                isDarkMode = isDarkMode,
                surfaceColor = surfaceColor,
                primaryColor = primaryColor,
                textColor = textColor,
                borderColor = borderColor,
                onOpen = { onOpenProviderUrl(standaloneAction) }
            )
        }
    }
}

@Composable
private fun CardSectionHeader(
    icon: ImageVector,
    title: String,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    primaryColor: Color,
    textColor: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = primaryColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (verificationStatus != null) {
            VerificationPill(status = verificationStatus, isDarkMode = isDarkMode)
        }
    }
    if (!lastCheckedAt.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Schedule,
                contentDescription = null,
                tint = textColor.copy(alpha = 0.58f),
                modifier = Modifier.size(12.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "Checked $lastCheckedAt IST",
                fontSize = 11.sp,
                color = textColor.copy(alpha = 0.62f)
            )
        }
    }
}

@Composable
private fun VerificationPill(
    status: VerificationBadgeStatus,
    isDarkMode: Boolean
) {
    val (bg, fg) = when (status) {
        VerificationBadgeStatus.LIVE_VERIFIED ->
            if (isDarkMode) Color(0xFF1F3D2F) to Color(0xFF9DF0C1) else Color(0xFFE3F7EC) to Color(0xFF13683B)
        VerificationBadgeStatus.PROVIDER_REPORTED ->
            if (isDarkMode) Color(0xFF352A48) to Color(0xFFD8C2FF) else Color(0xFFE9DDFF) to Color(0xFF53338D)
        VerificationBadgeStatus.ESTIMATED, VerificationBadgeStatus.STALE ->
            if (isDarkMode) Color(0xFF3E301D) to Color(0xFFFFD89A) else Color(0xFFFFF4E0) to Color(0xFF8A5300)
        VerificationBadgeStatus.UNAVAILABLE, VerificationBadgeStatus.MOCK_TEST_DATA ->
            if (isDarkMode) Color(0xFF3E2335) to Color(0xFFFFB4CC) else Color(0xFFFFEFF4) to Color(0xFF8B1E47)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bg
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (status == VerificationBadgeStatus.LIVE_VERIFIED) {
                Icon(
                    imageVector = Icons.Filled.Verified,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(12.dp)
                )
                Spacer(modifier = Modifier.width(3.dp))
            }
            Text(
                text = status.displayLabel,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg
            )
        }
    }
}

@Composable
private fun MovieResultsCard(
    movies: List<MovieCardItem>,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onSelectMovie: (MovieCardItem) -> Unit,
    onOpenUrl: (String, String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.ConfirmationNumber,
                title = "Movies Found (${movies.size})",
                verificationStatus = verificationStatus ?: movies.firstOrNull()?.verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )
            movies.forEach { movie ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accentBg.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) { onSelectMovie(movie) }
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = movie.title,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            if (!movie.bookingUrl.isNullOrBlank()) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Open provider",
                                    tint = primaryColor,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { onOpenUrl(movie.bookingUrl, movie.title) }
                                )
                            }
                        }
                        val meta = listOfNotNull(
                            movie.language,
                            movie.format,
                            movie.ageRating,
                            movie.duration,
                            movie.theatreChain,
                            movie.showDate
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(text = meta, fontSize = 12.sp, color = primaryColor)
                        }
                        if (!movie.snippet.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = movie.snippet,
                                fontSize = 11.sp,
                                color = mutedText,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TheatreResultsCard(
    theatres: List<TheatreCardItem>,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onSelectTheatre: (TheatreCardItem) -> Unit,
    onOpenUrl: (String, String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.ConfirmationNumber,
                title = "Theatres (${theatres.size})",
                verificationStatus = verificationStatus ?: theatres.firstOrNull()?.verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )
            theatres.forEach { theatre ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accentBg.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) { onSelectTheatre(theatre) }
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = theatre.name,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            if (!theatre.bookingUrl.isNullOrBlank()) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Open theatre page",
                                    tint = primaryColor,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { onOpenUrl(theatre.bookingUrl, theatre.name) }
                                )
                            }
                        }
                        val sub = listOfNotNull(theatre.chain, theatre.locality, theatre.city).joinToString(" · ")
                        if (sub.isNotEmpty()) {
                            Text(text = sub, fontSize = 12.sp, color = primaryColor)
                        }
                        if (!theatre.address.isNullOrBlank()) {
                            Text(
                                text = theatre.address,
                                fontSize = 11.sp,
                                color = mutedText,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (theatre.showtimes.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Showtimes: ${theatre.showtimes.joinToString(", ")}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = textColor
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShowtimesCard(
    showtimes: List<ShowtimeItem>,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onSelectShowtime: (ShowtimeItem) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.Schedule,
                title = "Available Showtimes",
                verificationStatus = verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                showtimes.forEach { show ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = accentBg,
                        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.45f)),
                        modifier = Modifier.clickable(enabled = enabled) { onSelectShowtime(show) }
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = show.showtime,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = textColor
                            )
                            val sub = listOfNotNull(
                                show.format,
                                show.language,
                                show.startingPrice?.let { "From ${formatInr(it)}" }
                            ).joinToString(" · ")
                            if (sub.isNotEmpty()) {
                                Text(text = sub, fontSize = 10.sp, color = mutedText)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MovieSeatMapCard(
    seatMap: MovieSeatMapData,
    verificationStatus: VerificationBadgeStatus,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onValidateSeats: (List<String>) -> Unit,
    onOpenOfficial: (String) -> Unit
) {
    var selectedSeats by remember(seatMap.showId) { mutableStateOf(listOf<String>()) }
    var targetTicketCount by remember(seatMap.showId) { mutableIntStateOf(seatMap.requestedTickets.coerceIn(1, 6)) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.EventSeat,
                title = buildString {
                    append("Seat Layout")
                    if (!seatMap.showtime.isNullOrBlank()) append(" · ${seatMap.showtime}")
                },
                verificationStatus = verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            val subtitle = listOfNotNull(seatMap.movieName, seatMap.theatreName).joinToString(" · ")
            if (subtitle.isNotEmpty()) {
                Text(text = subtitle, fontSize = 12.sp, color = primaryColor)
            }

            seatMap.screenshotBase64?.takeIf { it.isNotBlank() }?.let { b64 ->
                val seatBitmap = remember(b64) {
                    runCatching {
                        val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                }
                if (seatBitmap != null) {
                    Image(
                        bitmap = seatBitmap.asImageBitmap(),
                        contentDescription = "Live theatre seat layout",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(230.dp)
                            .clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Crop
                    )
                    Text(
                        text = "Live seat layout from the theatre page — tap seats below to select",
                        fontSize = 11.sp,
                        color = mutedText
                    )
                }
            }

            if (!seatMap.seatMapSupported || seatMap.seats.isEmpty()) {
                Text(
                    text = "Live seat-level layout is not exposed without an authorized partner feed. Open the official booking page to choose real seats safely.",
                    fontSize = 12.sp,
                    color = mutedText
                )
                if (!seatMap.bookingUrl.isNullOrBlank()) {
                    Button(
                        onClick = { onOpenOfficial(seatMap.bookingUrl) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = primaryColor)
                    ) {
                        Text("Select Seats on Official Site", fontSize = 12.sp)
                    }
                }
                return@Column
            }

            // Ticket count & availability summary
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${seatMap.availableSeatsCount}/${seatMap.totalSeats} available" +
                        if (seatMap.reclinerAvailable) " · Recliner available" else "",
                    fontSize = 12.sp,
                    color = mutedText
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "Tickets:", fontSize = 12.sp, color = textColor)
                    Spacer(modifier = Modifier.width(6.dp))
                    listOf(1, 2, 3, 4).forEach { count ->
                        val active = targetTicketCount == count
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (active) primaryColor else accentBg,
                            modifier = Modifier
                                .padding(horizontal = 2.dp)
                                .clickable {
                                    targetTicketCount = count
                                    if (selectedSeats.size > count) {
                                        selectedSeats = selectedSeats.take(count)
                                    }
                                }
                        ) {
                            Text(
                                text = count.toString(),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (active) {
                                    if (isDarkMode) Color(0xFF241934) else Color.White
                                } else textColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            // Adjacent quick-select chips
            if (seatMap.adjacentOptions.isNotEmpty()) {
                Text(
                    text = "Adjacent seat options:",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    seatMap.adjacentOptions.take(4).forEach { opt ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = accentBg,
                            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.5f)),
                            modifier = Modifier.clickable {
                                selectedSeats = opt.seats
                                targetTicketCount = opt.seats.size
                            }
                        ) {
                            Text(
                                text = "${opt.seats.joinToString("+")} (${opt.category}" +
                                    (opt.pricePerSeat?.let { " · ${formatInr(it)}" } ?: "") + ")",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = textColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            // Seat Grid grouped by row
            val rows = seatMap.seats.groupBy { it.row.ifBlank { it.seatNumber.take(1) } }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                rows.forEach { (rowLabel, rowSeats) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = rowLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = mutedText,
                            modifier = Modifier.width(20.dp)
                        )
                        rowSeats.sortedBy { it.column }.forEach { seat ->
                            val isSelected = seat.seatNumber in selectedSeats
                            val bg = when {
                                isSelected -> primaryColor
                                !seat.isAvailable -> if (isDarkMode) Color(0xFF3A3548) else Color(0xFFE6E1EE)
                                seat.isRecliner -> if (isDarkMode) Color(0xFF3A2E58) else Color(0xFFEDE4FF)
                                else -> surfaceColor
                            }
                            val fg = when {
                                isSelected -> if (isDarkMode) Color(0xFF241934) else Color.White
                                !seat.isAvailable -> mutedText.copy(alpha = 0.5f)
                                else -> textColor
                            }
                            val seatBorder = when {
                                isSelected -> primaryColor
                                seat.isAvailable -> primaryColor.copy(alpha = 0.55f)
                                else -> borderColor
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(bg)
                                    .border(1.dp, seatBorder, RoundedCornerShape(6.dp))
                                    .clickable(enabled = seat.isAvailable && enabled) {
                                        selectedSeats = if (isSelected) {
                                            selectedSeats - seat.seatNumber
                                        } else if (selectedSeats.size < targetTicketCount) {
                                            selectedSeats + seat.seatNumber
                                        } else {
                                            selectedSeats.drop(1) + seat.seatNumber
                                        }
                                    }
                                    .padding(horizontal = 7.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = seat.seatNumber,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = fg
                                )
                            }
                        }
                    }
                }
            }

            // Screen indicator & legend
            Text(
                text = "Legend: Tap available seats · Recliner tinted · Grey occupied",
                fontSize = 10.sp,
                color = mutedText
            )

            if (selectedSeats.isNotEmpty()) {
                Button(
                    onClick = { onValidateSeats(selectedSeats) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryColor)
                ) {
                    Text(
                        text = "Validate Seats (${selectedSeats.joinToString(", ")})",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrainResultsCard(
    trains: List<TrainCardItem>,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onSelectTrain: (TrainCardItem) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.DirectionsTransit,
                title = "Trains (${trains.size})",
                verificationStatus = verificationStatus ?: trains.firstOrNull()?.verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            trains.forEach { train ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accentBg.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) { onSelectTrain(train) }
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = listOfNotNull(
                                    train.trainNumber.takeIf { it.isNotBlank() },
                                    train.trainName
                                ).joinToString(" · "),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            if (!train.bookingUrl.isNullOrBlank()) {
                                val isSuburban = train.bookingUrl.contains("sr.indianrailways.gov.in", ignoreCase = true)
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = if (isSuburban) "Open Southern Railway Timetable" else "Open IRCTC",
                                    tint = primaryColor,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { onOpenUrl(train.bookingUrl) }
                                )
                            }
                        }

                        val routeAndTiming = listOfNotNull(
                            if (!train.sourceStation.isNullOrBlank() && !train.destinationStation.isNullOrBlank()) {
                                "${train.sourceStation} -> ${train.destinationStation}"
                            } else null,
                            if (!train.departureTime.isNullOrBlank() && !train.arrivalTime.isNullOrBlank()) {
                                "${train.departureTime} - ${train.arrivalTime}"
                            } else train.departureTime,
                            train.duration
                        ).joinToString(" · ")

                        if (routeAndTiming.isNotEmpty()) {
                            Text(text = routeAndTiming, fontSize = 12.sp, color = primaryColor)
                        }

                        val statusRow = listOfNotNull(
                            train.availabilityStatus,
                            train.fareRange
                        ).joinToString(" · ")
                        if (statusRow.isNotEmpty()) {
                            Text(text = statusRow, fontSize = 12.sp, color = mutedText)
                        }

                        if (train.availableClasses.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                train.availableClasses.forEach { cls ->
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = surfaceColor,
                                        border = BorderStroke(1.dp, borderColor)
                                    ) {
                                        Text(
                                            text = cls,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = textColor,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BusResultsCard(
    buses: List<BusCardItem>,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onSelectBus: (BusCardItem) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.DirectionsBus,
                title = "Buses (${buses.size})",
                verificationStatus = verificationStatus ?: buses.firstOrNull()?.verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            buses.forEach { bus ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accentBg.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) { onSelectBus(bus) }
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = bus.operator,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            bus.fare?.let { fare ->
                                Text(
                                    text = formatInr(fare),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryColor
                                )
                            }
                            if (!bus.bookingUrl.isNullOrBlank()) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Open redBus",
                                    tint = primaryColor,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { onOpenUrl(bus.bookingUrl) }
                                )
                            }
                        }

                        if (!bus.busType.isNullOrBlank()) {
                            Text(text = bus.busType, fontSize = 12.sp, color = primaryColor)
                        }
                        val timing = listOfNotNull(
                            if (!bus.departureTime.isNullOrBlank() && !bus.arrivalTime.isNullOrBlank()) {
                                "${bus.departureTime} -> ${bus.arrivalTime}"
                            } else bus.departureTime,
                            bus.duration,
                            bus.availableSeats?.let { "$it seats left" }
                        ).joinToString(" · ")
                        if (timing.isNotEmpty()) {
                            Text(text = timing, fontSize = 12.sp, color = mutedText)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BusSeatLayoutCard(
    seatMap: BusSeatMapData,
    verificationStatus: VerificationBadgeStatus,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onContinueSeats: (List<String>) -> Unit
) {
    var activeDeck by remember(seatMap.tripId) { mutableStateOf("LOWER") }
    var selectedSeats by remember(seatMap.tripId) { mutableStateOf(listOf<String>()) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.EventSeat,
                title = "Bus Seats (${seatMap.availableSeatsCount} available)",
                verificationStatus = verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            seatMap.screenshotBase64?.takeIf { it.isNotBlank() }?.let { b64 ->
                val seatBitmap = remember(b64) {
                    runCatching {
                        val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                }
                if (seatBitmap != null) {
                    Image(
                        bitmap = seatBitmap.asImageBitmap(),
                        contentDescription = "Live redBus seat layout",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(230.dp)
                            .clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Crop
                    )
                    Text(
                        text = "Live seat layout from redBus — tap seats below to select",
                        fontSize = 11.sp,
                        color = mutedText
                    )
                }
            }

            if (seatMap.hasUpperDeck) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("LOWER" to "Lower Deck", "UPPER" to "Upper Deck").forEach { (deckKey, deckLabel) ->
                        val active = activeDeck == deckKey
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) primaryColor else accentBg,
                            modifier = Modifier.clickable { activeDeck = deckKey }
                        ) {
                            Text(
                                text = deckLabel,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (active) {
                                    if (isDarkMode) Color(0xFF241934) else Color.White
                                } else textColor,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            val deckSeats = seatMap.seats.filter { it.deck.equals(activeDeck, ignoreCase = true) }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                deckSeats.forEach { seat ->
                    val isSelected = seat.seatNumber in selectedSeats
                    val bg = when {
                        isSelected -> primaryColor
                        !seat.isAvailable -> if (isDarkMode) Color(0xFF3A3548) else Color(0xFFE6E1EE)
                        seat.ladiesSeat -> if (isDarkMode) Color(0xFF4A2541) else Color(0xFFFFE5F0)
                        else -> accentBg.copy(alpha = 0.6f)
                    }
                    val fg = when {
                        isSelected -> if (isDarkMode) Color(0xFF241934) else Color.White
                        !seat.isAvailable -> mutedText.copy(alpha = 0.5f)
                        else -> textColor
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = bg,
                        border = BorderStroke(
                            1.dp,
                            if (seat.isAvailable) primaryColor.copy(alpha = 0.55f) else borderColor
                        ),
                        modifier = Modifier.clickable(enabled = seat.isAvailable && enabled) {
                            selectedSeats = if (isSelected) {
                                selectedSeats - seat.seatNumber
                            } else if (selectedSeats.size < seatMap.maxSeatsPerTicket) {
                                selectedSeats + seat.seatNumber
                            } else {
                                selectedSeats.drop(1) + seat.seatNumber
                            }
                        }
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = buildString {
                                    append(seat.seatNumber)
                                    if (seat.isSleeper) append(" (S)")
                                    if (seat.ladiesSeat) append(" · L")
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = fg
                            )
                            seat.fare?.let {
                                Text(text = formatInr(it), fontSize = 9.sp, color = fg.copy(alpha = 0.85f))
                            }
                        }
                    }
                }
            }

            if (selectedSeats.isNotEmpty()) {
                Button(
                    onClick = { onContinueSeats(selectedSeats) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryColor)
                ) {
                    Text("Continue with Seats (${selectedSeats.joinToString(", ")})", fontSize = 13.sp)
                }
            }
        }
    }
}

/**
 * Sentence the assistant understands as "add this exact product to the real
 * cart". It carries the product URL and the price the user just saw, so the
 * provider page can be re-checked before anything is added.
 */
private fun buildOrderPrompt(item: PriceComparisonItem): String = buildString {
    append("Place the order for ")
    append(item.productName)
    append(" on ")
    append(item.platform)
    item.productPrice?.let { append(" at price ₹").append(if (it % 1.0 == 0.0) it.toLong().toString() else it.toString()) }
    item.quantity?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
    item.productUrl?.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
}

@Composable
private fun PriceComparisonTableCard(
    comparison: PriceComparisonData,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    onOpenUrl: (String, String) -> Unit,
    onOrderItem: (PriceComparisonItem) -> Unit
) {
    val isQuickCommerce = comparison.domain.equals("quick_commerce", ignoreCase = true)
    val icon = if (isQuickCommerce) Icons.Filled.LocalGroceryStore else Icons.Filled.ShoppingBag
    val headerTitle = if (isQuickCommerce) "Quick Commerce Comparison" else "Online Price Comparison"

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = icon,
                title = headerTitle,
                verificationStatus = comparison.lowestVerifiedPrice?.verificationStatus
                    ?: comparison.items.firstOrNull()?.verificationStatus
                    ?: VerificationBadgeStatus.PROVIDER_REPORTED,
                lastCheckedAt = comparison.lastCheckedLabel,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            val queryMeta = listOfNotNull(
                comparison.query.takeIf { it.isNotBlank() },
                comparison.location?.let { "Location: $it" }
            ).joinToString(" · ")
            if (queryMeta.isNotEmpty()) {
                Text(text = queryMeta, fontSize = 12.sp, color = mutedText)
            }

            comparison.lowestVerifiedPrice?.let { best ->
                val priceLabel = best.totalEstimatedCost ?: best.productPrice
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accentBg,
                    border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Lowest Verified Offer: ${best.platform}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryColor
                            )
                            Text(
                                text = best.productName + (priceLabel?.let { " · ${formatInr(it)}" } ?: ""),
                                fontSize = 12.sp,
                                color = textColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!best.productUrl.isNullOrBlank()) {
                            TextButton(
                                onClick = { onOpenUrl(best.productUrl, best.platform) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Open", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            comparison.highestDiscountOffer?.let { offer ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = accentBg.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Best Discount: ${offer.discountPercent}% off on ${offer.platform}" +
                                (offer.productPrice?.let { " (${formatInr(it)})" } ?: ""),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor,
                            modifier = Modifier.weight(1f)
                        )
                        if (!offer.productUrl.isNullOrBlank()) {
                            Text(
                                text = "View",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryColor,
                                modifier = Modifier.clickable {
                                    onOpenUrl(offer.productUrl, offer.platform)
                                }
                            )
                        }
                    }
                }
            }

            if (comparison.items.isNotEmpty()) {
                // Per-product vertical cards: name, image, price and platform
                // always stay together and nothing clips horizontally.
                comparison.items.forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = surfaceColor,
                        border = BorderStroke(1.dp, borderColor),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!item.imageUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = item.imageUrl,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(56.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Crop
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.platform,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryColor
                                )
                                Text(
                                    text = listOfNotNull(
                                        item.productName,
                                        item.quantity,
                                        item.variant,
                                        item.merchant?.takeIf { !it.equals(item.platform, ignoreCase = true) }
                                    ).joinToString(" · "),
                                    fontSize = 13.sp,
                                    color = textColor,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val priceLine = buildString {
                                    append(item.productPrice?.let(::formatInr) ?: "N/A")
                                    item.mrp?.let { append("  MRP ${formatInr(it)}") }
                                    val disc = item.discountPercent?.let { "$it% off" } ?: item.discount
                                    if (!disc.isNullOrBlank()) append("  $disc")
                                    item.priceDifferenceFromLowest?.takeIf { it > 0 }?.let { diff ->
                                        append("  (+${formatInr(diff)} vs lowest)")
                                    }
                                }
                                Text(
                                    text = priceLine,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = primaryColor
                                )
                                val metaLine = listOfNotNull(
                                    item.availability,
                                    item.deliveryFee?.let { if (it == 0.0) "Free delivery" else "Delivery ${formatInr(it)}" },
                                    item.deliveryEstimate
                                ).joinToString(" · ")
                                if (metaLine.isNotBlank()) {
                                    Text(text = metaLine, fontSize = 11.sp, color = mutedText)
                                }
                            }
                            if (!item.productUrl.isNullOrBlank()) {
                                Column(horizontalAlignment = Alignment.End) {
                                    TextButton(
                                        onClick = { onOpenUrl(item.productUrl, item.platform) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text("Open", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    // Only offer "Order this" when the link is a real
                                    // product page: a search-results link can never be
                                    // added automatically without guessing a variant.
                                    if (item.urlConfidence == null || item.urlConfidence == "product") {
                                        TextButton(
                                            onClick = { onOrderItem(item) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                "Order this",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = primaryColor
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            comparison.priceHistory?.let { history ->
                if (history.hasHistory && history.points.size >= 2) {
                    PriceHistoryChartSection(
                        history = history,
                        accentBg = accentBg,
                        primaryColor = primaryColor,
                        textColor = textColor,
                        mutedText = mutedText,
                        borderColor = borderColor
                    )
                } else if (comparison.items.isEmpty() && !history.note.isNullOrBlank()) {
                    Text(
                        text = history.note,
                        fontSize = 11.sp,
                        color = mutedText
                    )
                }
            }

            if (comparison.unavailablePlatforms.isNotEmpty()) {
                Text(
                    text = "Unavailable / unverified on: ${comparison.unavailablePlatforms.joinToString(", ")}",
                    fontSize = 11.sp,
                    color = mutedText
                )
            }
        }
    }
}

@Composable
private fun PriceHistoryChartSection(
    history: PriceHistoryData,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = accentBg.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.TrendingDown,
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Historical Price Trend (${history.points.size} checks)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                }
                val diff = history.priceDifference
                val pct = history.percentageChange
                if (diff != null) {
                    val sign = if (diff > 0) "+" else ""
                    Text(
                        text = "$sign${formatInr(diff)}${pct?.let { " (${String.format(Locale.US, "%.1f", it)}%)" } ?: ""}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (diff <= 0) Color(0xFF1B8A4E) else Color(0xFFB3261E)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Previous: ${history.previousPrice?.let(::formatInr) ?: "N/A"}",
                    fontSize = 11.sp,
                    color = mutedText
                )
                Text(
                    text = "Current: ${history.currentPrice?.let(::formatInr) ?: "N/A"}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor
                )
            }

            val prices = history.points.map { it.price.toFloat() }
            val minP = prices.minOrNull() ?: 0f
            val maxP = prices.maxOrNull() ?: minP
            val span = (maxP - minP).takeIf { it > 0.01f } ?: 1f

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .padding(vertical = 4.dp)
            ) {
                val w = size.width
                val h = size.height
                val pad = 8f
                val usableW = (w - pad * 2).coerceAtLeast(1f)
                val usableH = (h - pad * 2).coerceAtLeast(1f)
                val path = Path()
                val offsets = prices.mapIndexed { idx, value ->
                    val x = pad + (idx.toFloat() / (prices.size - 1).coerceAtLeast(1)) * usableW
                    val normY = (value - minP) / span
                    val y = pad + (1f - normY) * usableH
                    Offset(x, y)
                }
                offsets.forEachIndexed { idx, pt ->
                    if (idx == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
                }
                drawPath(
                    path = path,
                    color = primaryColor,
                    style = Stroke(width = 4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
                offsets.forEach { pt ->
                    drawCircle(color = primaryColor, radius = 6f, center = pt)
                }
            }
        }
    }
}

@Composable
private fun TableHeaderCell(text: String, widthDp: Int, textColor: Color) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        color = textColor,
        modifier = Modifier.width(widthDp.dp)
    )
}

@Composable
private fun TableCell(text: String, widthDp: Int, color: Color, bold: Boolean = false) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        color = color,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(widthDp.dp)
    )
}

@Composable
private fun ZomatoRestaurantsCard(
    restaurants: List<RestaurantCardItem>,
    verificationStatus: VerificationBadgeStatus?,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    onOpenRestaurant: (RestaurantCardItem) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.Restaurant,
                title = "Zomato Restaurants (${restaurants.size})",
                verificationStatus = verificationStatus ?: restaurants.firstOrNull()?.verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            restaurants.forEach { rest ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accentBg.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenRestaurant(rest) }
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = rest.name,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                            rest.rating?.let { r ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Filled.Star,
                                        contentDescription = null,
                                        tint = primaryColor,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(2.dp))
                                    Text(
                                        text = String.format(Locale.US, "%.1f", r),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = primaryColor
                                    )
                                }
                            }
                        }

                        val sub = listOfNotNull(rest.locality, rest.cuisines).joinToString(" · ")
                        if (sub.isNotEmpty()) {
                            Text(text = sub, fontSize = 12.sp, color = primaryColor)
                        }

                        val dishLine = listOfNotNull(
                            rest.matchingDish,
                            rest.dishPrice?.let(::formatInr),
                            rest.deliveryEta,
                            rest.deliveryCharge?.let { if (it == 0.0) "Free delivery" else "Del ${formatInr(it)}" }
                        ).joinToString(" · ")
                        if (dishLine.isNotEmpty()) {
                            Text(text = dishLine, fontSize = 12.sp, color = mutedText)
                        }

                        TextButton(
                            onClick = { onOpenRestaurant(rest) },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Open on Zomato", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookingConfirmationSummaryCard(
    summary: BookingSummaryData,
    lastCheckedAt: String?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    accentBg: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    enabled: Boolean,
    onContinueOfficial: () -> Unit,
    onCancel: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = accentBg),
        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CardSectionHeader(
                icon = Icons.Filled.CheckCircle,
                title = "Booking Summary · ${summary.provider}",
                verificationStatus = summary.verificationStatus,
                lastCheckedAt = lastCheckedAt,
                isDarkMode = isDarkMode,
                primaryColor = primaryColor,
                textColor = textColor
            )

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = surfaceColor,
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val primaryItem = when (summary.serviceType.lowercase()) {
                        "movie" -> listOfNotNull(summary.movieName, summary.theatreName, summary.city).joinToString(" · ")
                        "train" -> listOfNotNull(
                            listOfNotNull(summary.trainNumber, summary.trainName).joinToString(" "),
                            if (!summary.source.isNullOrBlank() && !summary.destination.isNullOrBlank()) {
                                "${summary.source} -> ${summary.destination}"
                            } else null
                        ).joinToString(" · ")
                        "bus" -> listOfNotNull(
                            summary.operator,
                            summary.busType,
                            if (!summary.fromCity.isNullOrBlank() && !summary.toCity.isNullOrBlank()) {
                                "${summary.fromCity} -> ${summary.toCity}"
                            } else null
                        ).joinToString(" · ")
                        else -> summary.provider
                    }
                    Text(
                        text = primaryItem,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textColor
                    )

                    val timingLine = listOfNotNull(
                        summary.date,
                        summary.showtime ?: summary.departureTime,
                        summary.travelClass
                    ).joinToString(" · ")
                    if (timingLine.isNotEmpty()) {
                        Text(text = timingLine, fontSize = 12.sp, color = primaryColor)
                    }

                    val count = summary.tickets ?: summary.passengers
                    val seatsLine = listOfNotNull(
                        count?.let { "$it ${if (summary.serviceType == "movie") "ticket(s)" else "passenger(s)"}" },
                        summary.seats.takeIf { it.isNotEmpty() }?.let { "Seats: ${it.joinToString(", ")}" },
                        summary.seatCategory
                    ).joinToString(" · ")
                    if (seatsLine.isNotEmpty()) {
                        Text(text = seatsLine, fontSize = 12.sp, color = mutedText)
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = borderColor)

                    PriceRow("Ticket / Base Fare", summary.ticketPrice?.let(::formatInr) ?: "Verify on ${summary.provider}", textColor, mutedText)
                    summary.fees?.let { PriceRow("Convenience Fee", formatInr(it), textColor, mutedText) }
                    summary.taxes?.let { PriceRow("Taxes", formatInr(it), textColor, mutedText) }
                    PriceRow(
                        "Final Total",
                        summary.totalAmount?.let(::formatInr) ?: "Shown on ${summary.provider} checkout",
                        primaryColor,
                        primaryColor,
                        bold = true
                    )
                }
            }

            if (!summary.confirmationPrompt.isNullOrBlank()) {
                Text(
                    text = summary.confirmationPrompt,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = textColor
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, primaryColor)
                ) {
                    Text("Cancel", fontSize = 12.sp)
                }
                Button(
                    onClick = onContinueOfficial,
                    enabled = enabled,
                    modifier = Modifier.weight(1.6f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primaryColor)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Continue to ${summary.provider}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun PriceRow(
    label: String,
    value: String,
    labelColor: Color,
    valueColor: Color,
    bold: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            color = labelColor
        )
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium,
            color = valueColor
        )
    }
}

@Composable
private fun CartSummaryCard(
    cart: com.lovebot.connect.assistant.model.CartSummaryData,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    mutedText: Color,
    borderColor: Color,
    onOpenCart: () -> Unit,
    onConfirm: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = surfaceColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = "Cart Summary",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = primaryColor
            )
            Spacer(modifier = Modifier.height(4.dp))
            cart.items.forEach { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!item.imageUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = item.imageUrl,
                            contentDescription = null,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.name,
                            fontSize = 13.sp,
                            color = textColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        item.quantity?.takeIf { it.isNotBlank() }?.let { qty ->
                            Text(text = qty, fontSize = 11.sp, color = mutedText)
                        }
                        val offerLine = buildString {
                            item.mrp?.let { append("MRP ${formatInr(it)}") }
                            val discountLabel = item.discountPercent?.let { "$it% off" } ?: item.discount
                            if (!discountLabel.isNullOrBlank()) {
                                if (isNotEmpty()) append("  ")
                                append(discountLabel)
                            }
                        }
                        if (offerLine.isNotBlank()) {
                            Text(text = offerLine, fontSize = 11.sp, color = mutedText)
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = item.price?.let(::formatInr) ?: "",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                }
            }
            cart.totalText?.let { total ->
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = total, fontSize = 12.sp, color = mutedText)
            }
            Spacer(modifier = Modifier.height(6.dp))
            val providerLabel = cart.provider?.takeIf { it.isNotBlank() } ?: "the platform"
            Text(
                text = if (!cart.purchaseId.isNullOrBlank()) {
                    "Say Yes (or tap below) to open the official $providerLabel checkout. Payment is completed inside $providerLabel — LoveBot never pays for you."
                } else {
                    "Review your cart and pay in the platform app (UPI QR at checkout)."
                },
                fontSize = 11.sp,
                color = mutedText
            )
            if (!cart.purchaseId.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onConfirm,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = primaryColor,
                        contentColor = Color.White
                    )
                ) {
                    Text("Yes — continue to payment", fontSize = 12.sp)
                }
            }
            if (!cart.cartUrl.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onOpenCart,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("Review Cart", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun ProviderActionCard(
    action: ProviderActionLink,
    isDarkMode: Boolean,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    borderColor: Color,
    onOpen: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = surfaceColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = action.provider,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = primaryColor
                )
                Text(
                    text = action.label,
                    fontSize = 13.sp,
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = onOpen,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = primaryColor,
                    contentColor = if (isDarkMode) Color(0xFF241934) else Color.White
                )
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Open", fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun ProviderReturnConfirmationBanner(
    providerAction: ProviderActionLink,
    activeBookingState: AssistedBookingState?,
    isDarkMode: Boolean,
    surfaceColor: Color,
    primaryColor: Color,
    textColor: Color,
    borderColor: Color,
    onConfirmCompleted: () -> Unit,
    onDismissNotCompleted: () -> Unit
) {
    if (activeBookingState != AssistedBookingState.BOOKING_NOT_VERIFIED) return

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = surfaceColor),
        border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = null,
                    tint = primaryColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Did you complete your booking on ${providerAction.provider}? LoveBot cannot verify external payments automatically.",
                    fontSize = 12.sp,
                    color = textColor
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onDismissNotCompleted,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, borderColor)
                ) {
                    Text("Not Yet", fontSize = 12.sp)
                }
                Button(
                    onClick = onConfirmCompleted,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = primaryColor,
                        contentColor = if (isDarkMode) Color(0xFF241934) else Color.White
                    )
                ) {
                    Text("Yes, Completed", fontSize = 12.sp)
                }
            }
        }
    }
}

private fun formatInr(amount: Double): String {
    return if (amount % 1.0 == 0.0) {
        "₹${amount.toLong()}"
    } else {
        "₹${String.format(Locale.US, "%.2f", amount)}"
    }
}
