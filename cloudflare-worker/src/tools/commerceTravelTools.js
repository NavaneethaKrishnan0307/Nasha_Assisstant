import { createAccountConnectionStore } from "../services/accountConnectionStore.js";
import { getMissingProviderReport } from "../services/apifyActorRegistry.js";
import { createApifyClient } from "../services/apifyClient.js";
import { createBusService } from "../services/busService.js";
import {
  createChennaiSuburbanService,
  isPureChennaiSuburbanPair
} from "../services/chennaiSuburbanService.js";
import { createEightActorsService } from "../services/eightActorsService.js";
import { createFoodDeliveryService } from "../services/foodDeliveryService.js";
import { createMovieService } from "../services/movieService.js";
import { createPriceHistoryStore } from "../services/priceHistoryStore.js";
import { createProductSearchService } from "../services/productSearchService.js";
import { createSelectionStateStore } from "../services/selectionStateStore.js";
import { getAllProviderDefinitions, getProviderDefinition } from "../services/providerRegistry.js";
import { createQuickCommerceService } from "../services/quickCommerceService.js";
import { createSearchStorageStore } from "../services/searchStorageStore.js";
import { createShoppingService } from "../services/shoppingService.js";
import { createOrdersService } from "../services/ordersService.js";
import { createTrainService } from "../services/trainService.js";
import { sanitizeToolArguments } from "../utils.js";

export function createCommerceTravelTools({
  fetchImpl = fetch,
  env = {},
  nowProvider = () => new Date(),
  timeoutMs = 8000,
  webSearchTool = null,
  preferenceStore = null,
  accountStore = null,
  profileId = "default",
  apifyClient = null,
  priceHistoryStore = null,
  storageStore = null,
  eightActorsService = null,
  cache = null,
  waitUntil = null,
  directArgsProvider = null
} = {}) {
  const activeStorageStore =
    storageStore ||
    createSearchStorageStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeAccountStore =
    accountStore ||
    createAccountConnectionStore({
      kv: env?.USER_PREFERENCES_KV || null,
      env,
      nowProvider
    });
  const activeApifyClient =
    apifyClient ||
    createApifyClient({
      env,
      fetchImpl,
      cache,
      waitUntil,
      nowProvider,
      storageStore: activeStorageStore
    });
  const activeEightActorsService =
    eightActorsService ||
    createEightActorsService({
      fetchImpl,
      env,
      nowProvider,
      timeoutMs: Math.max(timeoutMs, 15_000),
      apifyClient: activeApifyClient,
      storageStore: activeStorageStore,
      cache,
      waitUntil
    });
  const activePriceHistoryStore =
    priceHistoryStore ||
    createPriceHistoryStore({
      kv: env?.USER_PREFERENCES_KV || null,
      nowProvider
    });
  const selectionStateStore = createSelectionStateStore({
    kv: env?.USER_PREFERENCES_KV || null,
    nowProvider
  });
  const movieService = createMovieService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs,
    profileId,
    selectionStateStore,
    webSearchTool,
    apifyClient: activeApifyClient,
    storageStore: activeStorageStore,
    cache,
    waitUntil
  });
  const trainService = createTrainService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs,
    webSearchTool,
    apifyClient: activeApifyClient,
    storageStore: activeStorageStore,
    cache,
    waitUntil
  });
  const chennaiSuburbanService = createChennaiSuburbanService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs: Math.max(timeoutMs, 10000),
    apifyClient: activeApifyClient,
    kv: env?.USER_PREFERENCES_KV || null,
    cache,
    waitUntil
  });
  const busService = createBusService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs,
    profileId,
    selectionStateStore,
    webSearchTool,
    apifyClient: activeApifyClient,
    storageStore: activeStorageStore,
    cache,
    waitUntil
  });
  const shoppingService = createShoppingService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs,
    webSearchTool,
    apifyClient: activeApifyClient,
    priceHistoryStore: activePriceHistoryStore,
    cache,
    waitUntil
  });
  const ordersService = createOrdersService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs
  });
  const quickCommerceService = createQuickCommerceService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs,
    webSearchTool,
    preferenceStore,
    profileId,
    selectionStateStore,
    apifyClient: activeApifyClient,
    priceHistoryStore: activePriceHistoryStore,
    cache,
    waitUntil
  });
  const productSearchService = createProductSearchService({
    env,
    fetchImpl,
    timeoutMs: Math.max(timeoutMs, 20_000),
    nowProvider,
    profileId
  });
  const foodDeliveryService = createFoodDeliveryService({
    fetchImpl,
    env,
    nowProvider,
    timeoutMs,
    webSearchTool,
    preferenceStore,
    profileId,
    apifyClient: activeApifyClient,
    storageStore: activeStorageStore,
    cache,
    waitUntil
  });

  // Query guard: LLMs sometimes rewrite the product ("motorola edge 70 pro"
  // became "Motorola Edge 50 Pro" in tool args, verified live). When the
  // model-generated query contains numeric tokens absent from the user's
  // own message (via direct-args extraction), trust the user's numbers.
  const QUERY_GUARD_TOOLS = new Set([
    "searchAmazonProducts",
    "searchFlipkartProducts",
    "searchMyntraProducts",
    "searchMeeshoProducts",
    "compareProductPrices",
    "compareGroceryPrices",
    "searchZeptoProducts",
    "searchBlinkitProducts",
    "searchInstamartProducts",
    "searchProductPrices",
    "prepareProductPurchase",
    "getPriceHistory"
  ]);
  const wrap = (fn, toolName = "") => async (rawArgs) => {
    const args = sanitizeToolArguments(rawArgs);
    if (toolName && QUERY_GUARD_TOOLS.has(toolName) && directArgsProvider && args && typeof args === "object") {
      try {
        const direct = directArgsProvider(toolName) || {};
        const directQuery = typeof direct.query === "string" ? direct.query.trim() : "";
        const llmQuery = typeof args.query === "string" ? args.query.trim() : "";
        if (directQuery && llmQuery) {
          const nums = (s) => new Set(String(s).match(/\d+/g) || []);
          const directNums = nums(directQuery);
          const hallucinated = [...nums(llmQuery)].some((n) => !directNums.has(n));
          if (hallucinated) args.query = directQuery;
        }
      } catch {
        // Guard is best-effort; fall through with model args.
      }
    }
    return fn(args);
  };

  return [
    // -------- Module 1: Movie Tickets (8 tools) --------
    {
      name: "searchMovies",
      description:
        "Search currently listed movies by city, date (Asia/Kolkata), movie name, theatre chain (such as PVR), language, format, or locality for assisted booking.",
      parameters: {
        type: "object",
        properties: {
          city: { type: "string", description: "City name, e.g., Chennai" },
          date: { type: "string", description: "Show date, e.g., 8 December or YYYY-MM-DD" },
          movieName: { type: "string", description: "Optional movie title" },
          theatreChain: { type: "string", description: "Optional theatre chain, e.g., PVR, INOX" },
          language: { type: "string", description: "Optional movie language" },
          format: { type: "string", description: "Optional format such as 2D, 3D, IMAX" },
          locality: { type: "string", description: "Optional cinema locality" },
          ticketCount: { type: "number", description: "Number of tickets (default 2 if with partner)" }
        },
        required: ["city"]
      },
      function: wrap(movieService.searchMovies)
    },
    {
      name: "searchTheatres",
      description:
        "Search cinemas and theatres in a city for a movie, theatre chain, locality, and date.",
      parameters: {
        type: "object",
        properties: {
          city: { type: "string", description: "City name" },
          date: { type: "string", description: "Show date" },
          movieName: { type: "string", description: "Optional movie name" },
          theatreChain: { type: "string", description: "Preferred chain such as PVR" },
          locality: { type: "string", description: "Optional locality" }
        },
        required: ["city"]
      },
      function: wrap(movieService.searchTheatres)
    },
    {
      name: "getMovieShowtimes",
      description:
        "Retrieve verified BookMyShow showtimes and ticket price categories for a movie or theatre in a city and date. Never fabricates showtimes.",
      parameters: {
        type: "object",
        properties: {
          theatreId: { type: "string", description: "Optional theatre ID or name" },
          movieId: { type: "string", description: "Movie ID or title" },
          city: { type: "string", description: "City name, e.g., Chennai" },
          date: { type: "string", description: "Show date" }
        },
        required: ["city"]
      },
      function: wrap(movieService.getMovieShowtimes)
    },
    {
      name: "listMovieTheatresAndShowtimes",
      description:
        "List theatres currently running a movie in a city with their upcoming showtimes (today filtered to future shows, sorted by next show). Use for 'book a ticket for <movie>', 'what are showtimes for <movie>' when no specific theatre is named. Never fabricates showtimes or prices; without a ticketing partner feed it returns movie listings with showtimes marked unavailable.",
      parameters: {
        type: "object",
        properties: {
          movieName: { type: "string", description: "Movie title, e.g. Pushpa 2" },
          city: { type: "string", description: "City name, e.g., Chennai" },
          date: { type: "string", description: "Show date (today/tomorrow/ISO)" },
          theatreChain: { type: "string" },
          locality: { type: "string" }
        },
        required: ["city"]
      },
      function: wrap(movieService.listTheatresWithShowtimes)
    },
    {
      name: "getCinemaAvailability",
      description: "Check cinema availability for a movie and date in a city.",
      parameters: {
        type: "object",
        properties: {
          city: { type: "string" },
          date: { type: "string" },
          movieName: { type: "string" },
          theatreChain: { type: "string" }
        },
        required: ["city"]
      },
      function: wrap(movieService.getCinemaAvailability)
    },
    {
      name: "getMovieSeatAvailability",
      description:
        "Fetch live movie seat map and identify adjacent available seats. District showtimes carry showId 'district|<time>|<movie>|<theatreUrl>' — pass it through verbatim and the real District seat layout (structured seats + screenshot) is loaded via Feed-B. Partner showIds use the authorized provider.",
      parameters: {
        type: "object",
        properties: {
          showId: { type: "string", description: "Show identifier" },
          ticketCount: { type: "number", description: "Number of seats needed" },
          adjacentPreferred: { type: "boolean", description: "Whether seats should be together" },
          movieName: { type: "string" },
          theatreName: { type: "string" },
          showtime: { type: "string" },
          city: { type: "string" },
          bookingUrl: { type: "string" }
        },
        required: ["showId"]
      },
      function: wrap(movieService.getMovieSeatAvailability)
    },
    {
      name: "validateMovieSeatSelection",
      description: "Re-validate selected movie seat numbers against live provider availability before checkout.",
      parameters: {
        type: "object",
        properties: {
          showId: { type: "string" },
          seats: { type: "array", items: { type: "string" } },
          bookingUrl: { type: "string" }
        },
        required: ["showId", "seats"]
      },
      function: wrap(movieService.validateMovieSeatSelection)
    },
    {
      name: "getMovieBookingDetails",
      description:
        "Prepare a clear assisted-booking summary with movie, theatre, date, showtime, seats, verified price/fees breakdown, and official booking URL.",
      parameters: {
        type: "object",
        properties: {
          movieName: { type: "string" },
          city: { type: "string" },
          theatreName: { type: "string" },
          date: { type: "string" },
          showtime: { type: "string" },
          tickets: { type: "number" },
          seats: { type: "array", items: { type: "string" } },
          category: { type: "string" },
          ticketPrice: { type: "number" },
          convenienceFee: { type: "number" },
          taxes: { type: "number" },
          bookingUrl: { type: "string" },
          provider: { type: "string" }
        },
        required: ["city"]
      },
      function: wrap(movieService.getMovieBookingDetails)
    },
    {
      name: "openMovieBooking",
      description:
        "Open the official movie booking page ONLY after explicit user confirmation (confirmed=true).",
      parameters: {
        type: "object",
        properties: {
          confirmed: { type: "boolean", description: "Must be true only after user confirms" },
          city: { type: "string" },
          movieName: { type: "string" },
          theatreName: { type: "string" },
          bookingUrl: { type: "string" }
        },
        required: ["confirmed"]
      },
      function: wrap(movieService.openMovieBooking)
    },

    // -------- Module 2: Train Search & Assisted Booking (6 tools) --------
    {
      name: "searchTrains",
      description:
        "Search Indian trains between source and destination stations for a given date.",
      parameters: {
        type: "object",
        properties: {
          source: { type: "string", description: "Source station name or code" },
          destination: { type: "string", description: "Destination station name or code" },
          date: { type: "string", description: "Journey date" },
          travelClass: { type: "string", description: "Optional class such as SL, 3A, 2A, 1A, CC, EC" },
          passengers: { type: "number", description: "Number of passengers" }
        },
        required: ["source", "destination"]
      },
      function: wrap(async (args = {}) => {
        const src = args.source || args.from || "";
        const dst = args.destination || args.to || "";
        if (!args.travelClass && !args.quota && isPureChennaiSuburbanPair(src, dst)) {
          return chennaiSuburbanService.searchChennaiSuburbanTrains({
            originStation: src,
            destinationStation: dst,
            travelDate: args.date,
            departureAfter: args.departureAfter,
            departureBefore: args.departureBefore,
            dayType: args.dayType,
            includeIntermediateStops: args.includeIntermediateStops
          });
        }
        return trainService.searchTrains(args);
      })
    },
    {
      name: "searchChennaiSuburbanTrains",
      description:
        "Search scheduled Chennai Suburban EMU and MRTS local trains between any two Chennai suburban or MRTS stations (South Line Beach-Tambaram-Chengalpattu-Kanchipuram, MRTS Beach-Velachery-St. Thomas Mount, West Line Central-Avadi-Arakkonam-Tiruttani, North Line Central-Gummidipundi-Sullurupeta). Scheduled timings & intermediate stops only (no PNR, live tracking, or ticket booking).",
      parameters: {
        type: "object",
        properties: {
          originStation: { type: "string", description: "Starting Chennai suburban or MRTS station name or code" },
          destinationStation: { type: "string", description: "Destination Chennai suburban or MRTS station name or code" },
          travelDate: { type: "string", description: "Journey date (YYYY-MM-DD, today, tomorrow, or weekday name) in Asia/Kolkata" },
          dayType: { type: "string", description: "AUTO, WEEKDAY, SATURDAY, or SUNDAY" },
          departureAfter: { type: "string", description: "Optional earliest departure time in HH:mm (24h)" },
          departureBefore: { type: "string", description: "Optional latest departure time in HH:mm (24h)" },
          includeIntermediateStops: { type: "boolean", description: "Whether to include intermediate stops" },
          includeAllServices: { type: "boolean", description: "Whether to return all matching scheduled trains" },
          sortBy: { type: "string", description: "departure or arrival" },
          maxResults: { type: "number", description: "Max trains to return" }
        },
        required: ["originStation", "destinationStation"]
      },
      function: wrap(chennaiSuburbanService.searchChennaiSuburbanTrains)
    },
    {
      name: "getChennaiTrainRoute",
      description:
        "Get the complete ordered station route, operating days, and scheduled timings for a specific Chennai Suburban or MRTS train number (e.g., 40501, 41047).",
      parameters: {
        type: "object",
        properties: {
          trainNumber: { type: "string", description: "5-digit suburban/MRTS train number" }
        },
        required: ["trainNumber"]
      },
      function: wrap(chennaiSuburbanService.getChennaiTrainRoute)
    },
    {
      name: "refreshChennaiSuburbanTimetable",
      description:
        "Check official Southern Railway Chennai suburban notices and refresh the verified timetable if new validated schedules are published.",
      parameters: {
        type: "object",
        properties: {
          force: { type: "boolean", description: "Force refresh check" }
        }
      },
      function: wrap(chennaiSuburbanService.refreshChennaiSuburbanTimetable)
    },
    {
      name: "getTrainSchedule",
      description: "Get verified schedule and timings for a specific train number.",
      parameters: {
        type: "object",
        properties: {
          trainNumber: { type: "string", description: "5-digit train number" }
        },
        required: ["trainNumber"]
      },
      function: wrap(trainService.getTrainSchedule)
    },
    {
      name: "getTrainFare",
      description: "Check verified train fare for a train number, route, and class when supported by an authorized rail API.",
      parameters: {
        type: "object",
        properties: {
          trainNumber: { type: "string" },
          source: { type: "string" },
          destination: { type: "string" },
          travelClass: { type: "string" }
        },
        required: ["trainNumber", "source", "destination"]
      },
      function: wrap(trainService.getTrainFare)
    },
    {
      name: "getTrainSeatAvailability",
      description: "Check train seat availability (Confirmed/RAC/Waitlist) for a train, route, date, class, and quota.",
      parameters: {
        type: "object",
        properties: {
          trainNumber: { type: "string" },
          source: { type: "string" },
          destination: { type: "string" },
          date: { type: "string" },
          travelClass: { type: "string" },
          quota: { type: "string" }
        },
        required: ["trainNumber", "source", "destination"]
      },
      function: wrap(trainService.getTrainSeatAvailability)
    },
    {
      name: "getTrainBookingDetails",
      description: "Prepare assisted train booking summary and IRCTC handoff details.",
      parameters: {
        type: "object",
        properties: {
          trainNumber: { type: "string" },
          trainName: { type: "string" },
          source: { type: "string" },
          destination: { type: "string" },
          date: { type: "string" },
          travelClass: { type: "string" },
          passengers: { type: "number" },
          fare: { type: "number" },
          availabilityStatus: { type: "string" },
          bookingUrl: { type: "string" }
        },
        required: ["source", "destination"]
      },
      function: wrap(trainService.getTrainBookingDetails)
    },
    {
      name: "openTrainBooking",
      description: "Open official IRCTC booking page ONLY after explicit user confirmation (confirmed=true).",
      parameters: {
        type: "object",
        properties: {
          confirmed: { type: "boolean" },
          bookingUrl: { type: "string" }
        },
        required: ["confirmed"]
      },
      function: wrap(trainService.openTrainBooking)
    },

    // -------- Module 3: Bus Search & Assisted Booking (6 tools) --------
    {
      name: "searchBuses",
      description:
        "Search buses between two cities for a date with optional filters for bus type, operator, departure time window, max price, and sorting.",
      parameters: {
        type: "object",
        properties: {
          fromCity: { type: "string", description: "Origin city" },
          toCity: { type: "string", description: "Destination city" },
          date: { type: "string", description: "Travel date" },
          busType: { type: "string", description: "Optional AC, Non-AC, Sleeper, Seater" },
          operator: { type: "string", description: "Optional bus operator filter, e.g., IntrCity, VRL" },
          departureWindow: { type: "string", description: "Optional morning, afternoon, evening, night" },
          maxPrice: { type: "number", description: "Optional max ticket fare in INR" },
          sortBy: { type: "string", description: "Optional fare_asc, fare_desc, departure_asc, seats_desc" },
          passengers: { type: "number" }
        },
        required: ["fromCity", "toCity"]
      },
      function: wrap(busService.searchBuses)
    },
    {
      name: "getBusSchedule",
      description: "Retrieve bus timings and operators for a route and date.",
      parameters: {
        type: "object",
        properties: {
          fromCity: { type: "string" },
          toCity: { type: "string" },
          date: { type: "string" }
        },
        required: ["fromCity", "toCity"]
      },
      function: wrap(busService.getBusSchedule)
    },
    {
      name: "getBusSeatLayout",
      description:
        "Show the LIVE redBus seat layout (with screenshot) for a chosen bus. ALWAYS call this when the user asks to see seats, seat layout, or select seats for a bus — pass operator + fromCity + toCity + date (from the earlier search results in conversation) even without a tripId; the Feed-B browser opens that exact bus on redBus and returns real seat numbers, availability, prices and a live screenshot. Never say you cannot show seats.",
      parameters: {
        type: "object",
        properties: {
          tripId: { type: "string", description: "Optional partner tripId when known" },
          operator: { type: "string", description: "Bus operator name exactly as shown in results, e.g. ATS Travels" },
          fromCity: { type: "string" },
          toCity: { type: "string" },
          date: { type: "string", description: "Journey date ISO or 'tomorrow'" },
          bookingUrl: { type: "string" }
        },
        required: []
      },
      function: wrap(busService.getBusSeatLayout)
    },
    {
      name: "getBusSeatAvailability",
      description:
        "Check available seats and fares for a bus. Accepts tripId, or operator + fromCity + toCity + date for the live Feed-B seat layout.",
      parameters: {
        type: "object",
        properties: {
          tripId: { type: "string" },
          operator: { type: "string" },
          fromCity: { type: "string" },
          toCity: { type: "string" },
          date: { type: "string" },
          bookingUrl: { type: "string" }
        },
        required: []
      },
      function: wrap(busService.getBusSeatAvailability)
    },
    {
      name: "getBusBookingDetails",
      description: "Prepare assisted bus booking summary and official redBus booking link.",
      parameters: {
        type: "object",
        properties: {
          fromCity: { type: "string" },
          toCity: { type: "string" },
          operator: { type: "string" },
          busType: { type: "string" },
          date: { type: "string" },
          departureTime: { type: "string" },
          passengers: { type: "number" },
          seats: { type: "array", items: { type: "string" } },
          fare: { type: "number" },
          taxes: { type: "number" },
          bookingUrl: { type: "string" }
        },
        required: ["fromCity", "toCity"]
      },
      function: wrap(busService.getBusBookingDetails)
    },
    {
      name: "openBusBooking",
      description: "Open official redBus booking page ONLY after explicit user confirmation (confirmed=true).",
      parameters: {
        type: "object",
        properties: {
          confirmed: { type: "boolean" },
          fromCity: { type: "string" },
          toCity: { type: "string" },
          bookingUrl: { type: "string" }
        },
        required: ["confirmed"]
      },
      function: wrap(busService.openBusBooking)
    },

    // -------- Module 4: Online Shopping Comparison (6 tools) --------
    {
      name: "searchAmazonProducts",
      description: "Search products and prices on Amazon India.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Product name, model, or variant" }
        },
        required: ["query"]
      },
      function: wrap(shoppingService.searchAmazonProducts, "searchAmazonProducts")
    },
    {
      name: "searchFlipkartProducts",
      description: "Search products and prices on Flipkart.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Product name, model, or variant" }
        },
        required: ["query"]
      },
      function: wrap(shoppingService.searchFlipkartProducts, "searchFlipkartProducts")
    },
    {
      name: "searchMyntraProducts",
      description: "Search fashion, apparel, and lifestyle products and prices on Myntra.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Product name, style, or brand" },
          gender: { type: "string", description: "Optional men, women, boys, girls" },
          brand: { type: "string", description: "Optional brand filter" }
        },
        required: ["query"]
      },
      function: wrap(shoppingService.searchMyntraProducts, "searchMyntraProducts")
    },
    {
      name: "searchMeeshoProducts",
      description: "Search budget fashion, home, and lifestyle products and prices on Meesho.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Product name or category" },
          maxPrice: { type: "number", description: "Optional max price in INR" }
        },
        required: ["query"]
      },
      function: wrap(shoppingService.searchMeeshoProducts, "searchMeeshoProducts")
    },
    {
      name: "compareProductPrices",
      description:
        "Compare prices for a specific product and variant across Amazon India, Flipkart, Myntra, and Meesho, enforcing exact variant/size compatibility and recording price history.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Full product name with storage/size/variant" },
          platforms: {
            type: "array",
            items: { type: "string" },
            description: "Optional list of platforms: amazon, flipkart, myntra, meesho"
          },
          sortBy: {
            type: "string",
            description: "Optional price_asc, price_desc, discount_desc, rating_desc"
          },
          maxPrice: { type: "number", description: "Optional max price filter in INR" },
          inStockOnly: { type: "boolean", description: "Filter to in-stock offers only" },
          gender: { type: "string", description: "Optional gender filter for fashion" },
          brand: { type: "string", description: "Optional brand filter" }
        },
        required: ["query"]
      },
      function: wrap(shoppingService.compareProductPrices, "compareProductPrices")
    },
    {
      name: "getProductReviews",
      description:
        "Fetch GENUINE customer reviews (2 positive + 2 negative when available) for an Amazon or Flipkart product via the live Feed-B browser. Pass the product page url when known, otherwise query to resolve it. Never invent reviews; if none load, say so honestly.",
      parameters: {
        type: "object",
        properties: {
          platform: { type: "string", description: "amazon or flipkart" },
          url: { type: "string", description: "Direct product page URL when known" },
          query: { type: "string", description: "Product name/variant to search when no URL" }
        },
        required: ["platform"]
      },
      function: wrap(shoppingService.getProductReviews)
    },
    {
      name: "buyShoppingProduct",
      description:
        "Add an Amazon/Flipkart product to the user's cart via the live Feed-B browser (explicit buy/order intent only). Resolves the exact product first, clicks its real Add to Cart, and returns the cart summary/total. Payment is NEVER automated — the user reviews and pays in the platform app.",
      parameters: {
        type: "object",
        properties: {
          platform: { type: "string", description: "amazon or flipkart" },
          url: { type: "string", description: "Direct product page URL when known" },
          query: { type: "string", description: "Product name/variant to search when no URL" }
        },
        required: ["platform"]
      },
      function: wrap(shoppingService.buyShoppingProduct)
    },
    {
      name: "listMyBookings",
      description:
        "List the user's bookings/orders on a provider account (redBus, Amazon, Flipkart, IRCTC) via the signed-in Feed-B browser profile. Returns references, titles and statuses; honestly reports LOGIN_REQUIRED when the profile isn't signed in. Never invents bookings.",
      parameters: {
        type: "object",
        properties: {
          platform: { type: "string", description: "redbus, amazon, flipkart or irctc" }
        },
        required: ["platform"]
      },
      function: wrap(ordersService.listMyBookings)
    },
    {
      name: "cancelBooking",
      description:
        "Cancel a real booking/order on the provider account via Feed-B. SAFETY: first call WITHOUT confirmed (or let it read first) and present the found booking + provider policy to the user; only call with confirmed=true AFTER the user explicitly confirms (e.g. 'confirm cancel'). Success is reported only when the provider page itself confirms cancellation.",
      parameters: {
        type: "object",
        properties: {
          platform: { type: "string", description: "redbus, amazon, flipkart or irctc" },
          bookingRef: { type: "string", description: "Booking/order/PNR reference when known" },
          confirmed: { type: "boolean", description: "True ONLY after explicit user confirmation" }
        },
        required: ["platform"]
      },
      function: wrap(ordersService.cancelBooking)
    },
    {
      name: "getPriceHistory",
      description:
        "Retrieve real stored historical price snapshots for a product (never fabricates history from a single scrape). Optionally adds the product to periodic tracking.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Product name and variant" },
          domain: { type: "string", description: "shopping or quick_commerce" },
          track: { type: "boolean", description: "Set true to add item to scheduled price tracking" },
          platforms: { type: "array", items: { type: "string" } },
          location: { type: "string" }
        },
        required: ["query"]
      },
      function: wrap(shoppingService.getPriceHistory, "getPriceHistory")
    },

    // -------- Module 5: Quick Commerce Comparison & Purchase (5 tools) --------
    {
      name: "searchZeptoProducts",
      description: "Search groceries or daily essentials on Zepto for a delivery locality or pincode.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Item name and pack size" },
          location: { type: "string", description: "Delivery locality or city" },
          pincode: { type: "string", description: "6-digit Indian pincode" }
        },
        required: ["query"]
      },
      function: wrap(quickCommerceService.searchZeptoProducts, "searchZeptoProducts")
    },
    {
      name: "searchBlinkitProducts",
      description: "Search groceries or daily essentials on Blinkit for a delivery locality or pincode.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string" },
          location: { type: "string" },
          pincode: { type: "string" }
        },
        required: ["query"]
      },
      function: wrap(quickCommerceService.searchBlinkitProducts, "searchBlinkitProducts")
    },
    {
      name: "searchInstamartProducts",
      description: "Search groceries or daily essentials on Swiggy Instamart for a delivery locality or pincode.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string" },
          location: { type: "string" },
          pincode: { type: "string" }
        },
        required: ["query"]
      },
      function: wrap(quickCommerceService.searchInstamartProducts, "searchInstamartProducts")
    },
    {
      name: "compareGroceryPrices",
      description:
        "Compare prices and availability for an exact grocery item and pack size across Zepto, Blinkit, and Swiggy Instamart for a delivery locality or pincode.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Product name with exact pack size, e.g., Amul Taaza milk 500 ml" },
          location: { type: "string", description: "Delivery locality or city" },
          pincode: { type: "string", description: "6-digit Indian pincode" }
        },
        required: ["query"]
      },
      function: wrap(quickCommerceService.compareGroceryPrices, "compareGroceryPrices")
    },
    {
      name: "searchProductPrices",
      description:
        "Use for any 'what is the price of <product>' / 'cost of <product>' question. Returns EVERY live exact product match with product image, price, MRP, discount and a direct product link. If the user names a platform (blinkit, instamart, zepto, amazon, flipkart) only that site is searched; otherwise all five are searched in parallel. Only products matching the requested brand/product are returned — never substitutes a similar item.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Exact product name, e.g. Pintola protein oats" },
          platform: {
            type: "string",
            description: "Optional single platform: blinkit, instamart, zepto, amazon, flipkart"
          },
          platforms: {
            type: "array",
            items: { type: "string" },
            description: "Optional platform filter list"
          },
          location: { type: "string", description: "Delivery locality or city" },
          pincode: { type: "string", description: "6-digit Indian pincode" },
          sortBy: {
            type: "string",
            description: "Optional price_asc (default), price_desc, discount_desc"
          },
          maxPrice: { type: "number", description: "Optional max price in INR" },
          inStockOnly: { type: "boolean", description: "Only show in-stock matches" }
        },
        required: ["query"]
      },
      function: wrap(productSearchService.searchProductPrices, "searchProductPrices")
    },
    {
      name: "prepareProductPurchase",
      description:
        "Use when the user has chosen a product and says 'place the order', 'add it to cart' or 'buy it'. Adds that exact product (productUrl + price from the live search) to the real provider cart and returns a short cart summary (image, price, discount, total) plus a purchaseConfirmation prompt. It does NOT pay and does NOT return a payment page yet — the user must explicitly confirm first.",
      parameters: {
        type: "object",
        properties: {
          platform: { type: "string", description: "blinkit, instamart, zepto, amazon, flipkart" },
          url: { type: "string", description: "Exact product page URL from the search results" },
          query: { type: "string", description: "Product name when no URL is available" },
          productName: { type: "string", description: "Selected productName from the search results" },
          price: { type: "number", description: "Price the user saw and approved" },
          selectionIndex: { type: "number", description: "0-based index from the last search results" },
          location: { type: "string" },
          pincode: { type: "string" }
        }
      },
      function: wrap(productSearchService.prepareProductPurchase, "prepareProductPurchase")
    },
    {
      name: "confirmProductPurchase",
      description:
        "Second and final step after prepareProductPurchase. Call ONLY when the user explicitly says Yes/confirm to the cart summary. Returns the official provider cart/checkout URL where the USER completes payment. Never claims payment succeeded; the bot never pays.",
      parameters: {
        type: "object",
        properties: {
          purchaseId: { type: "string", description: "purchaseId from the prepared cart summary" },
          confirmed: { type: "boolean", description: "Must be true only after explicit user confirmation" }
        },
        required: ["confirmed"]
      },
      function: wrap(productSearchService.confirmProductPurchase, "confirmProductPurchase")
    },
    {
      name: "prepareQuickCommercePurchase",
      description:
        "Use when the user asks to BUY, ORDER, or purchase a grocery/daily item on ONE quick-commerce platform (e.g. 'buy 500ml milk on Zepto', 'order Amul butter on Blinkit'). Checks and tracks the price when a live feed is configured, then opens the platform app at the product search (autoOpen provider action) so the USER can add to cart, checkout, and pay by scanning the UPI QR shown by the platform at checkout. Never claim you purchased, placed the order, or paid — payment is always completed by the user inside the platform app.",
      parameters: {
        type: "object",
        properties: {
          platform: {
            type: "string",
            description: "Single platform: zepto, blinkit, or swiggy_instamart"
          },
          query: { type: "string", description: "Item name with exact pack size, e.g. Amul Taaza milk 500 ml" },
          location: { type: "string", description: "Delivery locality or city" },
          pincode: { type: "string", description: "6-digit Indian pincode" },
          track: {
            type: "boolean",
            description: "Set true to also add the item to scheduled price tracking"
          },
          addToCart: {
            type: "boolean",
            description:
              "Set true for explicit buy/order intent: adds the matched item to the user's cart in their logged-in platform account (Feed-B browser) and returns the cart summary/total. Payment still happens in the platform app."
          }
        },
        required: ["platform", "query"]
      },
      // Explicit buy/order intent defaults to adding to the cart (payment
      // still happens in the platform app; explicit addToCart:false opts out).
      function: wrap(async (args) =>
        quickCommerceService.prepareQuickCommercePurchase({ addToCart: true, ...args })
      )
    },

    // -------- Module 6: Zomato Restaurant & Menu Search (4 tools) --------
    {
      name: "searchZomatoRestaurants",
      description:
        "Search restaurants, dishes, cuisines, ratings, and budget options on Zomato for a locality or city. Only quote dish prices that appear in tool results; if none are returned, say the price is not verified instead of giving a range.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Dish, cuisine, or restaurant name" },
          location: { type: "string", description: "City or locality" },
          maxPrice: { type: "number", description: "Optional max dish budget in INR" },
          dietary: { type: "string", description: "Optional veg, non-veg, vegan, etc." }
        }
      },
      function: wrap(foodDeliveryService.searchZomatoRestaurants)
    },
    {
      name: "searchZomatoMenu",
      description: "Search menu items and reported dish pricing for a specific restaurant on Zomato.",
      parameters: {
        type: "object",
        properties: {
          restaurantName: { type: "string" },
          dish: { type: "string" },
          location: { type: "string" },
          zomatoUrl: { type: "string" }
        },
        required: ["restaurantName"]
      },
      function: wrap(foodDeliveryService.searchZomatoMenu)
    },
    {
      name: "compareRestaurantOptions",
      description: "Compare Zomato restaurant options by dish price and rating for a locality.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string" },
          location: { type: "string" },
          maxPrice: { type: "number" },
          dietary: { type: "string" }
        }
      },
      function: wrap(foodDeliveryService.compareRestaurantOptions)
    },
    {
      name: "openZomatoRestaurant",
      description: "Open a Zomato restaurant page ONLY after explicit user confirmation (confirmed=true).",
      parameters: {
        type: "object",
        properties: {
          confirmed: { type: "boolean" },
          restaurantName: { type: "string" },
          location: { type: "string" },
          zomatoUrl: { type: "string" }
        },
        required: ["confirmed"]
      },
      function: wrap(foodDeliveryService.openZomatoRestaurant)
    },

    // -------- Module 7: Account Connections & Provider Capabilities (2 tools) --------
    {
      name: "getConnectedAccounts",
      description:
        "Inspect the user's connected shopping, quick-commerce, movie, train, and bus accounts along with honest login status, OAuth support, and API access status.",
      parameters: {
        type: "object",
        properties: {
          provider: {
            type: "string",
            description: "Optional provider filter such as amazon, flipkart, blinkit, zepto, swiggy_instamart, bookmyshow, irctc, redbus"
          }
        }
      },
      function: wrap(async (args = {}) => {
        if (args.provider) {
          const single = await activeAccountStore.getSanitizedAccountState(profileId, args.provider);
          if (!single) {
            return {
              ok: false,
              error: "UNKNOWN_PROVIDER",
              message: `Unknown provider "${args.provider}".`
            };
          }
          return { ok: true, profileId, provider: single };
        }
        return activeAccountStore.listAccounts(profileId);
      })
    },
    {
      name: "getProviderCapabilities",
      description:
        "Check whether a supported platform (Amazon, Flipkart, Blinkit, Zepto, Swiggy Instamart, BookMyShow, IRCTC, redBus) supports consumer OAuth, embedded WebView, official API pricing/seat maps, or assisted booking.",
      parameters: {
        type: "object",
        properties: {
          provider: {
            type: "string",
            description: "Optional provider ID or name"
          }
        }
      },
      function: wrap(async (args = {}) => {
        if (args.provider) {
          const def = getProviderDefinition(args.provider, env);
          if (!def) {
            return {
              ok: false,
              error: "UNKNOWN_PROVIDER",
              message: `Unknown provider "${args.provider}".`
            };
          }
          return { ok: true, provider: def };
        }
        return {
          ok: true,
          providers: getAllProviderDefinitions(env)
        };
      })
    },

    // -------- Module 8: Eight Primary Apify Actors & Modular Providers (8 tools) --------
    {
      name: "searchLocalPlaces",
      description:
        "Find restaurants, cinemas, bus/railway stations, stores, or local services via Google Places (addresses, phones, ratings, hours, Maps URL; never live tickets/showtimes).",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Business type or place query" },
          location: { type: "string", description: "City or locality, e.g., Tambaram, Chennai" },
          maxResults: { type: "integer", description: "Max results (default 6)" }
        },
        required: ["query"]
      },
      function: wrap(activeEightActorsService.searchLocalPlaces)
    },
    {
      name: "searchNews",
      description:
        "Fetch latest verified news headlines, publisher, date, summary, and article links via Google News.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "News search query" },
          topic: { type: "string", description: "Optional topic such as TECHNOLOGY, BUSINESS, SPORTS, INDIA" },
          maxResults: { type: "integer", description: "Max articles (default 8)" },
          verifyWithGoogleSearch: { type: "boolean", description: "Cross-check against Google Search" }
        }
      },
      function: wrap(activeEightActorsService.searchNews)
    },
    {
      name: "searchYouTube",
      description:
        "Search YouTube videos, reviews, tutorials, channels, durations, and links (transcripts only if requested).",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Video search query" },
          includeSubtitles: { type: "boolean", description: "Fetch subtitles only if explicitly requested" },
          sortingOrder: { type: "string", description: "relevance, date, views, rating" },
          maxResults: { type: "integer", description: "Max videos (default 5)" }
        },
        required: ["query"]
      },
      function: wrap(activeEightActorsService.searchYouTube)
    },
    {
      name: "researchWithGemini",
      description:
        "Run deep multi-source AI research using Gemini Search Scraper cross-checked against Google Search.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Research question or comparison topic" },
          verifyPrimarySources: { type: "boolean", description: "Cross-check with Google Search" }
        },
        required: ["query"]
      },
      function: wrap(activeEightActorsService.researchWithGemini)
    },
    {
      name: "getAiSearchAnswers",
      description:
        "Query AI Search Answers (Perplexity, ChatGPT, Gemini, Google AI Overview) with cited sources.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Question to ask AI engines" },
          engines: { type: "array", items: { type: "string" }, description: "e.g. ['perplexity']" },
          maxItems: { type: "integer" }
        },
        required: ["query"]
      },
      function: wrap(activeEightActorsService.getAiSearchAnswers)
    },
    {
      name: "searchQuickCommerce",
      description:
        "Modular quick-commerce lookup (Blinkit, Zepto, Swiggy Instamart). Reports missing partner API honestly without fabricating stock.",
      parameters: {
        type: "object",
        properties: {
          platform: { type: "string", description: "blinkit, zepto, or swiggy_instamart" },
          query: { type: "string", description: "Product with pack size" },
          location: { type: "string", description: "Delivery locality or pincode" },
          pincode: { type: "string", description: "6-digit pincode" }
        },
        required: ["platform", "query"]
      },
      function: wrap(async (args = {}) =>
        quickCommerceService.searchQuickCommerce(
          args.platform,
          args.query,
          args.location || args.pincode || "",
          args
        )
      )
    },
    {
      name: "openSelectedBus",
      description:
        "Prepare or open an exact bus trip handoff using tripId and verified bookingReference without fabricating deep links or claiming a seat is booked.",
      parameters: {
        type: "object",
        properties: {
          provider: { type: "string", description: "Bus provider, e.g., redBus" },
          tripId: { type: "string", description: "Exact bus tripId" },
          fromCity: { type: "string" },
          toCity: { type: "string" },
          date: { type: "string" },
          bookingUrl: { type: "string" },
          confirmed: { type: "boolean" }
        },
        required: ["tripId"]
      },
      function: wrap(busService.openSelectedBus)
    },
    {
      name: "getMissingProvidersReport",
      description:
        "Report which commerce or booking platforms lack configured live APIs or verified Actors (Blinkit, Zepto, Instamart, Flipkart, Showtimes, Bus, Train).",
      parameters: {
        type: "object",
        properties: {}
      },
      function: wrap(async () => ({
        ok: true,
        ...getMissingProviderReport(env)
      }))
    }
  ];
}
