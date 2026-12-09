# Chennai Suburban & MRTS Scheduled Train Search Actor

Reusable Apify Actor (`chennai-suburban-scheduled-train-search`) providing verified **scheduled** Chennai Suburban & MRTS local train timetables across Southern Railway corridors:

- **South Line:** Chennai Beach (`MSB`) ↔ Tambaram (`TBM`) ↔ Chengalpattu (`CGL`) ↔ Kanchipuram (`CJ`) ↔ Arakkonam (`AJJ`)
- **MRTS Line:** Chennai Beach (`MSB`) ↔ Park Town (`MPKT`) ↔ Light House (`MLHS`) ↔ Tiruvanmiyur (`TYMR`) ↔ Velachery (`VLCY`) ↔ Puzhuthivakkam (`PZV`) ↔ St. Thomas Mount (`STMM`)
- **West Line:** Chennai Central Suburban (`MASS`) / Chennai Beach (`MSB`) ↔ Avadi (`AVD`) ↔ Tiruvallur (`TRL`) ↔ Arakkonam (`AJJ`) ↔ Tiruttani (`TRT`)
- **North Line:** Chennai Central Suburban (`MASS`) / Chennai Beach (`MSB`) ↔ Ennore (`ENR`) ↔ Ponneri (`PON`) ↔ Gummidipundi (`GPD`) ↔ Sullurupeta (`SPE`)

> Exclusively scheduled local/suburban train information. Does not provide live train tracking, PNR, seat availability, or ticket booking.

## Local Extraction & Testing

```bash
npm install
npm run extract
npm test
```

## Publish to Apify & Connect to Nasha Assistant

1. Log in to Apify CLI and push the Actor from this directory:

```bash
npx apify-cli login
npx apify-cli push
```

2. Copy the generated Actor ID (e.g., `your-username/chennai-suburban-scheduled-train-search`) and configure it in `cloudflare-worker`:

```bash
cd ../../cloudflare-worker
npx wrangler secret put APIFY_CHENNAI_TRAIN_ACTOR_ID
```

3. Verify `APIFY_API_TOKEN` is also set on the Worker (`npx wrangler secret list`), then deploy (`npx wrangler deploy`).
