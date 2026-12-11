# LoveBot Feed-B — Free Local Live Price Service

Runs on your home PC and returns **live** grocery/food prices for Zepto,
Blinkit, Swiggy Instamart and Zomato using a real, logged-in browser
(Playwright persistent profiles) on your home IP — your pincode, your dark
store, fetched fresh on every request. There is **no caching** in this
service: the same query twice means two live fetches, so prices are never
stale or duplicated replays.

It speaks the exact contract the Cloudflare Worker's partner-API tier
already expects (`{items: [{name, price, mrp, quantity, url, inStock}]}`),
so the worker needs no logic change — just env pointing at this service.

## Platforms (exact URLs, one isolated browser profile each)

Same mechanism for every platform: headed one-time login via `login.py`,
session persisted by Chromium in `browser-profiles/<platform>/`, reused
automatically — you are only asked to log in again if a session expires.

| Key | Category | Login page | Search |
|---|---|---|---|
| `zepto` | Groceries | zeptonow.com | `/search?query=` |
| `blinkit` | Groceries | blinkit.com | `/s/?q=` |
| `instamart` | Groceries | instamart.in | `/search?query=` |
| `zomato` | Food | zomato.com/login | zomato.com/chennai/delivery |
| `swiggy` | Food | swiggy.com (popup) | `/search?query=` |
| `bookmyshow` | Movies | in.bookmyshow.com/explore/home/chennai | (Chennai explore) |
| `district` | Movies/Dining | district.in | `/search?tabId=FOR_YOU&search=` |
| `amazon` | Electronics | amazon.in/ap/signin | `/s?k=` |
| `flipkart` | Electronics | flipkart.com/account/login | `/search?q=` |
| `meesho` | Fashion | meesho.com | `/search?q=` |
| `myntra` | Fashion | myntra.com/login | `/search?text=` |

Priced cards (₹ in DOM, or bare-integer ₹ on Instamart) return numeric
prices; unpriced listings (District/Zomato search results) return
`price: null` with name + URL — never invented numbers.

## Setup (one time)

```powershell
py -m pip install -r requirements.txt
py -m playwright install chromium
py login.py zepto        # headed browser: log in, set your pincode, press Enter
py login.py blinkit      # repeat per platform: zepto, blinkit, instamart, zomato
```

Sessions live in `browser-profiles/<platform>/` (git-ignored, never commit).

## Run

```powershell
.\start_feed_server.ps1 -Port 17861 -ApiKey "choose-a-long-random-key"
# or: $env:PRICE_FEED_API_KEY="..."; py server.py
```

Health check: `http://127.0.0.1:17861/health`

## Expose to the Worker (free Cloudflare Tunnel)

```powershell
# quick tunnel (random URL each run) — good for trying it out:
cloudflared tunnel --url http://localhost:17861

# or a named tunnel (stable URL): cloudflared tunnel create lovebot-feed
```

Then tell the Worker (secrets, never committed):

```powershell
cd ..\cloudflare-worker
npx wrangler secret put ZEPTO_API_KEY      # same key as PRICE_FEED_API_KEY
npx wrangler secret put ZEPTO_API_URL      # https://<your-tunnel-host>/search
# repeat for BLINKIT_* / INSTAMART_* as needed (same tunnel URL + key);
# the Worker sends ?platform=zepto|blinkit|instamart&query=… itself; then:
npx wrangler deploy
```

When this PC is off, the worker's Tier-2 Apify actors (if configured) or the
honest "open the app" handoff take over automatically.

## API

`GET /search?platform=zepto&query=Amul%20Taaza%20milk%20500%20ml&pincode=600020`
Header: `x-api-key: <PRICE_FEED_API_KEY>` (or `Authorization: Bearer …`)

Response:
```json
{
  "ok": true, "platform": "Zepto", "collectedAt": "2026-12-11T10:32:00+00:00",
  "items": [{"name": "Amul Taaza Toned Milk", "price": 27, "mrp": 28,
             "quantity": null, "brand": null,
             "url": "https://www.zeptonow.com/...", "inStock": true}]
}
```

## Notes / troubleshooting

- **403 / captcha / no items:** the platform challenged the browser.
  Re-run `py login.py <platform>` (headed), complete any captcha manually,
  and confirm pincode in the site. The server fetches **headed by default**
  (`PRICE_FEED_HEADLESS` unset) because Zepto/Blinkit serve blank pages to
  headless browsers — a browser window will visibly open per search; that
  is expected. Set `PRICE_FEED_HEADLESS=1` only to try headless.
- **Wrong prices for another area:** your saved browser profile's pincode
  wins — set it in the site via `login.py`; the API pincode is passed for
  reference/future use but the logged-in store determines price.
- **Keep the PC awake** while you want bot price checks; requests time out
  after 45 s and the worker falls back gracefully.
- Personal use only, low frequency. Never automate checkout/payment —
  the bot hands off to the platform app for payment by design.

## Tests

```powershell
py -m unittest test_price_feed -v
```
