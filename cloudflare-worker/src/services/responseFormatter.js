import { coerceOptionalNumber, coerceOptionalString } from "../utils.js";

function escCell(val) {
  return String(val ?? "—")
    .replace(/\|/g, "\\|")
    .replace(/\r?\n+/g, " ")
    .trim();
}

function formatInr(amount, currency = "INR") {
  const num = coerceOptionalNumber(amount);
  if (num === null) return "Unavailable";
  if (currency === "INR") return `₹${num.toLocaleString("en-IN")}`;
  return `${currency} ${num}`;
}

export function formatFreshnessFooter(source = "", collectedAt = "") {
  const src = coerceOptionalString(source) || "Nasha Search";
  const ts = coerceOptionalString(collectedAt) || new Date().toISOString();
  return `\n_Source: ${src} · Collected at: ${ts}_`;
}

export function formatProductComparisonMarkdown(
  comparison,
  { source = "Amazon / Configured Marketplaces", collectedAt = "" } = {}
) {
  const items = Array.isArray(comparison?.items) ? comparison.items : [];
  if (items.length === 0) {
    return (
      `No verified product offers matched "${comparison?.query || ""}".` +
      formatFreshnessFooter(source, collectedAt || comparison?.lastCheckedAt)
    );
  }

  const lines = [
    "| Platform | Product | Price | Availability |",
    "|---|---|---:|---|"
  ];
  for (const item of items.slice(0, 10)) {
    const priceVal = item.totalEstimatedCost ?? item.productPrice;
    const priceTag =
      priceVal === null
        ? "Price Unavailable"
        : item.priceType === "SEARCH_SNIPPET"
          ? `${formatInr(priceVal, item.currency)} (Search snippet)`
          : formatInr(priceVal, item.currency);
    const titleWithLink = item.productUrl
      ? `[${escCell(item.productName)}](${item.productUrl})`
      : escCell(item.productName);
    lines.push(
      `| ${escCell(item.platform)} | ${titleWithLink} | ${escCell(priceTag)} | ${escCell(item.availability)} |`
    );
  }
  return (
    lines.join("\n") +
    formatFreshnessFooter(source, collectedAt || comparison?.lastCheckedAt)
  );
}

export function formatBusComparisonMarkdown(
  busComparison,
  { source = "Bus Provider", collectedAt = "" } = {}
) {
  const buses = Array.isArray(busComparison?.buses) ? busComparison.buses : [];
  if (buses.length === 0) {
    return (
      `No live bus inventory available for ${busComparison?.fromCity || ""} to ${busComparison?.toCity || ""}.` +
      formatFreshnessFooter(source, collectedAt)
    );
  }

  const lines = [
    "| Operator | Departure | Arrival | Final fare |",
    "|---|---|---|---:|"
  ];
  for (const b of buses.slice(0, 10)) {
    const fareVal = b.finalPayableFare ?? b.fare;
    const opLabel = b.bookingUrl ? `[${escCell(b.operator)}](${b.bookingUrl})` : escCell(b.operator);
    lines.push(
      `| ${opLabel} | ${escCell(b.departureTime || "—")} | ${escCell(b.arrivalTime || "—")} | ${escCell(formatInr(fareVal, "INR"))} |`
    );
  }
  return lines.join("\n") + formatFreshnessFooter(source, collectedAt);
}

export function formatCinemaComparisonMarkdown(
  cinemaResult,
  { source = "Cinema / BookMyShow Provider", collectedAt = "" } = {}
) {
  const shows = Array.isArray(cinemaResult?.showtimes) ? cinemaResult.showtimes : [];
  if (shows.length === 0) {
    return (
      `Live cinema showtimes and seat availability are unavailable for ${cinemaResult?.city || "this city"}.` +
      formatFreshnessFooter(source, collectedAt)
    );
  }

  const lines = [
    "| Theatre | Show time | Format | Price |",
    "|---|---|---|---:|"
  ];
  for (const s of shows.slice(0, 10)) {
    const theatreLabel = s.bookingUrl
      ? `[${escCell(s.theatreName)}](${s.bookingUrl})`
      : escCell(s.theatreName);
    lines.push(
      `| ${theatreLabel} | ${escCell(s.showtime)} | ${escCell(s.format || "2D")} | ${escCell(formatInr(s.startingPrice, "INR"))} |`
    );
  }
  return lines.join("\n") + formatFreshnessFooter(source, collectedAt);
}

export function formatNewsListMarkdown(
  articles = [],
  { source = "scrape.badger/google-news-scraper", collectedAt = "" } = {}
) {
  if (!Array.isArray(articles) || articles.length === 0) {
    return `No news articles found.` + formatFreshnessFooter(source, collectedAt);
  }

  const blocks = articles.slice(0, 8).map((item, idx) => {
    const sf = item?.structured_fields || item || {};
    const headline = sf.headline || item.title || "Untitled";
    const publisher = sf.publisher || "Unknown publisher";
    const publishedAt = sf.published_at || "Publication date not provided";
    const summary = sf.description || item.description || "";
    const url = sf.article_url || item.source_url || "";
    return [
      `${idx + 1}. **${headline}**`,
      `   - Publisher: ${publisher}`,
      `   - Date: ${publishedAt}`,
      ...(summary ? [`   - Short summary: ${summary}`] : []),
      ...(url ? [`   - Article link: ${url}`] : [])
    ].join("\n");
  });

  return (
    blocks.join("\n\n") +
    formatFreshnessFooter(source, collectedAt || articles[0]?.retrieved_at)
  );
}

export function formatYouTubeListMarkdown(
  videos = [],
  { source = "streamers/youtube-scraper", collectedAt = "" } = {}
) {
  if (!Array.isArray(videos) || videos.length === 0) {
    return `No YouTube videos found.` + formatFreshnessFooter(source, collectedAt);
  }

  const blocks = videos.slice(0, 8).map((item, idx) => {
    const sf = item?.structured_fields || item || {};
    const title = sf.title || item.title || "Untitled Video";
    const channel = sf.channel_name || "Unknown channel";
    const duration = sf.duration || "Duration not provided";
    const publishedAt = sf.published_at || "Date not provided";
    const url = sf.video_url || item.source_url || "";
    return [
      `${idx + 1}. **${title}**`,
      `   - Channel: ${channel}`,
      `   - Duration: ${duration}`,
      `   - Publication date: ${publishedAt}`,
      ...(url ? [`   - Video link: ${url}`] : [])
    ].join("\n");
  });

  return (
    blocks.join("\n\n") +
    formatFreshnessFooter(source, collectedAt || videos[0]?.retrieved_at)
  );
}

export function formatPlacesListMarkdown(
  places = [],
  { source = "compass/crawler-google-places", collectedAt = "" } = {}
) {
  if (!Array.isArray(places) || places.length === 0) {
    return `No local places found.` + formatFreshnessFooter(source, collectedAt);
  }
  const blocks = places.slice(0, 8).map((item, idx) => {
    const sf = item?.structured_fields || item || {};
    const ratingStr = sf.rating ? `${sf.rating}★ (${sf.review_count || 0} reviews)` : "No rating";
    return [
      `${idx + 1}. **${sf.business_name || item.title}** (${sf.category || "Place"}) — ${ratingStr}`,
      ...(sf.address ? [`   - Address: ${sf.address}`] : []),
      ...(sf.phone ? [`   - Phone: ${sf.phone}`] : []),
      ...(sf.website ? [`   - Website: ${sf.website}`] : []),
      ...(sf.maps_url ? [`   - Google Maps: ${sf.maps_url}`] : [])
    ].join("\n");
  });
  return (
    blocks.join("\n\n") +
    formatFreshnessFooter(source, collectedAt || places[0]?.retrieved_at)
  );
}
