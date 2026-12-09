import * as cheerio from "cheerio";

export const OFFICIAL_SR_URLS = Object.freeze({
  portalHome: "https://sr.indianrailways.gov.in/",
  suburbanSection: "https://sr.indianrailways.gov.in/offerings/schemes-and-services/preview/757"
});

export const VERIFIED_SR_BASELINE = Object.freeze({
  source: "Southern Railway",
  primarySourceUrl: OFFICIAL_SR_URLS.suburbanSection,
  // Official Southern Railway effective dates across corridors:
  // - MRTS Chennai Beach - Velachery - St. Thomas Mount extension w.e.f. 14.03.2026
  // - South Line Chennai Beach - Tambaram - Chengalpattu revision w.e.f. 01.06.2026
  // - Central (MASS) - Arakkonam / Sullurupeta revision w.e.f. 01.11.2026
  // - Baseline SR Suburban PDF link currently published on preview/757: 14.07.2023
  latestKnownEffectiveDate: "2026-11-01",
  corridorEffectiveDates: {
    SOUTH: "2026-06-01",
    MRTS: "2026-03-14",
    WEST: "2026-11-01",
    NORTH: "2026-11-01",
    CGL_AJJ: "2026-06-01"
  }
});

function parseEffectiveDateFromText(text = "") {
  const s = String(text || "");
  const mDot = s.match(/(?:w\.?\s*e\.?\s*f\.?|effective(?:\s+from)?)\s*[:\-]?\s*(\d{1,2})[./-](\d{1,2})[./-](\d{2,4})/i);
  if (mDot) {
    const d = mDot[1].padStart(2, "0");
    const m = mDot[2].padStart(2, "0");
    const y = mDot[3].length === 2 ? `20${mDot[3]}` : mDot[3];
    return `${y}-${m}-${d}`;
  }
  const mIso = s.match(/\b(202\d-\d{2}-\d{2})\b/);
  return mIso ? mIso[1] : null;
}

function resolveAbsoluteUrl(baseUrl, href) {
  try {
    return new URL(href, baseUrl).toString();
  } catch {
    return href;
  }
}

export async function discoverOfficialSouthernRailwaySources({
  fetchImpl = fetch,
  timeoutMs = 12000,
  previousMetadata = null
} = {}) {
  const discoveredDocuments = [];
  const errors = [];
  const urlsToCheck = [OFFICIAL_SR_URLS.suburbanSection, OFFICIAL_SR_URLS.portalHome];

  for (const pageUrl of urlsToCheck) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
      const response = await fetchImpl(pageUrl, {
        headers: {
          "User-Agent": "Mozilla/5.0 (compatible; ChennaiSuburbanTimetableBot/1.0)",
          Accept: "text/html,application/xhtml+xml"
        },
        signal: controller.signal
      });
      if (!response.ok) {
        errors.push({ url: pageUrl, status: response.status });
        continue;
      }
      const html = await response.text();
      const $ = cheerio.load(html);

      $("a[href]").each((_, el) => {
        const href = String($(el).attr("href") || "").trim();
        const text = $(el).text().replace(/\s+/g, " ").trim();
        const combined = `${text} ${href}`.toLowerCase();
        if (
          href &&
          (combined.includes("suburban") ||
            combined.includes("time table") ||
            combined.includes("timetable") ||
            combined.includes("mrts") ||
            combined.includes("emu")) &&
          (href.toLowerCase().includes(".pdf") ||
            href.includes("preview/") ||
            href.includes("sr-view") ||
            combined.includes("revision"))
        ) {
          const absUrl = resolveAbsoluteUrl(pageUrl, href);
          if (!discoveredDocuments.some((d) => d.url === absUrl)) {
            discoveredDocuments.push({
              title: text || "Southern Railway Suburban Timetable",
              url: absUrl,
              foundOn: pageUrl,
              effectiveDate: parseEffectiveDateFromText(`${text} ${decodeURIComponent(href)}`),
              isPdf: href.toLowerCase().includes(".pdf")
            });
          }
        }
      });
    } catch (err) {
      errors.push({ url: pageUrl, message: err?.message || "Fetch error" });
    } finally {
      clearTimeout(timer);
    }
  }

  const portalDates = discoveredDocuments
    .map((d) => d.effectiveDate)
    .filter(Boolean)
    .sort()
    .reverse();

  const latestPortalDate = portalDates[0] || null;
  const effectiveDate =
    latestPortalDate && latestPortalDate > VERIFIED_SR_BASELINE.latestKnownEffectiveDate
      ? latestPortalDate
      : VERIFIED_SR_BASELINE.latestKnownEffectiveDate;

  const hasRevisionChange =
    Boolean(previousMetadata?.discoveredDocuments) &&
    JSON.stringify(previousMetadata.discoveredDocuments.map((d) => d.url)) !==
      JSON.stringify(discoveredDocuments.map((d) => d.url));

  return {
    source: VERIFIED_SR_BASELINE.source,
    primarySourceUrl: OFFICIAL_SR_URLS.suburbanSection,
    officialSourceReachable: errors.length < urlsToCheck.length,
    discoveredDocuments,
    effectiveDate,
    portalDocumentEffectiveDate: latestPortalDate,
    corridorEffectiveDates: VERIFIED_SR_BASELINE.corridorEffectiveDates,
    hasRevisionChange,
    checkedAt: new Date().toISOString(),
    errors
  };
}
