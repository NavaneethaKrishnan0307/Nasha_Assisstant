function formatDayTypeLabel(dayType) {
  if (dayType === "SUNDAY") return "Sunday";
  if (dayType === "SATURDAY") return "Saturday";
  return "Weekday";
}

export function formatScheduledSearchSummary(response) {
  if (!response?.success) {
    return response?.message || "Unable to complete Chennai suburban train search.";
  }

  const lines = [
    "CHENNAI SUBURBAN TRAIN SEARCH",
    "",
    `From: ${response.origin} (${response.originCode})`,
    `To: ${response.destination} (${response.destinationCode})`,
    `Date: ${response.travelDate}`,
    `Schedule type: ${formatDayTypeLabel(response.dayType)}`,
    ""
  ];

  if (response.results.length > 0) {
    lines.push(`Total matching trains: ${response.totalResults} (showing ${response.returnedResults})`);
    lines.push(`Earliest scheduled departure: ${response.earliestDeparture}`);
    lines.push(`Latest scheduled departure: ${response.latestDeparture}`);
    lines.push("");
    lines.push("Train results:");
    lines.push("");

    response.results.forEach((t, idx) => {
      lines.push(`${idx + 1}. Train number: ${t.trainNumber} (${t.trainName || t.serviceType})`);
      lines.push(`   Departure: ${t.departureTime}`);
      lines.push(`   Arrival: ${t.arrivalTime}`);
      lines.push(`   Duration: ${t.durationText || `${t.durationMinutes}m`}`);
      lines.push(`   Operating days: ${(t.operatingDays || []).join(", ")}`);
      if (Array.isArray(t.intermediateStops) && t.intermediateStops.length > 0) {
        const stopNames = t.intermediateStops.map((s) => s.stationName).join(" -> ");
        lines.push(`   Intermediate stations (${t.intermediateStops.length}):`);
        lines.push(`   ${stopNames}`);
      } else {
        lines.push("   Intermediate stations: Non-stop between selected stations");
      }
      lines.push("");
    });
  } else {
    lines.push("No direct scheduled trains found for this route and schedule window.");
    if (Array.isArray(response.interchanges) && response.interchanges.length > 0) {
      lines.push("");
      lines.push("Interchange journey options (separate connecting services):");
      lines.push("");
      response.interchanges.forEach((ic, idx) => {
        lines.push(
          `${idx + 1}. Via ${ic.interchangeStation} (Transfer wait: ${ic.transferWaitText}, Total: ${ic.totalDurationText})`
        );
        lines.push(
          `   First train: ${ic.firstTrain.trainNumber} (${ic.firstTrain.originStation} ${ic.firstTrain.departureTime} -> ${ic.firstTrain.destinationStation} ${ic.firstTrain.arrivalTime})`
        );
        lines.push(
          `   Second train: ${ic.secondTrain.trainNumber} (${ic.secondTrain.originStation} ${ic.secondTrain.departureTime} -> ${ic.secondTrain.destinationStation} ${ic.secondTrain.arrivalTime})`
        );
      });
      lines.push("");
    }
  }

  lines.push(`Timetable effective date: ${response.timetableEffectiveDate}`);
  lines.push(`Source: ${response.source} (${response.sourceUrl})`);
  lines.push(`Last verified: ${response.lastVerifiedAt}`);
  return lines.join("\n").trim();
}

export function buildSearchApiResponse({
  originResolved,
  destResolved,
  parsedInput,
  matchResult,
  timetable
}) {
  const response = {
    success: true,
    origin: originResolved.canonicalName,
    originCode: originResolved.stationCode,
    destination: destResolved.canonicalName,
    destinationCode: destResolved.stationCode,
    travelDate: parsedInput.travelDate,
    dayType: parsedInput.dayType,
    assumedToday: parsedInput.assumedToday,
    totalResults: matchResult.totalResults,
    returnedResults: matchResult.returnedResults,
    earliestDeparture: matchResult.earliestDeparture,
    latestDeparture: matchResult.latestDeparture,
    results: matchResult.results,
    ...(Array.isArray(matchResult.interchanges) && matchResult.interchanges.length > 0
      ? { interchanges: matchResult.interchanges }
      : { interchanges: [] }),
    timetableEffectiveDate: timetable.effectiveDate || "2026-11-01",
    lastVerifiedAt: timetable.lastVerifiedAt || new Date().toISOString(),
    source: timetable.source || "Southern Railway",
    sourceUrl:
      timetable.primarySourceUrl ||
      "https://sr.indianrailways.gov.in/offerings/schemes-and-services/preview/757"
  };

  response.formattedSummary = formatScheduledSearchSummary(response);
  return response;
}
