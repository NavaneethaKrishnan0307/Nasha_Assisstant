import { Configuration, HttpCrawler } from "crawlee";
import { parseErailDataTrainToken, parseTrainEnquiryHtml } from "./scheduleParser.js";
import { discoverOfficialSouthernRailwaySources } from "./sourceDiscovery.js";
import { validateTimetableDataset } from "./timetableValidator.js";

export const CHENNAI_CORRIDOR_SLUGS = Object.freeze([
  // South Line & CGL-AJJ
  "chennai-beach-MSB/tambaram-TBM",
  "tambaram-TBM/chennai-beach-MSB",
  "chennai-beach-MSB/chengalpattu-CGL",
  "chengalpattu-CGL/chennai-beach-MSB",
  "tambaram-TBM/chengalpattu-CGL",
  "chengalpattu-CGL/tambaram-TBM",
  "chengalpattu-CGL/kanchipuram-CJ",
  "kanchipuram-CJ/chengalpattu-CGL",
  "chengalpattu-CGL/arakkonam-AJJ",
  "arakkonam-AJJ/chengalpattu-CGL",
  "chengalpattu-CGL/melmaruvathur-MLMR",
  "melmaruvathur-MLMR/chengalpattu-CGL",
  // MRTS
  "chennai-beach-MSB/velachery-VLCY",
  "velachery-VLCY/chennai-beach-MSB",
  "chennai-beach-MSB/st-thomas-mount-mrts-STMM",
  "st-thomas-mount-mrts-STMM/chennai-beach-MSB",
  "velachery-VLCY/st-thomas-mount-mrts-STMM",
  "st-thomas-mount-mrts-STMM/velachery-VLCY",
  // West Line
  "mgr-chennai-central-suburban-MASS/avadi-AVD",
  "avadi-AVD/mgr-chennai-central-suburban-MASS",
  "mgr-chennai-central-suburban-MASS/tiruvallur-TRL",
  "tiruvallur-TRL/mgr-chennai-central-suburban-MASS",
  "mgr-chennai-central-suburban-MASS/arakkonam-AJJ",
  "arakkonam-AJJ/mgr-chennai-central-suburban-MASS",
  "mgr-chennai-central-suburban-MASS/tiruttani-TRT",
  "tiruttani-TRT/mgr-chennai-central-suburban-MASS",
  "arakkonam-AJJ/tiruttani-TRT",
  "tiruttani-TRT/arakkonam-AJJ",
  "chennai-beach-MSB/avadi-AVD",
  "avadi-AVD/chennai-beach-MSB",
  "chennai-beach-MSB/tiruvallur-TRL",
  "tiruvallur-TRL/chennai-beach-MSB",
  "chennai-beach-MSB/arakkonam-AJJ",
  "arakkonam-AJJ/chennai-beach-MSB",
  "avadi-AVD/pattabiram-PAB",
  "pattabiram-PAB/avadi-AVD",
  "avadi-AVD/pattabiram-military-siding-depot-PTMS",
  "pattabiram-military-siding-depot-PTMS/avadi-AVD",
  "velachery-VLCY/arakkonam-AJJ",
  "velachery-VLCY/avadi-AVD",
  "velachery-VLCY/tiruttani-TRT",
  // North Line
  "mgr-chennai-central-suburban-MASS/ennore-ENR",
  "ennore-ENR/mgr-chennai-central-suburban-MASS",
  "mgr-chennai-central-suburban-MASS/ponneri-PON",
  "ponneri-PON/mgr-chennai-central-suburban-MASS",
  "mgr-chennai-central-suburban-MASS/gummidipundi-GPD",
  "gummidipundi-GPD/mgr-chennai-central-suburban-MASS",
  "mgr-chennai-central-suburban-MASS/sullurupeta-SPE",
  "sullurupeta-SPE/mgr-chennai-central-suburban-MASS",
  "chennai-beach-MSB/ennore-ENR",
  "ennore-ENR/chennai-beach-MSB",
  "chennai-beach-MSB/gummidipundi-GPD",
  "gummidipundi-GPD/chennai-beach-MSB",
  "chennai-beach-MSB/sullurupeta-SPE",
  "sullurupeta-SPE/chennai-beach-MSB",
  "velachery-VLCY/gummidipundi-GPD",
  "gummidipundi-GPD/velachery-VLCY"
]);

const SUBURBAN_NUMBER_RE = /^(4\d{4}|66\d{3})$/;

export async function scrapeCompleteChennaiTimetable({
  corridorSlugs = CHENNAI_CORRIDOR_SLUGS,
  persistStorage = true,
  maxConcurrency = 18,
  previousMetadata = null,
  logger = console
} = {}) {
  const startedAt = new Date().toISOString();
  const sourceMeta = await discoverOfficialSouthernRailwaySources({ previousMetadata });

  const crawlerConfig = persistStorage
    ? Configuration.getGlobalConfig()
    : new Configuration({ persistStorage: false });

  const discoveredMetaByNum = new Map();
  const corridorRequests = corridorSlugs.map((slug) => ({
    url: `https://erail.in/trains-between-stations/${slug}`,
    label: "CORRIDOR_INDEX",
    userData: { slug }
  }));

  const parsedTrains = [];
  const failedTrains = [];

  const crawler = new HttpCrawler(
    {
      maxConcurrency,
      minConcurrency: 4,
      maxRequestRetries: 3,
      requestHandlerTimeoutSecs: 30,
      additionalMimeTypes: ["text/html", "application/xhtml+xml"],
      async requestHandler({ request, body, crawler: activeCrawler }) {
        const html = Buffer.isBuffer(body) ? body.toString("utf8") : String(body || "");

        if (request.label === "CORRIDOR_INDEX") {
          const tokens = [...html.matchAll(/data-train=['"]([^'"]+)['"]/g)].map((m) => m[1]);
          const newTrainRequests = [];
          for (const raw of tokens) {
            const parsed = parseErailDataTrainToken(raw);
            if (!parsed || !SUBURBAN_NUMBER_RE.test(parsed.trainNumber)) continue;
            if (!discoveredMetaByNum.has(parsed.trainNumber)) {
              discoveredMetaByNum.set(parsed.trainNumber, parsed);
              newTrainRequests.push({
                url: `https://erail.in/train-enquiry/${parsed.trainNumber}`,
                label: "TRAIN_ROUTE",
                userData: { trainNumber: parsed.trainNumber }
              });
            }
          }
          if (newTrainRequests.length > 0) {
            await activeCrawler.addRequests(newTrainRequests);
          }
          return;
        }

        if (request.label === "TRAIN_ROUTE") {
          const trainNumber = request.userData.trainNumber;
          const cardMeta = discoveredMetaByNum.get(trainNumber) || null;
          const record = parseTrainEnquiryHtml(html, {
            trainNumber,
            cardMeta,
            effectiveFrom: sourceMeta.effectiveDate,
            corridorEffectiveDates: sourceMeta.corridorEffectiveDates,
            sourceUrl: request.url,
            lastVerifiedAt: startedAt
          });
          if (record) {
            parsedTrains.push(record);
          } else {
            failedTrains.push({ trainNumber, reason: "EMPTY_OR_UNPARSED_TABLE" });
          }
        }
      },
      failedRequestHandler({ request, error }) {
        if (request.label === "TRAIN_ROUTE") {
          failedTrains.push({
            trainNumber: request.userData?.trainNumber,
            reason: error?.message || "HTTP_FAILED"
          });
        }
      }
    },
    crawlerConfig
  );

  await crawler.run(corridorRequests);

  const validation = validateTimetableDataset(parsedTrains);
  logger.log?.(
    `[timetableScraper] Discovered=${discoveredMetaByNum.size}, Parsed=${parsedTrains.length}, Valid=${validation.validCount}, Corridors=${JSON.stringify(validation.corridorCounts)}`
  );

  return {
    ok: validation.ok,
    discoveredCount: discoveredMetaByNum.size,
    parsedCount: parsedTrains.length,
    failedCount: failedTrains.length,
    failedSample: failedTrains.slice(0, 20),
    validation,
    sourceMetadata: sourceMeta,
    timetable: {
      schemaVersion: 1,
      source: sourceMeta.source,
      primarySourceUrl: sourceMeta.primarySourceUrl,
      effectiveDate: sourceMeta.effectiveDate,
      corridorEffectiveDates: sourceMeta.corridorEffectiveDates,
      officialSourceReachable: sourceMeta.officialSourceReachable,
      discoveredDocuments: sourceMeta.discoveredDocuments,
      lastVerifiedAt: startedAt,
      trainCount: validation.validCount,
      corridorCounts: validation.corridorCounts,
      trains: validation.validTrains
    }
  };
}
