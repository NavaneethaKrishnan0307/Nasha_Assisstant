import { coerceOptionalNumber, coerceOptionalString, fetchJsonWithTimeout } from "../utils.js";
import { PRIMARY_EIGHT_ACTORS } from "./apifyActorRegistry.js";
import { createApifyClient } from "./apifyClient.js";
import { fetchFeedBItems, fetchFeedBShowtimes, fetchFeedBMovieSeatmap } from "./feedBClient.js";
import { inspectTopCandidateUrls } from "./pageInspector.js";
import {
  normalizeGooglePlacesItems,
  normalizeGoogleSearchItems,
  PRICE_TYPES
} from "./resultNormalizer.js";
import { createSearchStorageStore, STORAGE_AREAS } from "./searchStorageStore.js";
import { createSupabaseRepository } from "./supabaseRepository.js";
import {
  BOOKING_STATES,
  buildVerifiedTimestamp,
  createProviderRateLimiter,
  DATA_VERIFICATION_STATUS,
  resolveAsiaKolkataDate
} from "./verification.js";

const movieRateLimiter = createProviderRateLimiter({ maxRequests: 20, windowMs: 60_000 });

const CITY_SLUG_MAP = {
  chennai: "chennai",
  bengaluru: "bengaluru",
  bangalore: "bengaluru",
  mumbai: "mumbai",
  delhi: "national-capital-region-ncr",
  "new delhi": "national-capital-region-ncr",
  hyderabad: "hyderabad",
  kolkata: "kolkata",
  pune: "pune",
  coimbatore: "coimbatore",
  kochi: "kochi",
  madurai: "madurai",
  ahmedabad: "ahmedabad",
  jaipur: "jaipur"
};

function slugify(value) {
  return String(value || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "");
}

function buildOfficialMovieSearchUrls({ city = "", movie = "", theatreChain = "", dateIso = "" } = {}) {
  const citySlug = CITY_SLUG_MAP[city.toLowerCase()] || slugify(city) || "chennai";
  const bmsQuery = [movie, theatreChain, city].filter(Boolean).join(" ").trim();
  const bmsBase = movie
    ? `https://in.bookmyshow.com/explore/movies-${citySlug}?q=${encodeURIComponent(bmsQuery)}`
    : `https://in.bookmyshow.com/explore/movies-${citySlug}`;
  const pvrBase = `https://www.pvrcinemas.com/cinemas/${encodeURIComponent(citySlug)}`;
  const districtBase = `https://www.district.in/movies/${encodeURIComponent(citySlug)}`;

  return {
    bookMyShowUrl: bmsBase,
    pvrInoxUrl: pvrBase,
    districtUrl: districtBase,
    preferredUrl: /pvr|inox/i.test(theatreChain) ? pvrBase : bmsBase,
    citySlug,
    dateIso
  };
}

/**
 * Finds adjacent available seats in the same row for a requested ticket count.
 * Only operates on verified seat arrays from an authorized provider seat map.
 */
export function findAdjacentAvailableSeats(seats = [], count = 2) {
  const needed = Math.max(1, Math.min(10, Number(count) || 2));
  if (!Array.isArray(seats) || seats.length === 0) return [];

  const byRow = new Map();
  for (const seat of seats) {
    if (!seat || !seat.row || !seat.seatNumber) continue;
    if (!byRow.has(seat.row)) byRow.set(seat.row, []);
    byRow.get(seat.row).push(seat);
  }

  const pairs = [];
  for (const [row, rowSeats] of byRow.entries()) {
    const sorted = [...rowSeats].sort((a, b) => {
      const aNum = parseInt(String(a.column ?? a.seatNumber).replace(/\D+/g, ""), 10) || 0;
      const bNum = parseInt(String(b.column ?? b.seatNumber).replace(/\D+/g, ""), 10) || 0;
      return aNum - bNum;
    });

    for (let i = 0; i <= sorted.length - needed; i++) {
      const windowSeats = sorted.slice(i, i + needed);
      if (windowSeats.every((s) => s.status === "AVAILABLE")) {
        const sameCategory = windowSeats.every((s) => s.category === windowSeats[0].category);
        const colNums = windowSeats.map(
          (s) => parseInt(String(s.column ?? s.seatNumber).replace(/\D+/g, ""), 10) || 0
        );
        const consecutive = colNums.every((val, idx) => idx === 0 || val === colNums[idx - 1] + 1);
        if (sameCategory && consecutive) {
          pairs.push({
            row,
            category: windowSeats[0].category || "Standard",
            pricePerSeat: windowSeats[0].price ?? null,
            seats: windowSeats.map((s) => s.seatNumber)
          });
        }
      }
    }
  }
  return pairs;
}

function normalizePartnerShowtime(raw = {}) {
  return {
    showId: coerceOptionalString(raw.showId || raw.id) || null,
    showtime: coerceOptionalString(raw.showtime || raw.time) || null,
    language: coerceOptionalString(raw.language) || null,
    format: coerceOptionalString(raw.format || raw.screenFormat) || "2D",
    categories: Array.isArray(raw.categories) ? raw.categories : [],
    startingPrice: coerceOptionalNumber(raw.startingPrice ?? raw.minPrice),
    availabilityStatus: coerceOptionalString(raw.availabilityStatus || raw.status) || "Check provider",
    bookingUrl: coerceOptionalString(raw.bookingUrl) || null
  };
}

async function callAuthorizedMoviePartner(env, path, payload, fetchImpl, timeoutMs) {
  const baseUrl = coerceOptionalString(env?.MOVIE_PROVIDER_API_URL);
  const apiKey = coerceOptionalString(env?.MOVIE_PROVIDER_API_KEY);
  if (!baseUrl || !apiKey) {
    return { configured: false };
  }

  const rate = movieRateLimiter.check("movie_partner");
  if (!rate.allowed) {
    return {
      configured: true,
      ok: false,
      error: "RATE_LIMITED",
      message: "Movie provider rate limit reached. Please retry in a moment."
    };
  }

  const cleanBase = baseUrl.replace(/\/+$/, "");
  const data = await fetchJsonWithTimeout(
    `${cleanBase}${path}`,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${apiKey}`
      },
      body: JSON.stringify(payload)
    },
    timeoutMs,
    fetchImpl
  );
  return { configured: true, ok: true, data };
}

const MAJOR_INDIAN_CITIES = [
  "mumbai", "delhi", "ncr", "bengaluru", "bangalore", "hyderabad",
  "kolkata", "pune", "chennai", "coimbatore", "kochi", "madurai",
  "ahmedabad", "jaipur", "chandigarh", "lucknow"
];

function isResultForDifferentCity(haystack = "", requestedCity = "", requestedCitySlug = "") {
  const lower = String(haystack || "").toLowerCase();
  const reqCity = String(requestedCity || "").trim().toLowerCase();
  const reqSlug = String(requestedCitySlug || "").trim().toLowerCase();
  const aliases = new Set([reqCity, reqSlug].filter(Boolean));
  if (reqCity === "bangalore" || reqCity === "bengaluru") {
    aliases.add("bangalore");
    aliases.add("bengaluru");
  }
  if (reqCity === "delhi" || reqCity === "new delhi") {
    aliases.add("delhi");
    aliases.add("new delhi");
    aliases.add("ncr");
  }
  for (const a of aliases) {
    if (lower.includes(a)) return false;
  }
  return MAJOR_INDIAN_CITIES.some((c) => !aliases.has(c) && new RegExp(`\\b${c}\\b`, "i").test(lower));
}

function extractMoviesFromSearchResults(searchResults = [], { city, citySlug, theatreChain, dateReadable, urls }) {
  const movies = [];
  const seen = new Set();

  for (const r of searchResults) {
    const title = coerceOptionalString(r?.title);
    const snippet = coerceOptionalString(r?.snippet || r?.description);
    const url = coerceOptionalString(r?.url || r?.source_url);
    if (!title) continue;
    if (isResultForDifferentCity(`${title} ${snippet} ${url}`, city, citySlug)) continue;

    const cleanedTitle = title
      .replace(/\s*[-|]\s*(?:BookMyShow|PVR\s*INOX|PVR\s*Cinemas|District|Paytm|IMDb).*$/i, "")
      .replace(/\s*\(\d{4}\).*$/i, "")
      .replace(/\s*Movie\s+(?:Tickets|Showtimes|Shows).*$/i, "")
      .trim();

    if (!cleanedTitle || cleanedTitle.length < 2 || seen.has(cleanedTitle.toLowerCase())) continue;
    if (/^(?:movies?\s+in\s+|now\s+showing|pvr\s+cinemas|bookmyshow|list\s+of\b)/i.test(cleanedTitle)) continue;
    if (/wikipedia\.org/i.test(url)) continue;

    seen.add(cleanedTitle.toLowerCase());

    const langMatch = `${title} ${snippet}`.match(
      /\b(Tamil|Hindi|English|Telugu|Malayalam|Kannada|Marathi|Bengali)\b/i
    );
    const formatMatch = `${title} ${snippet}`.match(/\b(IMAX\s*3D|IMAX|4DX|3D|2D|Dolby\s*Atmos)\b/i);
    const certMatch = `${title} ${snippet}`.match(/\b(U\/A|UA\s*\d*\+?|A|U)\b/);
    const durMatch = `${title} ${snippet}`.match(/\b(\d\s*h\s*\d{1,2}\s*m|\d{2,3}\s*mins?)\b/i);

    movies.push({
      movieId: slugify(cleanedTitle),
      title: cleanedTitle,
      language: langMatch ? langMatch[1] : null,
      format: formatMatch ? formatMatch[1].toUpperCase() : null,
      ageRating: certMatch ? certMatch[1].toUpperCase() : null,
      duration: durMatch ? durMatch[1] : null,
      city,
      theatreChain: theatreChain || null,
      showDate: dateReadable,
      snippet: snippet ? snippet.slice(0, 180) : null,
      bookingUrl: url || urls.preferredUrl,
      priceType: PRICE_TYPES.SEARCH_SNIPPET,
      verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
    });
  }
  return movies.slice(0, 8);
}

export function createMovieService({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
  profileId = "default",
  selectionStateStore = null,
  webSearchTool = null,
  apifyClient = null,
  storageStore = null,
  cache = null,
  waitUntil = null
} = {}) {
  const activeStorage =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeApifyClient =
    apifyClient ||
    createApifyClient({ env, fetchImpl, cache, waitUntil, nowProvider, storageStore: activeStorage });
  const activeSupabase =
    env?.SUPABASE_URL && (env?.SUPABASE_SECRET_KEY || env?.SUPABASE_SERVICE_ROLE_KEY)
      ? createSupabaseRepository({ env, fetchImpl, nowProvider })
      : null;

  const service = {
    async searchMovies(args = {}) {
      let city = coerceOptionalString(args.city);
      if (!city && selectionStateStore) {
        const state = await selectionStateStore.get(profileId).catch(() => null);
        city = coerceOptionalString(state?.movieContext?.city);
      }
      if (!city) {
        return {
          ok: false,
          error: "MISSING_CITY",
          message: "Please tell me which city you want to watch the movie in."
        };
      }

      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }

      const movieName = coerceOptionalString(args.movie || args.movieName);
      const theatreChain = coerceOptionalString(args.theatreChain || args.chain);
      const language = coerceOptionalString(args.language);
      const format = coerceOptionalString(args.format);
      const locality = coerceOptionalString(args.locality);
      const ticketCount = coerceOptionalNumber(args.ticketCount || args.tickets) || 2;
      const timestamp = buildVerifiedTimestamp(nowProvider);
      const urls = buildOfficialMovieSearchUrls({
        city,
        movie: movieName,
        theatreChain,
        dateIso: dateRes.isoDate
      });

      if (selectionStateStore) {
        await selectionStateStore
          .update(profileId, {
            movieContext: { movieName: movieName || null, city, date: dateRes.isoDate }
          })
          .catch(() => null);
      }

      // 1. Authorized partner API if configured
      try {
        const partner = await callAuthorizedMoviePartner(
          env,
          "/movies/search",
          {
            city,
            date: dateRes.isoDate,
            movieName,
            theatreChain,
            language,
            format,
            locality,
            ticketCount
          },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && Array.isArray(partner.data?.movies)) {
          await activeStorage
            .saveRecord(STORAGE_AREAS.CINEMA_RESULTS, {
              city,
              dateIso: dateRes.isoDate,
              liveShowtimesSupported: true,
              source: partner.data.provider || "Authorized Movie Partner",
              movies: partner.data.movies.slice(0, 10)
            })
            .catch(() => null);

          return {
            ok: true,
            source: partner.data.provider || "Authorized Movie Partner",
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            liveShowtimesSupported: true,
            liveTicketInventorySupported: true,
            lastCheckedAt: timestamp.iso,
            city,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            theatreChain: theatreChain || null,
            ticketCount,
            movies: partner.data.movies,
            officialUrls: urls,
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              movies: partner.data.movies,
              providerAction: {
                label: "Browse on Official Provider",
                url: urls.preferredUrl,
                provider: theatreChain || "BookMyShow / PVR"
              }
            }
          };
        }
      } catch {
        // Fall through
      }

      // 1b. Free local Feed-B tier (District search via headed home-PC browser)
      if (movieName) {
        const feed = await fetchFeedBItems({
          env,
          fetchImpl,
          platform: "district",
          query: movieName,
          location: city,
          timeoutMs,
          requirePriced: false
        });
        if (feed?.items?.length) {
          const movies = feed.items.slice(0, 10).map((it) => ({
            movieId: it.name,
            title: it.name,
            language: language || null,
            format: format || null,
            ageRating: null,
            duration: null,
            city,
            theatreChain: theatreChain || null,
            showDate: dateRes.readableDate,
            snippet: it.variant || null,
            bookingUrl: it.url || urls.preferredUrl,
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
          }));
          return {
            ok: true,
            source: "Feed-B (District local browser)",
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
            liveShowtimesSupported: false,
            liveTicketInventorySupported: false,
            lastCheckedAt: feed.collectedAt || timestamp.iso,
            city,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            theatreChain: theatreChain || null,
            ticketCount,
            movies,
            officialUrls: urls,
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              lastCheckedAt: timestamp.istLabel,
              movies,
              providerAction: {
                label: "Browse on Official Provider",
                url: urls.preferredUrl,
                provider: theatreChain || "BookMyShow / PVR"
              }
            }
          };
        }
      }

      // 2. Primary Apify Google Search (`apify/google-search-scraper`) for movie/booking page discovery
      let searchResults = [];
      let searchSource = null;
      const queryParts = [
        movieName || "movies now showing",
        theatreChain || "",
        locality || "",
        city,
        language || "",
        format || "",
        "bookmyshow pvrcinemas"
      ]
        .filter(Boolean)
        .join(" ");

      if (activeApifyClient?.isConfigured?.()) {
        const gsSpec = PRIMARY_EIGHT_ACTORS.GOOGLE_SEARCH;
        const input = gsSpec.buildInput({ query: queryParts, maxResults: 8 });
        const runRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "google_search",
          actorId: gsSpec.actorId,
          actorApiId: gsSpec.actorApiId,
          actorSpec: gsSpec,
          input,
          query: queryParts,
          maxItems: 5
        });

        if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
          const normalized = normalizeGoogleSearchItems(runRes.items, {
            query: queryParts,
            intent: "CINEMA_SEARCH",
            retrievedAt: runRes.retrievedAt || timestamp.iso
          });
          searchResults = normalized.map((n) => ({
            title: n.title,
            snippet: n.description,
            url: n.source_url
          }));
          searchSource = gsSpec.actorId;
        }
      }

      // 3. Permitted live web search fallback if Google Search Actor not configured/returned empty
      if (searchResults.length === 0 && webSearchTool && typeof webSearchTool.function === "function") {
        const searchRes = await webSearchTool.function({ query: queryParts, maxResults: 8 });
        if (searchRes?.ok && Array.isArray(searchRes.results)) {
          searchResults = searchRes.results;
          searchSource = searchRes.source;
        }
      }

      const candidateUrls = [
        ...searchResults
          .map((r) => coerceOptionalString(r?.url))
          .filter((u) => u && !isResultForDifferentCity(u, city, urls.citySlug)),
        urls.preferredUrl
      ];
      const inspectedMap = await inspectTopCandidateUrls(candidateUrls, {
        fetchImpl,
        timeoutMs: Math.min(timeoutMs, 3000),
        limit: 3
      });

      const movies = extractMoviesFromSearchResults(searchResults, {
        city,
        citySlug: urls.citySlug,
        theatreChain,
        dateReadable: dateRes.readableDate,
        urls
      });

      const seenTitles = new Set(movies.map((m) => m.title.toLowerCase()));
      for (const inspected of inspectedMap.values()) {
        for (const jm of inspected.movies || []) {
          const t = coerceOptionalString(jm.title);
          if (!t || seenTitles.has(t.toLowerCase())) continue;
          seenTitles.add(t.toLowerCase());
          movies.push({
            movieId: slugify(t),
            title: t,
            language: jm.language || language || null,
            format: format || null,
            ageRating: jm.ageRating || null,
            duration: jm.duration || null,
            city,
            theatreChain: theatreChain || null,
            showDate: dateRes.readableDate,
            snippet: null,
            bookingUrl: jm.url || urls.preferredUrl,
            priceType: PRICE_TYPES.SEARCH_SNIPPET,
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
          });
          if (movies.length >= 8) break;
        }
        if (movies.length >= 8) break;
      }

      for (const m of movies) {
        const inspected = inspectedMap.get(m.bookingUrl);
        if (!inspected) continue;
        if (!m.duration && inspected.duration) m.duration = inspected.duration;
        if (!m.ageRating && inspected.contentRating) m.ageRating = inspected.contentRating;
        if (!m.language && inspected.inLanguage) m.language = inspected.inLanguage;
      }

      await activeStorage
        .saveRecord(STORAGE_AREAS.CINEMA_RESULTS, {
          city,
          dateIso: dateRes.isoDate,
          source: searchSource || "Official Provider Discovery",
          liveShowtimesSupported: false,
          liveTicketInventorySupported: false,
          movies: movies.slice(0, 8)
        })
        .catch(() => null);

      if (activeSupabase && movies.length > 0) {
        await activeSupabase
          .persistCinemaResults({
            city,
            dateIso: dateRes.isoDate,
            movies: movies.slice(0, 8),
            source: searchSource || "Official Provider Discovery"
          })
          .catch(() => null);
      }

      return {
        ok: true,
        source: searchSource || "Official Provider Discovery",
        verificationStatus:
          movies.length > 0
            ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        liveShowtimesSupported: false,
        liveTicketInventorySupported: false,
        missingLiveShowtimes: true,
        lastCheckedAt: timestamp.iso,
        city,
        dateIso: dateRes.isoDate,
        dateReadable: dateRes.readableDate,
        requestedMovie: movieName || null,
        theatreChain: theatreChain || null,
        ticketCount,
        movies,
        officialUrls: urls,
        partnerApiConfigured: Boolean(env?.MOVIE_PROVIDER_API_URL && env?.MOVIE_PROVIDER_API_KEY),
        note:
          movies.length === 0
            ? `No live movie schedule feed is available without an authorized ticketing partner API for ${theatreChain || "cinemas"} in ${city} on ${dateRes.readableDate}. Open the official provider page to view live showtimes.`
            : "Movie and booking page discovery via search results only. Live cinema showtimes and ticket inventory require an authorized ticketing partner API or the official booking page.",
        richPayload: {
          bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
          verificationStatus:
            movies.length > 0
              ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
              : DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          movies,
          providerAction: {
            label: theatreChain ? `Open ${theatreChain} in ${city}` : `Browse Movies in ${city}`,
            url: urls.preferredUrl,
            provider: /pvr|inox/i.test(theatreChain) ? "PVR INOX" : "BookMyShow"
          }
        }
      };
    },

    async searchTheatres(args = {}) {
      const city = coerceOptionalString(args.city);
      if (!city) {
        return {
          ok: false,
          error: "MISSING_CITY",
          message: "Please tell me the city to search theatres in."
        };
      }
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }

      const movieName = coerceOptionalString(args.movie || args.movieName);
      const theatreChain = coerceOptionalString(args.theatreChain || args.chain);
      const locality = coerceOptionalString(args.locality);
      const timestamp = buildVerifiedTimestamp(nowProvider);
      const urls = buildOfficialMovieSearchUrls({
        city,
        movie: movieName,
        theatreChain,
        dateIso: dateRes.isoDate
      });

      // 1. Authorized Movie Partner API
      try {
        const partner = await callAuthorizedMoviePartner(
          env,
          "/theatres/search",
          { city, date: dateRes.isoDate, movieName, theatreChain, locality },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && Array.isArray(partner.data?.theatres)) {
          const matchingChain = theatreChain
            ? partner.data.theatres.filter((t) =>
                String(t.chain || t.name || "").toLowerCase().includes(theatreChain.toLowerCase())
              )
            : partner.data.theatres;

          if (theatreChain && matchingChain.length === 0 && partner.data.theatres.length > 0) {
            return {
              ok: true,
              requestedChainUnavailable: true,
              theatreChain,
              city,
              movieName: movieName || null,
              dateIso: dateRes.isoDate,
              dateReadable: dateRes.readableDate,
              theatres: [],
              alternativeChainsCount: partner.data.theatres.length,
              message: `${theatreChain} cinemas do not appear to have ${movieName || "matching shows"} on ${dateRes.readableDate} in ${city}. Would you like me to check other theatre chains instead?`,
              officialUrls: urls
            };
          }

          await activeStorage
            .saveRecord(STORAGE_AREAS.CINEMA_RESULTS, {
              city,
              dateIso: dateRes.isoDate,
              source: "Authorized Movie Partner",
              liveShowtimesSupported: true,
              theatres: matchingChain.slice(0, 10)
            })
            .catch(() => null);

          return {
            ok: true,
            source: "Authorized Movie Partner",
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            liveShowtimesSupported: true,
            liveTicketInventorySupported: true,
            lastCheckedAt: timestamp.iso,
            city,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            theatres: matchingChain,
            officialUrls: urls,
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              theatres: matchingChain
            }
          };
        }
      } catch {
        // Fall through
      }

      // 2. Primary Apify Google Places Actor (`compass/crawler-google-places`)
      // Strictly for finding cinema/theatre locations, addresses, ratings, phones, websites, and Maps URLs.
      let theatres = [];
      let theatreSource = null;

      if (activeApifyClient?.isConfigured?.()) {
        const gpSpec = PRIMARY_EIGHT_ACTORS.GOOGLE_PLACES;
        const placeQuery = [theatreChain || "cinema theatre", locality || ""].filter(Boolean).join(" ");
        const input = gpSpec.buildInput({
          query: placeQuery,
          location: locality ? `${locality}, ${city}` : city,
          city,
          maxResults: 6
        });

        const runRes = await activeApifyClient.runActorAndGetDataset({
          platformKey: "google_places",
          actorId: gpSpec.actorId,
          actorApiId: gpSpec.actorApiId,
          actorSpec: gpSpec,
          input,
          query: `${placeQuery} ${locality || city}`,
          maxItems: 6
        });

        if (runRes.ok && Array.isArray(runRes.items) && runRes.items.length > 0) {
          theatreSource = gpSpec.actorId;
          const places = normalizeGooglePlacesItems(runRes.items, {
            query: `${placeQuery} ${city}`,
            intent: "CINEMA_SEARCH",
            retrievedAt: runRes.retrievedAt || timestamp.iso
          });

          for (const p of places) {
            const sf = p.structured_fields;
            await activeStorage
              .saveRecord(STORAGE_AREAS.BUSINESS_CATALOGUE, {
                id: sf.place_id || undefined,
                source: gpSpec.actorId,
                ...sf
              })
              .catch(() => null);

            theatres.push({
              theatreId: sf.place_id || slugify(sf.business_name),
              name: sf.business_name,
              chain: theatreChain || (/pvr|inox/i.test(sf.business_name) ? "PVR INOX" : "Cinema"),
              city: sf.city || city,
              locality: locality || sf.city || city,
              address: sf.address || `${city}`,
              phone: sf.phone || null,
              website: sf.website || null,
              rating: sf.rating ?? null,
              reviewCount: sf.review_count ?? null,
              openingHours: sf.opening_hours || [],
              mapsUrl: sf.maps_url || null,
              movieName: movieName || null,
              showtimes: [],
              bookingUrl: sf.website || urls.preferredUrl,
              liveShowtimesSupported: false,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            });
          }
        }
      }

      // 3. Web Search fallback for cinema discovery
      if (theatres.length === 0 && webSearchTool && typeof webSearchTool.function === "function") {
        const q = [
          theatreChain || "cinema theatre",
          locality || "",
          city,
          movieName || "",
          "address pvrcinemas bookmyshow"
        ]
          .filter(Boolean)
          .join(" ");
        const sr = await webSearchTool.function({ query: q, maxResults: 6 });
        if (sr?.ok && Array.isArray(sr.results)) {
          theatreSource = sr.source || "Web Search Discovery";
          const candidateUrls = sr.results.map((r) => coerceOptionalString(r.url)).filter(Boolean);
          const inspectedMap = await inspectTopCandidateUrls(candidateUrls, {
            fetchImpl,
            timeoutMs: Math.min(timeoutMs, 2400),
            limit: 2
          });
          theatres = sr.results
            .filter((r) => r.title)
            .slice(0, 6)
            .map((r, idx) => {
              const targetUrl = r.url || urls.preferredUrl;
              const inspected = inspectedMap.get(targetUrl);
              return {
                theatreId: slugify(r.title) || `theatre-${idx + 1}`,
                name: r.title.replace(/\s*[-|].*$/, "").trim(),
                chain: theatreChain || (/pvr|inox/i.test(r.title) ? "PVR INOX" : "Cinema"),
                city,
                locality: locality || city,
                address:
                  inspected?.address ||
                  coerceOptionalString(r.snippet)?.slice(0, 140) ||
                  `${city} (see provider page)`,
                movieName: movieName || null,
                showtimes: [],
                bookingUrl: targetUrl,
                liveShowtimesSupported: false,
                verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
              };
            });
        }
      }

      await activeStorage
        .saveRecord(STORAGE_AREAS.CINEMA_RESULTS, {
          city,
          locality: locality || null,
          dateIso: dateRes.isoDate,
          source: theatreSource || "Official Provider Discovery",
          liveShowtimesSupported: false,
          liveTicketInventorySupported: false,
          theatres: theatres.slice(0, 8)
        })
        .catch(() => null);

      if (activeSupabase && theatres.length > 0) {
        await activeSupabase
          .persistCinemaResults({
            city,
            dateIso: dateRes.isoDate,
            theatres: theatres.slice(0, 8),
            source: theatreSource || "Official Provider Discovery"
          })
          .catch(() => null);
      }

      return {
        ok: true,
        source: theatreSource || "Official Provider Discovery",
        verificationStatus:
          theatres.length > 0
            ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        liveShowtimesSupported: false,
        liveTicketInventorySupported: false,
        missingLiveShowtimes: true,
        lastCheckedAt: timestamp.iso,
        city,
        movieName: movieName || null,
        theatreChain: theatreChain || null,
        dateIso: dateRes.isoDate,
        dateReadable: dateRes.readableDate,
        theatres,
        officialUrls: urls,
        note:
          "Google Places provides cinema locations, addresses, ratings, phones, websites, and Google Maps links—NOT live cinema showtimes or ticket inventory. An authorized ticketing partner API is required for live showtimes and seat booking.",
        richPayload: {
          bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
          verificationStatus:
            theatres.length > 0
              ? DATA_VERIFICATION_STATUS.PROVIDER_REPORTED
              : DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          theatres,
          providerAction: {
            label: `Open ${theatreChain || "Cinema"} Listings`,
            url: urls.preferredUrl,
            provider: /pvr|inox/i.test(theatreChain) ? "PVR INOX" : "BookMyShow"
          }
        }
      };
    },

    async getMovieShowtimes(args = {}) {
      const theatreId = coerceOptionalString(args.theatreId || args.theatreName);
      const movieId = coerceOptionalString(args.movieId || args.movieName);
      const city = coerceOptionalString(args.city) || "Chennai";
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }
      if (!theatreId && !movieId) {
        return {
          ok: false,
          error: "MISSING_SHOWTIME_PARAMS",
          message: "Please specify the movie or theatre to check verified showtimes."
        };
      }

      const timestamp = buildVerifiedTimestamp(nowProvider);
      const urls = buildOfficialMovieSearchUrls({
        city,
        movie: movieId,
        theatreChain: theatreId,
        dateIso: dateRes.isoDate
      });

      try {
        if (theatreId && movieId) {
          const partner = await callAuthorizedMoviePartner(
            env,
            "/movies/showtimes",
            { theatreId, movieId, city, date: dateRes.isoDate },
            fetchImpl,
            timeoutMs
          );
          if (partner.configured && partner.ok && Array.isArray(partner.data?.showtimes)) {
            const showtimes = partner.data.showtimes.map(normalizePartnerShowtime);
            return {
              ok: true,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              liveShowtimesSupported: true,
              liveTicketInventorySupported: true,
              lastCheckedAt: timestamp.iso,
              theatreId,
              movieId,
              city,
              dateIso: dateRes.isoDate,
              dateReadable: dateRes.readableDate,
              showtimes,
              officialUrls: urls,
              richPayload: {
                bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
                verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
                lastCheckedAt: timestamp.istLabel,
                showtimes
              }
            };
          }
        }
      } catch {
        // Fall through cleanly
      }

      // Honest refusal without unapproved scrapers or guessed showtimes
      return {
        ok: true,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        liveShowtimesSupported: false,
        liveTicketInventorySupported: false,
        missingProvider: true,
        missingLiveShowtimes: true,
        lastCheckedAt: timestamp.iso,
        theatreId,
        movieId,
        city,
        dateIso: dateRes.isoDate,
        dateReadable: dateRes.readableDate,
        showtimes: [],
        officialUrls: urls,
        message: `Live showtime slots and ticket inventory for "${movieId || "this movie"}" at "${theatreId || city}" on ${dateRes.readableDate} cannot be verified without an authorized ticketing partner API (MOVIE_PROVIDER_API_URL / MOVIE_PROVIDER_API_KEY). Google Places only provides cinema locations and metadata, not live showtimes. Open the official provider page to view live showtimes.`,
        richPayload: {
          bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          providerAction: {
            label: "Check Live Showtimes on Official Site",
            url: urls.preferredUrl,
            provider: /pvr|inox/i.test(theatreId) ? "PVR INOX" : "BookMyShow"
          }
        }
      };
    },

    async getCinemaAvailability(args = {}) {
      return service.searchTheatres(args);
    },

    /**
     * Composed movie flow: theatres currently running <movie> in <city>
     * with their real upcoming showtimes (partner feed), filtered to future
     * shows and sorted by next show. Without a partner feed it delegates to
     * searchMovies (Feed-B District/Google discovery) and honestly reports
     * showtimes as unavailable — never invents times, theatres or prices.
     */
    async listTheatresWithShowtimes(args = {}) {
      let city = coerceOptionalString(args.city);
      let stateMovieName = "";
      if ((!city || !(args.movieName || args.movie)) && selectionStateStore) {
        const state = await selectionStateStore.get(profileId).catch(() => null);
        const ctx = state?.movieContext;
        if (ctx) {
          city = city || coerceOptionalString(ctx.city);
          stateMovieName = coerceOptionalString(ctx.movieName);
          if (!args.date && ctx.date) args = { ...args, date: ctx.date };
        }
      }
      if (!city) {
        return {
          ok: false,
          error: "MISSING_CITY",
          message: "Please tell me the city to list theatres and showtimes in."
        };
      }
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      if (!dateRes.ok) {
        return { ok: false, error: dateRes.error, message: dateRes.message };
      }
      const movieName =
        coerceOptionalString(args.movieName || args.movie) || stateMovieName;
      const theatreChain = coerceOptionalString(args.theatreChain || args.chain);
      const locality = coerceOptionalString(args.locality);
      const timestamp = buildVerifiedTimestamp(nowProvider);
      const urls = buildOfficialMovieSearchUrls({
        city,
        movie: movieName,
        theatreChain,
        dateIso: dateRes.isoDate
      });

      try {
        const theatresRes = await callAuthorizedMoviePartner(
          env,
          "/theatres/search",
          { city, date: dateRes.isoDate, movieName, theatreChain, locality },
          fetchImpl,
          timeoutMs
        );
        if (theatresRes.configured && theatresRes.ok && Array.isArray(theatresRes.data?.theatres)) {
          const nowIstTime = new Date(nowProvider().getTime()).toLocaleTimeString("en-GB", {
            timeZone: "Asia/Kolkata",
            hour: "2-digit",
            minute: "2-digit",
            hour12: false
          });
          const todayIstIso = new Date(nowProvider().getTime()).toLocaleDateString("en-CA", {
            timeZone: "Asia/Kolkata"
          });
          const isToday = dateRes.isoDate === todayIstIso;
          const theatresOut = [];
          const flatShowtimes = [];
          for (const t of theatresRes.data.theatres.slice(0, 6)) {
            const theatreId = coerceOptionalString(t.theatreId || t.id || t.name);
            if (!theatreId) continue;
            const showsRes = await callAuthorizedMoviePartner(
              env,
              "/movies/showtimes",
              { theatreId, movieId: movieName, city, date: dateRes.isoDate },
              fetchImpl,
              timeoutMs
            );
            if (!showsRes.configured || !showsRes.ok || !Array.isArray(showsRes.data?.showtimes)) continue;
            const normalized = showsRes.data.showtimes.map(normalizePartnerShowtime);
            const upcoming = normalized.filter((s) => {
              if (!isToday) return true;
              const m = String(s.showtime || "").match(/^(\d{1,2}):(\d{2})$/);
              if (!m) return true; // unparseable formats are kept, labelled by provider
              return `${m[1].padStart(2, "0")}:${m[2]}` >= nowIstTime;
            });
            if (upcoming.length === 0) continue;
            const prices = upcoming.map((s) => s.startingPrice).filter((v) => typeof v === "number");
            theatresOut.push({
              ...t,
              theatreId,
              showtimes: upcoming.map((s) => s.showtime).filter(Boolean),
              startingPrice: prices.length ? Math.min(...prices) : null,
              _nextShowtime: upcoming[0].showtime || ""
            });
            for (const s of upcoming) flatShowtimes.push({ ...s, theatreId });
          }
          theatresOut.sort((a, b) => String(a._nextShowtime).localeCompare(String(b._nextShowtime)));
          for (const t of theatresOut) delete t._nextShowtime;
          return {
            ok: true,
            source: "Authorized Movie Partner",
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            liveShowtimesSupported: true,
            liveTicketInventorySupported: true,
            lastCheckedAt: timestamp.iso,
            city,
            dateIso: dateRes.isoDate,
            dateReadable: dateRes.readableDate,
            movieName: movieName || null,
            theatres: theatresOut,
            showtimes: flatShowtimes,
            officialUrls: urls,
            richPayload: {
              bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              theatres: theatresOut,
              showtimes: flatShowtimes,
              providerAction: {
                label: "Browse on Official Provider",
                url: urls.preferredUrl,
                provider: theatreChain || "BookMyShow / PVR"
              }
            }
          };
        }
      } catch {
        // Fall through to discovery delegation below
      }

      // Feed-B District tier: real theatre pages with per-movie showtime
      // chips (BookMyShow automation is Cloudflare-blocked from here, so
      // District is the live source; nothing is fabricated when absent).
      try {
        const feed = await fetchFeedBShowtimes({
          env,
          fetchImpl,
          city,
          movieName,
          date: dateRes.isoDate,
          timeoutMs
        });
        const feedTheatres = Array.isArray(feed?.theatres) ? feed.theatres : [];
        if (feedTheatres.length > 0) {
          const nowIst = new Date(nowProvider().getTime());
          const todayIstIso = nowIst.toLocaleDateString("en-CA", { timeZone: "Asia/Kolkata" });
          const isToday = dateRes.isoDate === todayIstIso;
          const nowMins = (() => {
            const parts = nowIst.toLocaleTimeString("en-GB", {
              timeZone: "Asia/Kolkata", hour: "2-digit", minute: "2-digit", hour12: false
            }).split(":");
            return Number(parts[0]) * 60 + Number(parts[1]);
          })();
          const toMins = (t) => {
            const m = String(t || "").match(/^(\d{1,2}):(\d{2})\s*(AM|PM)$/i);
            if (!m) return null;
            let h = Number(m[1]) % 12;
            if (/pm/i.test(m[3])) h += 12;
            return h * 60 + Number(m[2]);
          };
          const theatresOut = [];
          const flatShowtimes = [];
          for (const th of feedTheatres) {
            const theatreUrl = coerceOptionalString(th.theatreUrl);
            for (const show of Array.isArray(th.shows) ? th.shows : []) {
              const allTimes = (Array.isArray(show.times) ? show.times : [])
                .map((t) => coerceOptionalString(t))
                .filter(Boolean);
              const times = isToday
                ? allTimes.filter((t) => {
                    const mins = toMins(t);
                    return mins === null || mins >= nowMins;
                  })
                : allTimes;
              if (times.length === 0) continue;
              theatresOut.push({
                theatreId: coerceOptionalString(th.theatre) || theatreUrl,
                name: coerceOptionalString(th.theatre) || "Theatre",
                city,
                movieName: coerceOptionalString(show.movie) || movieName || null,
                language: coerceOptionalString(show.language) || null,
                format: coerceOptionalString(show.format) || null,
                showtimes: times,
                startingPrice: null,
                bookingUrl: theatreUrl || null
              });
              for (const time of times) {
                flatShowtimes.push({
                  showId: `district|${time}|${show.movie}|${theatreUrl}`,
                  theatreId: coerceOptionalString(th.theatre) || theatreUrl,
                  movieName: coerceOptionalString(show.movie) || movieName || null,
                  showtime: time,
                  language: coerceOptionalString(show.language) || null,
                  format: coerceOptionalString(show.format) || null,
                  startingPrice: null,
                  bookingUrl: theatreUrl || null
                });
              }
            }
          }
          if (theatresOut.length > 0) {
            for (const t of theatresOut) t.showtimes.sort();
            // Honest date labelling: if District's date chip didn't switch,
            // these are today's shows — say so instead of misdating them.
            const dateNotApplied = feed.dateApplied === false && !isToday;
            const effectiveDateIso = dateNotApplied ? todayIstIso : dateRes.isoDate;
            const effectiveReadable = dateNotApplied
              ? new Date(nowProvider().getTime()).toLocaleDateString("en-IN", {
                  timeZone: "Asia/Kolkata",
                  day: "numeric",
                  month: "long",
                  year: "numeric"
                })
              : dateRes.readableDate;
            return {
              ok: true,
              source: "Feed-B (District local browser)",
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              liveShowtimesSupported: true,
              liveTicketInventorySupported: true,
              lastCheckedAt: timestamp.iso,
              city,
              dateIso: effectiveDateIso,
              dateReadable: effectiveReadable,
              requestedDateIso: dateRes.isoDate,
              dateApplied: !dateNotApplied,
              movieName: movieName || null,
              theatres: theatresOut,
              showtimes: flatShowtimes,
              officialUrls: urls,
              message: dateNotApplied
                ? `District's date picker didn't switch, so these are today's (${effectiveReadable}) live showtimes — open District to pick ${dateRes.readableDate}. Tap a showtime to see its real seat layout.`
                : "Here are live District showtimes. Tap a showtime to see its real seat layout; BookMyShow currently blocks automated access, so District is the live source.",
              richPayload: {
                bookingState: BOOKING_STATES.RESULTS_AVAILABLE,
                verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
                lastCheckedAt: timestamp.istLabel,
                theatres: theatresOut,
                showtimes: flatShowtimes,
                providerAction: {
                  label: "Open on District",
                  url: urls.preferredUrl,
                  provider: "District"
                }
              }
            };
          }
        }
      } catch {
        // Fall through to discovery delegation below
      }

      const delegated = await service.searchMovies(args);
      return {
        ...delegated,
        theatres: [],
        showtimes: [],
        liveShowtimesSupported: false,
        liveTicketInventorySupported: false,
        message:
          "I couldn't load live showtimes right now (BookMyShow blocks automated access and District returned no showtimes for this search). I can show currently listed movies and open District/BookMyShow for exact showtimes and ticket prices."
      };
    },

    async getMovieSeatAvailability(args = {}) {
      const showId = coerceOptionalString(args.showId);
      const ticketCount = coerceOptionalNumber(args.ticketCount || args.tickets) || 2;
      const adjacentPreferred = args.adjacentPreferred !== false;
      const bookingUrl =
        coerceOptionalString(args.bookingUrl) ||
        buildOfficialMovieSearchUrls({
          city: coerceOptionalString(args.city) || "Chennai",
          movie: coerceOptionalString(args.movieName),
          theatreChain: coerceOptionalString(args.theatreName)
        }).preferredUrl;
      const timestamp = buildVerifiedTimestamp(nowProvider);

      // District live tier: showIds from listTheatresWithShowtimes encode
      // district|<time>|<movie>|<theatreUrl>; the app sends them back in
      // "Check seats for show <showId> at <time>".
      const districtShow = (() => {
        const fromShowId = showId.match(
          /^district\|(\d{1,2}:\d{2}\s*(?:AM|PM))\|([^|]+)\|(\S+)$/i
        );
        if (fromShowId) {
          return {
            time: fromShowId[1].trim(),
            movieName: fromShowId[2].trim(),
            theatreUrl: fromShowId[3].trim()
          };
        }
        const url = coerceOptionalString(args.theatreUrl || args.bookingUrl);
        const time = coerceOptionalString(args.showtime || args.time);
        if (url.includes("district.in") && time) {
          return {
            time,
            movieName: coerceOptionalString(args.movieName || args.movie),
            theatreUrl: url
          };
        }
        return null;
      })();
      if (districtShow) {
        const feed = await fetchFeedBMovieSeatmap({
          env,
          fetchImpl,
          theatreUrl: districtShow.theatreUrl,
          movieName: districtShow.movieName,
          time: districtShow.time,
          timeoutMs
        });
        if (feed?.seats?.length) {
          const seats = feed.seats
            .map((s) => ({
              row: coerceOptionalString(s?.row) || "",
              seatNumber: coerceOptionalString(s?.seatNumber) || "",
              column: coerceOptionalNumber(s?.column) || 0,
              category: coerceOptionalString(s?.category) || "Standard",
              price: coerceOptionalNumber(s?.price),
              status: coerceOptionalString(s?.status) || "OCCUPIED"
            }))
            .filter((s) => s.seatNumber);
          const availableCount = seats.filter((s) => s.status === "AVAILABLE").length;
          const adjacentOptions = adjacentPreferred
            ? findAdjacentAvailableSeats(seats, ticketCount)
            : [];
          const seatMap = {
            showId:
              showId ||
              `district|${districtShow.time}|${districtShow.movieName}|${districtShow.theatreUrl}`,
            movieName: feed.movieName || districtShow.movieName || null,
            theatreName: feed.theatreName || coerceOptionalString(args.theatreName) || null,
            showtime: districtShow.time,
            seatMapSupported: true,
            totalSeats: seats.length,
            availableSeatsCount: availableCount,
            requestedTickets: ticketCount,
            reclinerAvailable: seats.some(
              (s) => s.status === "AVAILABLE" && /recliner/i.test(s.category)
            ),
            adjacentOptions,
            seats,
            screenshotBase64: feed.screenshotBase64 || null,
            screenshotMime: feed.screenshotMime || "image/jpeg",
            bookingUrl: feed.url || districtShow.theatreUrl
          };
          if (selectionStateStore) {
            await selectionStateStore
              .update(profileId, {
                movieContext: {
                  movieName: seatMap.movieName,
                  theatreName: seatMap.theatreName,
                  showtime: districtShow.time,
                  theatreUrl: districtShow.theatreUrl,
                  city: coerceOptionalString(args.city) || null
                }
              })
              .catch(() => null);
          }
          return {
            ok: true,
            source: "Feed-B (District local browser)",
            verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
            lastCheckedAt: timestamp.iso,
            seatMapSupported: true,
            seatMap,
            adjacentOptions,
            richPayload: {
              bookingState: BOOKING_STATES.SELECTION_MADE,
              verificationStatus: DATA_VERIFICATION_STATUS.PROVIDER_REPORTED,
              lastCheckedAt: timestamp.istLabel,
              movieSeatMap: seatMap,
              providerAction: {
                label: "Continue Booking on District",
                url: seatMap.bookingUrl,
                provider: "District"
              }
            }
          };
        }
        // Feed-B couldn't load seats: fall through to honest unavailable.
      }

      if (!showId) {
        return {
          ok: false,
          error: "MISSING_SHOW_ID",
          message: "Please select a specific showtime first so I can check live seat availability."
        };
      }

      try {
        const partner = await callAuthorizedMoviePartner(
          env,
          "/movies/seats",
          { showId, ticketCount },
          fetchImpl,
          timeoutMs
        );
        if (partner.configured && partner.ok && Array.isArray(partner.data?.seats)) {
          const seats = partner.data.seats;
          const availableCount = seats.filter((s) => s.status === "AVAILABLE").length;
          const adjacentOptions = adjacentPreferred
            ? findAdjacentAvailableSeats(seats, ticketCount)
            : [];

          const seatMap = {
            showId,
            movieName: coerceOptionalString(partner.data.movieName || args.movieName) || null,
            theatreName: coerceOptionalString(partner.data.theatreName || args.theatreName) || null,
            showtime: coerceOptionalString(partner.data.showtime || args.showtime) || null,
            seatMapSupported: true,
            totalSeats: seats.length,
            availableSeatsCount: availableCount,
            requestedTickets: ticketCount,
            reclinerAvailable: seats.some(
              (s) => s.status === "AVAILABLE" && /recliner/i.test(String(s.category || ""))
            ),
            adjacentOptions,
            seats,
            bookingUrl
          };

          return {
            ok: true,
            verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
            lastCheckedAt: timestamp.iso,
            seatMapSupported: true,
            seatMap,
            adjacentOptions,
            richPayload: {
              bookingState: BOOKING_STATES.SELECTION_MADE,
              verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
              lastCheckedAt: timestamp.istLabel,
              movieSeatMap: seatMap
            }
          };
        }
      } catch {
        // Fall through cleanly
      }

      return {
        ok: true,
        verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
        lastCheckedAt: timestamp.iso,
        showId,
        seatMapSupported: false,
        missingProvider: true,
        seatMap: null,
        adjacentOptions: [],
        bookingUrl,
        message:
          "Live seat-level availability and exact seat maps cannot be fetched directly because BookMyShow and PVR INOX do not expose an open consumer seat-map API without partner credentials. Please open the official booking page to view real seats and pick adjacent seats safely.",
        richPayload: {
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          lastCheckedAt: timestamp.istLabel,
          providerAction: {
            label: "Select Seats on Official Booking Page",
            url: bookingUrl,
            provider: /pvr/i.test(bookingUrl) ? "PVR INOX" : "BookMyShow"
          }
        }
      };
    },

    async validateMovieSeatSelection(args = {}) {
      const showId = coerceOptionalString(args.showId);
      const selectedSeats = Array.isArray(args.seats)
        ? args.seats.map((s) => coerceOptionalString(s)).filter(Boolean)
        : [];
      if (!showId || selectedSeats.length === 0) {
        return {
          ok: false,
          error: "MISSING_SEATS",
          message: "Please select seats and a showtime to validate availability."
        };
      }

      const fresh = await service.getMovieSeatAvailability({
        showId,
        ticketCount: selectedSeats.length,
        bookingUrl: args.bookingUrl
      });

      if (!fresh.seatMapSupported || !fresh.seatMap) {
        return {
          ok: false,
          error: "SEAT_VALIDATION_UNAVAILABLE",
          verificationStatus: DATA_VERIFICATION_STATUS.UNAVAILABLE,
          bookingUrl: fresh.bookingUrl,
          message:
            "Seat availability could not be verified live without an authorized seat-map feed. Please verify and complete seat selection on the official booking page."
        };
      }

      const seatLookup = new Map(fresh.seatMap.seats.map((s) => [s.seatNumber.toUpperCase(), s]));
      const unavailable = selectedSeats.filter((code) => {
        const entry = seatLookup.get(code.toUpperCase());
        return !entry || entry.status !== "AVAILABLE";
      });

      if (unavailable.length > 0) {
        return {
          ok: false,
          error: "SEATS_NO_LONGER_AVAILABLE",
          unavailableSeats: unavailable,
          verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
          message: `Seats ${unavailable.join(", ")} are no longer available. Please choose different seats.`
        };
      }

      const matched = selectedSeats.map((code) => seatLookup.get(code.toUpperCase()));
      const ticketSubtotal = matched.reduce((sum, s) => sum + (Number(s.price) || 0), 0);

      return {
        ok: true,
        validated: true,
        bookingState: BOOKING_STATES.AVAILABILITY_RECHECKED,
        verificationStatus: DATA_VERIFICATION_STATUS.LIVE_VERIFIED,
        lastCheckedAt: fresh.lastCheckedAt,
        showId,
        selectedSeats: matched.map((s) => s.seatNumber),
        category: matched[0]?.category || "Standard",
        ticketPricePerSeat: matched[0]?.price ?? null,
        ticketSubtotal: ticketSubtotal > 0 ? ticketSubtotal : null
      };
    },

    async getMovieBookingDetails(args = {}) {
      const movieName = coerceOptionalString(args.movieName || args.movie);
      const city = coerceOptionalString(args.city) || "Chennai";
      const theatreName = coerceOptionalString(args.theatreName || args.theatre);
      const dateRes = resolveAsiaKolkataDate(args.date, nowProvider);
      const showtime = coerceOptionalString(args.showtime) || null;
      const tickets = coerceOptionalNumber(args.tickets || args.ticketCount) || 2;
      const seats = Array.isArray(args.seats)
        ? args.seats.map((s) => coerceOptionalString(s)).filter(Boolean)
        : [];
      const seatCategory = coerceOptionalString(args.category) || null;
      const ticketPrice = coerceOptionalNumber(args.ticketPrice);
      const convenienceFee = coerceOptionalNumber(args.convenienceFee);
      const taxes = coerceOptionalNumber(args.taxes);
      const totalAmount =
        ticketPrice !== null && convenienceFee !== null
          ? Number((ticketPrice * tickets + convenienceFee + (taxes || 0)).toFixed(2))
          : null;

      const urls = buildOfficialMovieSearchUrls({
        city,
        movie: movieName,
        theatreChain: theatreName,
        dateIso: dateRes.ok ? dateRes.isoDate : ""
      });
      const bookingUrl = coerceOptionalString(args.bookingUrl) || urls.preferredUrl;
      const provider =
        coerceOptionalString(args.provider) ||
        (/pvr|inox/i.test(theatreName || bookingUrl) ? "PVR INOX" : "BookMyShow");
      const timestamp = buildVerifiedTimestamp(nowProvider);

      const summary = {
        serviceType: "movie",
        provider,
        movieName: movieName || "Selected on provider",
        city,
        theatreName: theatreName || "Selected on provider",
        date: dateRes.ok ? dateRes.readableDate : coerceOptionalString(args.date),
        showtime: showtime || "Select on provider page",
        tickets,
        seats,
        seatCategory: seatCategory || (seats.length > 0 ? "Verified category" : "Select on provider"),
        ticketPrice: ticketPrice !== null ? ticketPrice : null,
        fees: convenienceFee !== null ? convenienceFee : null,
        taxes: taxes !== null ? taxes : null,
        totalAmount,
        currency: "INR",
        verificationStatus:
          seats.length > 0 && ticketPrice !== null
            ? DATA_VERIFICATION_STATUS.LIVE_VERIFIED
            : DATA_VERIFICATION_STATUS.UNAVAILABLE,
        bookingUrl,
        bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
        confirmationPrompt: "Would you like me to continue to the official booking page?"
      };

      return {
        ok: true,
        bookingSummary: summary,
        richPayload: {
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          verificationStatus: summary.verificationStatus,
          lastCheckedAt: timestamp.istLabel,
          bookingSummary: summary
        }
      };
    },

    async openMovieBooking(args = {}) {
      if (args.confirmed !== true) {
        return {
          ok: false,
          error: "CONFIRMATION_REQUIRED",
          bookingState: BOOKING_STATES.AWAITING_USER_CONFIRMATION,
          message:
            "Please confirm first: would you like me to continue to the official booking page?"
        };
      }

      const city = coerceOptionalString(args.city) || "Chennai";
      const movieName = coerceOptionalString(args.movieName || args.movie);
      const theatreName = coerceOptionalString(args.theatreName || args.theatre);
      const urls = buildOfficialMovieSearchUrls({ city, movie: movieName, theatreChain: theatreName });
      const targetUrl = coerceOptionalString(args.bookingUrl) || urls.preferredUrl;

      return {
        ok: true,
        bookingState: BOOKING_STATES.OPENING_PROVIDER,
        provider: /pvr|inox/i.test(targetUrl) ? "PVR INOX" : "BookMyShow",
        bookingUrl: targetUrl,
        message:
          "Opening the official booking page. Please complete your login, OTP verification, and payment directly with the provider. I will not claim booking success until you verify it.",
        richPayload: {
          bookingState: BOOKING_STATES.OPENING_PROVIDER,
          providerAction: {
            label: "Continue to Official Booking Page",
            url: targetUrl,
            autoOpen: true,
            provider: /pvr|inox/i.test(targetUrl) ? "PVR INOX" : "BookMyShow"
          }
        }
      };
    }
  };
  return service;
}
