r"""LoveBot Feed-B: free local live-price service.

Runs on the home PC (residential IP) with a real, persistent, logged-in
browser profile per platform (Zepto / Blinkit / Instamart / Zomato). Every
/search request performs a fresh live page fetch and returns the same JSON
shape the Cloudflare Worker's partner-API tier already expects:

    {"items": [{"name": ..., "price": ..., "mrp": ..., "url": ...,
                "inStock": true, "quantity": ...}, ...]}

Freshness contract: NO caching anywhere in this service. Each request opens
the live search page and extracts prices at that moment, so the worker never
serves duplicated or older prices as if they were current.

Setup:  py login.py            (one-time, per platform, headed browser)
Run:    py server.py           (or .\start_feed_server.ps1)
Expose: cloudflared tunnel --url http://localhost:17861   (free)
"""

from __future__ import annotations

import asyncio
import json
import os
import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional

from bs4 import BeautifulSoup
from fastapi import Depends, FastAPI, Header, HTTPException, Query
from fastapi.responses import JSONResponse

BASE_DIR = Path(__file__).parent
PROFILE_ROOT = BASE_DIR / "browser-profiles"
LISTEN_HOST = os.environ.get("PRICE_FEED_HOST", "127.0.0.1")
LISTEN_PORT = int(os.environ.get("PRICE_FEED_PORT", "17861"))
# Headed by default: Zepto/Blinkit serve blank pages to headless browsers
# (verified live), while a visible window with a logged-in profile renders
# the real search results with prices. Set PRICE_FEED_HEADLESS=1 to try
# headless on platforms that allow it.
HEADLESS = os.environ.get("PRICE_FEED_HEADLESS", "0") in ("1", "true", "yes")
SEARCH_TIMEOUT_S = float(os.environ.get("PRICE_FEED_SEARCH_TIMEOUT_S", "45"))

PLATFORMS: Dict[str, Dict[str, str]] = {
    "zepto": {
        "name": "Zepto",
        "search_url": "https://www.zeptonow.com/search?query={q}",
        "login_url": "https://www.zeptonow.com/",
    },
    "blinkit": {
        "name": "Blinkit",
        "search_url": "https://blinkit.com/s/?q={q}",
        "login_url": "https://blinkit.com/",
    },
    "instamart": {
        "name": "Swiggy Instamart",
        "search_url": "https://www.swiggy.com/instamart/search?query={q}",
        # Swiggy has no /login page (404); login is a popup on the homepage.
        # The same Swiggy account covers Instamart.
        "login_url": "https://www.swiggy.com/",
    },
    "zomato": {
        "name": "Zomato",
        "search_url": "https://www.zomato.com/search?q={q}",
        "login_url": "https://www.zomato.com/login",
    },
}

# One persistent browser profile can only be open once at a time.
_PLATFORM_LOCKS: Dict[str, asyncio.Lock] = {}


def _lock_for(platform: str) -> asyncio.Lock:
    lock = _PLATFORM_LOCKS.get(platform)
    if lock is None:
        lock = asyncio.Lock()
        _PLATFORM_LOCKS[platform] = lock
    return lock


def get_api_key() -> str:
    return (os.environ.get("PRICE_FEED_API_KEY") or "").strip()


async def require_api_key(
    x_api_key: Optional[str] = Header(default=None),
    authorization: Optional[str] = Header(default=None),
) -> None:
    expected = get_api_key()
    if not expected:
        return  # local-only mode; set PRICE_FEED_API_KEY before exposing via tunnel
    presented = (x_api_key or "").strip()
    if not presented and authorization and authorization.lower().startswith("bearer "):
        presented = authorization[7:].strip()
    if presented != expected:
        raise HTTPException(status_code=401, detail="invalid or missing API key")


# --------------------------------------------------------------------------
# Pure parsing helpers (unit-tested, no browser involved)
# --------------------------------------------------------------------------

_MONEY_RE = re.compile(r"₹?\s*([0-9][0-9,]*(?:\.[0-9]+)?)")
_RUPEE_RE = re.compile(r"₹\s*([0-9][0-9,]*(?:\.[0-9]+)?)")
_NAME_KEYS = ("name", "title", "productName", "product_name", "displayName")
_PRICE_KEYS = ("price", "sellingPrice", "selling_price", "currentPrice", "salePrice", "finalPrice")
_MRP_KEYS = ("mrp", "originalPrice", "mrpPrice", "retailPrice", "strikePrice")
_URL_KEYS = ("url", "link", "productUrl", "product_url", "slug")


def parse_money(value: Any) -> Optional[float]:
    """Parse a rupee amount from numbers or strings like '₹1,299' / 'MRP 28'."""
    if value is None:
        return None
    if isinstance(value, (int, float)):
        return float(value) if value > 0 else None
    match = _MONEY_RE.search(str(value))
    if not match:
        return None
    try:
        amount = float(match.group(1).replace(",", ""))
    except ValueError:
        return None
    return amount if amount > 0 else None


def _first_value(obj: Dict[str, Any], keys) -> Any:
    for key in keys:
        if key in obj and obj[key] not in (None, ""):
            return obj[key]
    return None


def _walk_json_candidates(node: Any, out: List[Dict[str, Any]], depth: int = 0) -> None:
    if depth > 8:
        return
    if isinstance(node, dict):
        name = _first_value(node, _NAME_KEYS)
        price = parse_money(_first_value(node, _PRICE_KEYS))
        if isinstance(name, str) and name.strip() and price:
            out.append(node)
        for value in node.values():
            _walk_json_candidates(value, out, depth + 1)
    elif isinstance(node, list):
        for value in node:
            _walk_json_candidates(value, out, depth + 1)


def items_from_json_payload(payload: Any, fallback_url: str) -> List[Dict[str, Any]]:
    candidates: List[Dict[str, Any]] = []
    _walk_json_candidates(payload, candidates)
    items: List[Dict[str, Any]] = []
    seen = set()
    for raw in candidates:
        name = str(_first_value(raw, _NAME_KEYS)).strip()
        price = parse_money(_first_value(raw, _PRICE_KEYS))
        if not name or not price:
            continue
        dedupe_key = (name.lower(), price)
        if dedupe_key in seen:
            continue
        seen.add(dedupe_key)
        url = _first_value(raw, _URL_KEYS)
        items.append(
            {
                "name": name[:160],
                "price": price,
                "mrp": parse_money(_first_value(raw, _MRP_KEYS)),
                "quantity": _first_value(raw, ("quantity", "packSize", "pack_size", "weight", "unit")),
                "brand": _first_value(raw, ("brand",)),
                "url": str(url) if isinstance(url, str) and url.startswith("http") else fallback_url,
                "inStock": raw.get("inStock", raw.get("in_stock", True)) is not False,
            }
        )
    return items[:6]


def _card_name(card_text: str) -> Optional[str]:
    best: Optional[str] = None
    for line in card_text.splitlines():
        cleaned = re.sub(r"\s+", " ", line).strip(" •|")
        if not (4 <= len(cleaned) <= 120):
            continue
        if "₹" in cleaned or "%" in cleaned or re.search(r"\b(off|discount|added|add)\b", cleaned, re.I):
            continue
        if not re.search(r"[A-Za-z]{3,}", cleaned):
            continue
        if best is None or len(cleaned) > len(best):
            best = cleaned
    return best


def _card_quantity(card_text: str) -> Optional[str]:
    match = re.search(r"\b\d+(?:\.\d+)?\s*(?:ml|g|kg|ltr|litre|litres|l)\b", card_text, re.I)
    return re.sub(r"\s+", " ", match.group(0)).strip() if match else None


def items_from_html(html: str, query: str, fallback_url: str) -> List[Dict[str, Any]]:
    """Extract priced product cards from a rendered search page. Live page only.

    DOM search-result cards are authoritative for the query, so they are
    tried first. Embedded JSON state is only a fallback — pages also embed
    unrelated recommendation widgets whose products must not win.
    """
    soup = BeautifulSoup(html, "html.parser")

    # 1) DOM cards containing a ₹ price. A product card is typically an <a>
    #    wrapping ADD + ₹price + name + pack size + rating; stop climbing at
    #    the first <a> ancestor or the smallest ancestor with a name.
    items: List[Dict[str, Any]] = []
    seen = set()
    processed_cards = set()
    for element in soup.find_all(string=lambda t: t and "₹" in t):
        if element.parent is not None and element.parent.name in ("script", "style"):
            continue
        card = element
        card_text = ""
        for _ in range(7):
            if card is None:
                break
            if getattr(card, "name", None) in ("script", "style"):
                card = None
                card_text = ""
                break
            card_text = card.get_text("\n")
            if getattr(card, "name", None) == "a":
                break
            if len(card_text) <= 400 and _card_name(card_text):
                break
            card = card.parent
        if not card_text or card is None or id(card) in processed_cards:
            continue
        processed_cards.add(id(card))
        # Prices come from the whole card (selling + struck MRP), not one span.
        # Only ₹-prefixed amounts count, so quantities like "500 ml" are ignored.
        amounts = [a for a in (parse_money(m) for m in _RUPEE_RE.findall(card_text)) if a]
        if not amounts:
            continue
        name = _card_name(card_text)
        if not name:
            continue
        # Selling price is the lowest genuine amount; MRP is a larger struck amount.
        price = min(amounts)
        mrp = max(amounts) if len(amounts) > 1 and max(amounts) > price else None
        dedupe_key = (name.lower(), price)
        if dedupe_key in seen:
            continue
        seen.add(dedupe_key)
        anchor = card if getattr(card, "name", None) == "a" else card.find("a", href=True)
        url = anchor.get("href") if anchor and str(anchor.get("href", "")).startswith("http") else fallback_url
        items.append(
            {
                "name": name,
                "price": price,
                "mrp": mrp,
                "quantity": _card_quantity(card_text),
                "brand": None,
                "url": url,
                "inStock": "out of stock" not in card_text.lower(),
            }
        )
        if len(items) >= 6:
            break

    # Prefer items that actually match the query tokens.
    tokens = [t for t in re.findall(r"[a-z]{3,}", query.lower()) if t not in ("the", "and", "for")]
    if tokens:
        matched = [
            it for it in items if any(token in it["name"].lower() for token in tokens)
        ]
        if matched:
            items = matched
    if items:
        return items

    # 2) Fallback: embedded JSON state (Next.js data, JSON-LD, etc.).
    for script in soup.find_all("script"):
        text = script.string or script.get_text() or ""
        if '"price"' not in text and "<!--" not in text:
            continue
        candidate = text.strip()
        if candidate.startswith("{") or candidate.startswith("["):
            try:
                items = items_from_json_payload(json.loads(candidate), fallback_url)
            except (ValueError, TypeError):
                items = []
            if items:
                return items
    return items


# --------------------------------------------------------------------------
# Live browser fetch (Playwright, persistent logged-in profile per platform)
# --------------------------------------------------------------------------


async def fetch_platform_items(
    platform: str, query: str, pincode: str, location: str
) -> List[Dict[str, Any]]:
    try:
        from playwright.async_api import async_playwright
    except ImportError as exc:  # pragma: no cover - environment dependent
        raise HTTPException(
            status_code=503,
            detail="Playwright is not installed on this PC. Run: py -m pip install playwright && py -m playwright install chromium",
        ) from exc

    from urllib.parse import quote_plus

    search_url = PLATFORMS[platform]["search_url"].format(q=quote_plus(query))
    profile_dir = PROFILE_ROOT / platform
    profile_dir.mkdir(parents=True, exist_ok=True)

    async with _lock_for(platform):
        async with async_playwright() as pw:
            context = await pw.chromium.launch_persistent_context(
                user_data_dir=str(profile_dir),
                headless=HEADLESS,
                viewport={"width": 1280, "height": 800},
                locale="en-IN",
            )
            try:
                page = context.pages[0] if context.pages else await context.new_page()
                await page.goto(search_url, wait_until="domcontentloaded", timeout=30_000)
                # Give the SPA time to render live prices for this exact query.
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    await page.wait_for_timeout(3_000)
                await page.wait_for_timeout(1_500)
                html = await page.content()
            finally:
                await context.close()

    return items_from_html(html, query, search_url)


# --------------------------------------------------------------------------
# HTTP API
# --------------------------------------------------------------------------

app = FastAPI(title="LoveBot Feed-B live price service")


@app.get("/health")
async def health() -> Dict[str, Any]:
    try:
        import playwright  # noqa: F401

        browser_ready = True
    except ImportError:
        browser_ready = False
    return {
        "ok": True,
        "service": "price-feed-b",
        "platforms": sorted(PLATFORMS.keys()),
        "browserReady": browser_ready,
        "authRequired": bool(get_api_key()),
        "checkedAt": datetime.now(timezone.utc).isoformat(),
    }


@app.get("/search", dependencies=[Depends(require_api_key)])
async def search(
    platform: str = Query(...),
    query: str = Query(...),
    pincode: str = Query(default=""),
    location: str = Query(default=""),
) -> JSONResponse:
    platform_key = platform.strip().lower()
    if platform_key not in PLATFORMS:
        raise HTTPException(
            status_code=400,
            detail=f"unsupported platform '{platform}'. Supported: {sorted(PLATFORMS)}",
        )
    if not query.strip():
        raise HTTPException(status_code=400, detail="query is required")
    try:
        items = await asyncio.wait_for(
            fetch_platform_items(platform_key, query.strip(), pincode.strip(), location.strip()),
            timeout=SEARCH_TIMEOUT_S,
        )
    except asyncio.TimeoutError:
        raise HTTPException(status_code=504, detail="live fetch timed out; try again")
    return JSONResponse(
        {
            "ok": True,
            "platform": PLATFORMS[platform_key]["name"],
            "platformKey": platform_key,
            "query": query.strip(),
            "pincode": pincode.strip() or None,
            "location": location.strip() or None,
            "source": f"Feed-B {PLATFORMS[platform_key]['name']} (local browser)",
            "collectedAt": datetime.now(timezone.utc).isoformat(),
            "items": items,
        }
    )


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host=LISTEN_HOST, port=LISTEN_PORT)
