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
import hmac
import json
import os
import re
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional

from bs4 import BeautifulSoup
from fastapi import Depends, FastAPI, Header, HTTPException, Query
from fastapi.responses import JSONResponse
from pydantic import BaseModel

BASE_DIR = Path(__file__).parent
PROFILE_ROOT = BASE_DIR / "browser-profiles"
LISTEN_HOST = os.environ.get("PRICE_FEED_HOST", "127.0.0.1")
LISTEN_PORT = int(os.environ.get("PRICE_FEED_PORT", "17861"))
# Headed by default: Zepto/Blinkit serve blank pages to headless browsers
# (verified live), while a visible window with a logged-in profile renders
# the real search results with prices. Set PRICE_FEED_HEADLESS=1 to try
# headless on platforms that allow it.
HEADLESS = os.environ.get("PRICE_FEED_HEADLESS", "0") in ("1", "true", "yes")
# The public tunnel (Cloudflare) cuts a single HTTP request at ~100 s, so every
# browser operation must finish inside that window. A per-platform search is
# capped below it and returns a TIMEOUT part instead of hanging.
SEARCH_TIMEOUT_S = float(os.environ.get("PRICE_FEED_SEARCH_TIMEOUT_S", "75"))
# "All results" is bounded by what each site exposes. We scroll/paginate until
# the page stops growing, then cap per platform so one request cannot run
# forever. The cap is disclosed to callers (hasMore/capReached) - never
# presented as the complete catalogue.
MAX_ITEMS_PER_PLATFORM = int(os.environ.get("PRICE_FEED_MAX_ITEMS", "100"))
MAX_SCROLLS = int(os.environ.get("PRICE_FEED_MAX_SCROLLS", "3"))
MAX_PAGES = int(os.environ.get("PRICE_FEED_MAX_PAGES", "2"))
# Multi-platform fan-out returns partial results rather than letting one slow
# site hold the whole answer past the caller's patience. The public tunnel cuts
# a request at ~100 s, so a platform gets BUDGET s of work and the fan-out
# waits a little longer for an honest per-platform timeout.
PLATFORM_BUDGET_S = float(os.environ.get("PRICE_FEED_PLATFORM_BUDGET_S", "60"))
FANOUT_TIMEOUT_S = float(os.environ.get("PRICE_FEED_FANOUT_TIMEOUT_S", "80"))
# Default fan-out for "price of X" when the user names no platform.
ALL_SEARCH_PLATFORMS = ("blinkit", "instamart", "zepto", "amazon", "flipkart")

# Exact platform URLs (single source of truth for Feed-B). Search patterns
# were verified live where possible (Zepto, Instamart, District). Login uses
# the same mechanism Zepto already uses: one persistent, isolated browser
# profile per platform (browser-profiles/<key>/), headed one-time login via
# login.py, session/cookies persisted by Chromium itself — never stored by us.
PLATFORMS: Dict[str, Dict[str, str]] = {
    # --- Groceries / quick commerce ---
    "zepto": {
        "name": "Zepto",
        "search_url": "https://zepto.com/search?query={q}",
        "login_url": "https://zepto.com/",
        "cart_url": "https://www.zeptonow.com/cart",
    },
    "blinkit": {
        "name": "Blinkit",
        "search_url": "https://blinkit.com/s/?q={q}",
        "login_url": "https://blinkit.com/",
        "cart_url": "https://blinkit.com/cart",
    },
    "instamart": {
        "name": "Swiggy Instamart",
        "search_url": "https://instamart.in/search?query={q}",
        # Instamart login is the Swiggy account popup on the homepage.
        "login_url": "https://instamart.in/",
        "cart_url": "https://instamart.in/cart",
    },
    # --- Food delivery ---
    "zomato": {
        "name": "Zomato",
        "search_url": "https://www.zomato.com/chennai/restaurants?q={q}",
        "login_url": "https://www.zomato.com/login",
    },
    "swiggy": {
        "name": "Swiggy",
        "search_url": "https://www.swiggy.com/search?query={q}",
        # Swiggy has no /login page (404); login is a homepage popup.
        "login_url": "https://www.swiggy.com/",
    },
    # --- Movies & entertainment ---
    "bookmyshow": {
        "name": "BookMyShow",
        "search_url": "https://in.bookmyshow.com/explore/home/chennai",
        "login_url": "https://in.bookmyshow.com/explore/home/chennai",
    },
    "district": {
        "name": "District by Zomato",
        "search_url": "https://www.district.in/search?tabId=FOR_YOU&search={q}",
        "login_url": "https://www.district.in/",
    },
    # --- Electronics & price comparison ---
    "amazon": {
        "name": "Amazon India",
        "search_url": "https://www.amazon.in/s?k={q}",
        "login_url": "https://www.amazon.in/ap/signin",
        "cart_url": "https://www.amazon.in/gp/cart/view.html",
        "orders_url": "https://www.amazon.in/gp/your-account/order-history",
    },
    "flipkart": {
        "name": "Flipkart",
        "search_url": "https://www.flipkart.com/search?q={q}",
        "login_url": "https://www.flipkart.com/account/login",
        "cart_url": "https://www.flipkart.com/viewcart",
        "orders_url": "https://www.flipkart.com/account/orders",
    },
    # --- Fashion ---
    "meesho": {
        "name": "Meesho",
        "search_url": "https://www.meesho.com/search?q={q}",
        "login_url": "https://www.meesho.com/",
    },
    "myntra": {
        "name": "Myntra",
        "search_url": "https://www.myntra.com/search?text={q}",
        "login_url": "https://www.myntra.com/login",
    },
    # --- Buses & trains (form-driven; see fetch_platform_items) ---
    "redbus": {
        "name": "redBus",
        "search_url": "https://www.redbus.in/bus-tickets/{from}-to-{to}?onward={date}",
        "login_url": "https://www.redbus.in/",
        "orders_url": "https://www.redbus.in/mybookings",
    },
    "irctc": {
        "name": "IRCTC",
        "search_url": "https://www.irctc.co.in/nget/train-search",
        "login_url": "https://www.irctc.co.in/nget/train-search",
        "orders_url": "https://www.irctc.co.in/nget/user-profile/my-profile",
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
    if not hmac.compare_digest(presented, expected):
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


_AMAZON_ASIN_RES = [
    re.compile(r"/dp/([A-Z0-9]{10})\b"),
    re.compile(r"/gp/aw/d/([A-Z0-9]{10})\b"),
    re.compile(r"/gp/product/([A-Z0-9]{10})\b"),
    re.compile(r"[?&](?:asin|ASIN)=([A-Z0-9]{10})\b"),
]


def amazon_asin_from_url(url: Any) -> Optional[str]:
    """Extract an Amazon ASIN from plain, /dp/, /gp/aw/d/ or sponsored
    redirect URLs (the real target sits percent-encoded in the r= param)."""
    if not url:
        return None
    from urllib.parse import unquote

    text = unquote(str(url))
    for pattern in _AMAZON_ASIN_RES:
        m = pattern.search(text)
        if m:
            return m.group(1)
    return None


def normalize_amazon_url(url: Any) -> Optional[str]:
    asin = amazon_asin_from_url(url)
    return f"https://www.amazon.in/dp/{asin}" if asin else None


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
        mrp = parse_money(_first_value(raw, _MRP_KEYS))
        raw_percent = parse_money(_first_value(raw, ("discountPercent", "discount_percent", "discount")))
        percent = round(raw_percent) if raw_percent and 0 < raw_percent < 100 else None
        if percent is None and mrp and mrp > price:
            percent = round(((mrp - price) / mrp) * 100)
        items.append(
            {
                "name": name[:160],
                "price": price,
                "mrp": mrp,
                "discount": f"{percent}% off" if percent else None,
                "discountPercent": percent,
                "quantity": _first_value(raw, ("quantity", "packSize", "pack_size", "weight", "unit")),
                "brand": _first_value(raw, ("brand",)),
                "url": _abs_url(fallback_url, url if isinstance(url, str) else None),
                "urlConfidence": "product",
                "imageUrl": next(
                    (v for v in (_first_value(raw, ("imageUrl", "image_url", "thumbnail", "thumbnailUrl", "searchImage")),) if isinstance(v, str) and v.startswith("http")),
                    None,
                ),
                "inStock": raw.get("inStock", raw.get("in_stock", True)) is not False,
            }
        )
    return items[:6]


def _card_name(card_text: str) -> Optional[str]:
    """Product name = first plausible line in the card (cards render
    name before description/pack/rating). Prefer multi-word lines so a lone
    brand word on some layouts does not win over the full name."""
    candidates: List[str] = []
    for line in card_text.splitlines():
        cleaned = re.sub(r"\s+", " ", line).strip(" •|")
        cleaned = re.sub(r"^\d{1,3}\.\s+", "", cleaned)
        if not (4 <= len(cleaned) <= 200):
            continue
        # Journey/label lines that sit next to prices are not product names.
        if cleaned.lower() in ("onwards", "direct bus", "sponsored", "ad", "return", "upto", "price", "let us know", "view details", "customer ratings"):
            continue
        if cleaned.lower().startswith("you are seeing"):
            continue
        # Promo banners are not products (e.g. Instamart "FREE DELIVERY" strip).
        if "free delivery" in cleaned.lower() or cleaned.lower().startswith(("offer", "sale ends")):
            continue
        if cleaned.lower().startswith(("save up", "save upto")) or "bank credit card" in cleaned.lower():
            continue
        if "seeing this ad" in cleaned.lower() or cleaned.lower().startswith("sponsored"):
            continue
        if "₹" in cleaned or "%" in cleaned or re.search(r"\b(off|discount|added|add)\b", cleaned, re.I):
            continue
        if not re.search(r"[A-Za-z]{3,}", cleaned):
            continue
        candidates.append(cleaned)
    for candidate in candidates:
        if len(re.findall(r"[A-Za-z]{3,}", candidate)) >= 2:
            return candidate
    # Single-word lines are labels/codes (CASH300, FIRST, View details…),
    # never product names on their own. Headings are handled separately.
    return None


def _find_card(element):
    """Climb from a price text node to its product card element + text.

    Preferred stops: an <a> ancestor (product link card, e.g. Zepto/Zomato)
    or a data-asin ancestor (Amazon result card). Otherwise the smallest
    ancestor (<=400 chars) with a plausible name line, remembered as a
    fallback while climbing continues to look for a link/card ancestor.
    """
    card = element
    fallback = None
    fallback_text = ""
    for _ in range(30):
        if card is None:
            break
        if getattr(card, "name", None) in ("script", "style"):
            return None, ""
        card_text = card.get_text("\n")
        if hasattr(card, "get") and card.get("data-asin"):
            return card, card_text
        if getattr(card, "name", None) == "a":
            # A link containing a name/heading is the product card (Zepto,
            # Zomato). A bare price link (Amazon) is not — keep climbing.
            if _card_name(card_text) or _heading_name(card):
                return card, card_text
            if fallback is None:
                fallback = (card, card_text)
            card = card.parent
            continue
        if len(card_text) > 3000:
            return fallback if fallback is not None else (card, card_text)
        # Remember the first small named ancestor; a later named section
        # replaces a bare price-link fallback (Amazon nested cards).
        if _card_name(card_text) and len(card_text) <= 1200:
            if fallback is None or getattr(fallback[0], "name", None) == "a":
                fallback = (card, card_text)
        card = card.parent
    return fallback if fallback is not None else (card, "")


def _is_chrome(element) -> bool:
    """True when the node lives in page chrome (header/nav/filters/forms) —
    prices there are promos/filters, never search products."""
    cur = element
    for _ in range(8):
        if cur is None:
            break
        name = getattr(cur, "name", None)
        # Note: <form> is NOT chrome by itself — Amazon wraps its whole
        # search-results list in a form; nav searchbars are caught by the
        # "nav-" class token below instead.
        if name in ("header", "nav", "aside", "select", "option", "script", "style"):
            return True
        classes = " ".join(cur.get("class") or []).lower() if hasattr(cur, "get") else ""
        if any(token in classes for token in ("nav-", "desktop-nav", "filter", "sidebar", "header")):
            return True
        cur = cur.parent
    return False


def _brand_line(card_text: str, heading: str) -> Optional[str]:
    """A short brand line printed above a product heading (Amazon ad cards).

    Amazon renders the brand on its own line immediately before the <h2>
    title. The heading alone ("26g High Protein Masala Oats 750g") then
    misses the brand token, so a strict Pintola query wrongly drops a real
    Pintola product. Only a single brand-like word is accepted; UI labels
    such as ADD / Sponsored are rejected.
    """
    heading_norm = re.sub(r"\s+", " ", heading or "").strip().lower()
    if not heading_norm:
        return None
    lines = [re.sub(r"\s+", " ", line).strip() for line in card_text.splitlines()]
    lines = [line for line in lines if line]
    ui_words = {
        "add", "buy", "cart", "sponsored", "ad", "offer", "deal", "new",
        "save", "free", "prime", "best", "seller", "choice", "open", "view",
        "best seller", "amazon's choice", "amazon\u2019s choice",
    }
    for idx, line in enumerate(lines):
        if heading_norm in line.lower():
            for prev in reversed(lines[max(0, idx - 4):idx]):
                low = prev.lower().strip(" .:|")
                if low in ui_words or low.startswith("you are seeing"):
                    continue
                # Amazon rank labels ("Best seller", "in Porridge") sit above
                # the brand line and are not brands.
                if re.match(r"^(?:in|#\d+\s+in)\s+", low):
                    continue
                if _is_junk_name(prev):
                    continue
                if not re.fullmatch(r"[A-Za-z][A-Za-z&'’.\- ]{2,24}", prev):
                    return None
                if len(prev.split()) > 3 or prev.isupper() and low not in ui_words and len(prev) < 5:
                    return None
                if low in ui_words:
                    return None
                return prev
            return None
    return None


def _heading_name(card) -> Optional[str]:
    """Prefer a real heading (h1-h6) as the product name when present."""
    if card is None or not hasattr(card, "find_all"):
        return None
    best: Optional[str] = None
    for tag in ("h1", "h2", "h3", "h4", "h5", "h6"):
        for heading in card.find_all(tag):
            text = re.sub(r"\s+", " ", heading.get_text(" ")).strip()
            text = re.sub(r"\s*star-fill\s*$", "", text).strip()
            if 4 <= len(text) <= 200 and (best is None or len(text) > len(best)):
                best = text
    return best


_RS_RE = re.compile(r"\bRs[.\s-]*([0-9][0-9,]*(?:\.[0-9]+)?)", re.I)


def _card_amounts(card_text: str) -> List[float]:
    """₹ amounts in a card, skipping offer lines ('FLAT ₹250 OFF', '40% OFF')
    so a discount value is never mistaken for the selling price. Also accepts
    'Rs. 592' / 'Rs-1799' spellings used by Myntra-style cards."""
    amounts: List[float] = []
    # A unit price often spans lines inside parentheses:
    #   ( ₹657.50 ₹657.50 / kg )
    # Remove the whole group before looking for a selling price, otherwise the
    # per-kg figure becomes a fake 60%-off MRP.
    card_text = re.sub(
        r"\([^()]*?/\s*(?:kg|g|gm|gms|grams?|ml|l|ltr|litre|litres?|serving|unit|pc|piece|pieces|count)\b[^()]*?\)",
        " ",
        card_text,
        flags=re.I,
    )
    lines = card_text.splitlines()
    for idx, line in enumerate(lines):
        if re.search(r"\boff\b|cashback|wallet|coupon", line, re.I):
            continue
        # "FREE delivery on orders over ₹149" is a delivery threshold, not a
        # product price; taking it made an ad card look like a ₹149 item.
        # Strip the clause instead of the whole line so a genuine price that
        # shares the line still counts.
        line = re.sub(
            r"(?:free\s+)?delivery[^.\n]*?₹\s*[\d,.]+|"
            r"(?:on\s+)?orders?\s+over\s+₹\s*[\d,.]+|"
            r"shipping[^.\n]*?₹\s*[\d,.]+",
            " ",
            line,
            flags=re.I,
        )
        # Unit-price fragments ("₹19.9/100 g", "₹657.50 / kg", "per 100ml")
        # are not selling prices — picking them produced the ₹99-style
        # artifacts and inflated the MRP. Remove just the fragment.
        line = re.sub(
            r"₹\s*[\d,.]+\s*(?:/|per)\s*(?:\d+\s*)?"
            r"(?:kg|g|gm|gms|grams?|ml|l|ltr|litre|litres?|serving|unit|pc|piece|pieces|count)\b",
            " ",
            line,
            flags=re.I,
        )
        # Discount badges often split across lines ("₹1" / "OFF") — the
        # amount line alone looks like a price; skip only when the next
        # line is exactly the OFF fragment (not "(67% OFF)" MRP lines).
        next_line = lines[idx + 1] if idx + 1 < len(lines) else ""
        if next_line.strip().upper() == "OFF":
            continue
        amounts.extend(a for a in (parse_money(m) for m in _RUPEE_RE.findall(line)) if a)
        amounts.extend(a for a in (parse_money(m) for m in _RS_RE.findall(line)) if a)
    return amounts


def _looks_multi_product(card, card_text: str) -> bool:
    """True when the parsed container actually holds several product cards.

    Search grids sometimes sit between a stray price (variant dropdown, quick
    view) and its product card, so the generic climb lands on a container with
    many products. Taking min() over that text invents prices like ₹19 for a
    1 kg tub. A real single card has one selling price plus at most a struck
    MRP; it never has many distinct pack sizes and rupee amounts.
    """
    # The most reliable signal: the container links to more than one product.
    if card is not None and hasattr(card, "find_all"):
        product_links = set()
        for anchor in card.find_all("a", href=True):
            href = str(anchor.get("href") or "")
            if any(token in href for token in ("/pn/", "/prid/", "/item/", "/dp/", "/p/")):
                product_links.add(href.split("?")[0])
        if len(product_links) >= 2:
            return True
        asins = {
            str(node.get("data-asin") or "")
            for node in card.find_all(attrs={"data-asin": True})
        }
        if len({a for a in asins if a}) >= 2:
            return True
    # Content grams ("26g protein", "9.6g fibre") are not pack sizes; only
    # count plausible package sizes so a 1 kg oats tub is not misread.
    distinct_sizes = {
        (kind, round(amount, 3))
        for kind, amount in _quantity_specs(card_text)
        if (kind == "mass" and amount >= 50)
        or (kind == "volume" and amount >= 100)
        or (kind == "count" and amount >= 2)
    }
    amounts = {round(a, 2) for a in _card_amounts(card_text)}
    return len(distinct_sizes) >= 3 or len(amounts) >= 5


def _listing_items(soup, fallback_url: str) -> List[Dict[str, Any]]:
    """Unpriced listing cards (e.g. District/Zomato search results: restaurant
    or movie names + links, prices only on detail pages). Returns items with
    price=None so callers show them honestly as unpriced listings."""
    from urllib.parse import urljoin

    items: List[Dict[str, Any]] = []
    seen = set()

    def _add(name: str, card, subline: Optional[str]) -> None:
        cleaned = re.sub(r"\s+", " ", name).strip()
        if not (4 <= len(cleaned) <= 140) or cleaned.lower() in seen:
            return
        if _is_junk_name(cleaned):
            return
        # Footer/nav headings from listing pages are never results.
        if cleaned.lower() in (
            "about us", "support & legal", "support", "explore", "apps",
            "traveller tools", "company", "policies", "redbus", "book",
            "global sites", "our partners", "live tracking",
            "sorry, you have been blocked", "you are unable to access bookmyshow.com",
            "why have i been blocked?", "what can i do to resolve this?",
            "attention required! | cloudflare",
        ):
            return
        # IRCTC page headings ("Welcome to IRCTC", ...) are not trains:
        # a genuine train listing name carries its number or EXP marker.
        if "irctc" in (fallback_url or "") and not (
            re.search(r"\d{4,5}", cleaned) or " exp" in cleaned.lower()
        ):
            return
        seen.add(cleaned.lower())
        anchor = _card_anchor(card)
        href = anchor.get("href") if anchor else None
        url = urljoin(fallback_url, href) if href else fallback_url
        items.append(
            {
                "name": cleaned,
                "price": None,
                "mrp": None,
                "discount": None,
                "discountPercent": None,
                "quantity": None,
                "brand": None,
                "variant": subline,
                "url": url,
                "urlConfidence": "product",
                "imageUrl": _card_image_url(card, fallback_url),
                "inStock": True,
                "matchConfidence": "tokens",
            }
        )

    for heading in soup.find_all(["h1", "h2", "h3", "h4", "h5", "h6"]):
        name = heading.get_text(" ")
        if not (4 <= len(name.strip()) <= 140):
            continue
        card = heading
        for _ in range(4):
            if card is None or getattr(card, "name", None) == "a":
                break
            card = card.parent
        if card is None:
            card = heading
        lines = [l.strip() for l in card.get_text("\n").splitlines() if l.strip()]
        subline = next((l for l in lines if l != name.strip() and len(l) <= 120), None)
        _add(name, card, subline)
        if len(items) >= MAX_ITEMS_PER_PLATFORM:
            return items

    if not items:
        for anchor in soup.find_all("a", href=True):
            if anchor.find("img") is None:
                continue
            lines = [l.strip() for l in anchor.get_text("\n").splitlines() if l.strip()]
            if len(lines) < 2:
                continue
            _add(lines[0], anchor, lines[1] if len(lines) > 1 else None)
            if len(items) >= MAX_ITEMS_PER_PLATFORM:
                break
    return items


def _table_items(soup, fallback_url: str) -> List[Dict[str, Any]]:
    """Result-table rows (e.g. IRCTC train list): rows mentioning a 5-digit
    train number or a ₹ fare become items (name = train cell, price = fare)."""
    items: List[Dict[str, Any]] = []
    seen = set()
    for row in soup.find_all("tr"):
        cells = [c.get_text(" ").strip() for c in row.find_all(["td", "th"])]
        cells = [c for c in cells if c]
        if len(cells) < 3:
            continue
        row_text = " ".join(cells)
        amounts = _card_amounts(row_text)
        train_match = re.search(r"\b\d{5}\b", row_text)
        if not amounts and not train_match:
            continue
        name_cell = next((c for c in cells if train_match and train_match.group(0) in c), None)
        if not name_cell:
            name_cell = max(cells, key=len)
        name = re.sub(r"\s+", " ", name_cell).strip()[:160]
        if len(name) < 4 or name.lower() in seen:
            continue
        seen.add(name.lower())
        variant = next((c for c in cells if c != name_cell and len(c) <= 160), None)
        items.append(
            {
                "name": name,
                "price": min(amounts) if amounts else None,
                "mrp": max(amounts) if len(amounts) > 1 and max(amounts) > min(amounts) else None,
                "quantity": _card_quantity(row_text),
                "brand": None,
                "variant": variant,
                "url": fallback_url,
                "inStock": True,
            }
        )
        if len(items) >= 6:
            break
    return items


def _train_card_items(soup, fallback_url: str) -> List[Dict[str, Any]]:
    """IRCTC-style result cards: a line like 'NAME (12345)' plus HH:MM times.
    Fares often sit behind a Refresh/login click, so price may be absent —
    those items honestly carry price=None with the train name/number."""
    items: List[Dict[str, Any]] = []
    seen = set()
    processed = set()
    for element in soup.find_all(string=lambda t: t and re.search(r"\(\d{5}\)", t)):
        # Climb past the name node itself until the card text includes times.
        card = element.parent
        card_text = ""
        for _ in range(7):
            if card is None or getattr(card, "name", None) in ("script", "style"):
                card = None
                card_text = ""
                break
            card_text = card.get_text("\n")
            if re.search(r"\b\d{1,2}:\d{2}\b", card_text) or len(card_text) > 600:
                break
            card = card.parent
        if not card_text or card is None or id(card) in processed:
            continue
        processed.add(id(card))
        lines = [l.strip() for l in card_text.splitlines() if l.strip()]
        name_line = next((l for l in lines if re.search(r"\(\d{5}\)", l)), None)
        if not name_line:
            continue
        dedupe_key = name_line.lower()
        if dedupe_key in seen:
            continue
        seen.add(dedupe_key)
        amounts = _card_amounts(card_text)
        time_line = next((l for l in lines if re.search(r"\b\d{1,2}:\d{2}\b", l)), None)
        items.append(
            {
                "name": re.sub(r"\s+", " ", name_line)[:160],
                "price": min(amounts) if amounts else None,
                "mrp": None,
                "quantity": _card_quantity(card_text),
                "variant": _card_time_range(card_text),
                "brand": None,
                "variant": time_line,
                "url": fallback_url,
                "inStock": True,
            }
        )
        if len(items) >= 6:
            break
    return items


def _token_variants(token: str):
    """Singular/plural variants so 'tomatoes' matches a 'Tomato' listing
    (verified live: Zepto tomato search returned honest-empty before)."""
    t = re.sub(r"[^a-z0-9]", "", str(token or "").lower())
    if not t:
        return []
    variants = [t]
    if t.endswith("oes") and len(t) > 4:
        variants.append(t[:-2])
    elif t.endswith("ies") and len(t) > 4:
        variants.append(t[:-3] + "y")
    elif t.endswith("s") and len(t) > 3:
        variants.append(t[:-1])
    return variants


def _matches_tokens(name: str, tokens) -> bool:
    """Lenient token match used for non-shopping listings (movies, buses,
    restaurants) where a title need not contain every query word."""
    haystack = re.sub(r"[^a-z0-9]", "", name.lower())
    return any(
        variant in haystack
        for t in tokens if t
        for variant in _token_variants(t)
    )


# Words that describe the request, not the product. Stripping them is what
# makes "what is the price of pintola protein oats" match only Pintola oats
# instead of every oats listing on the page.
_QUERY_STOPWORDS = frozenset(
    {
        "what", "whats", "is", "the", "a", "an", "of", "for", "on", "in", "at",
        "to", "me", "my", "please", "price", "prices", "cost", "costs", "buy",
        "purchase", "order", "online", "india", "indian", "show", "find",
        "search", "get", "how", "much", "does", "do", "available",
        "availability", "best", "cheapest", "lowest", "compare", "vs", "and",
        "with", "near", "nearby", "delivery", "today", "now", "rupees", "rs",
        "inr", "rate", "rates", "mrp", "discount", "offer", "offers",
        # platform names are search filters, never product-name tokens
        "zepto", "blinkit", "instamart", "swiggy", "amazon", "flipkart",
        "meesho", "myntra", "bigbasket", "jiomart", "dmart",
        "size", "colour", "color", "pack", "packet",
        # pack-size units are parsed separately; they are not name tokens
        "kg", "kgs", "g", "gm", "gms", "gram", "grams", "ml", "l", "ltr",
        "ltrs", "litre", "litres", "pcs", "pc", "piece", "pieces",
    }
)

_QUANTITY_SPEC_RE = re.compile(
    r"\b(\d+(?:\.\d+)?)\s*(kg|kgs|g|gm|gms|grams?|ml|l|ltr|litre|litres?|ltrs?|pcs?|pieces?)\b",
    re.I,
)


def _normalize_quantity(amount: float, unit: str):
    u = unit.lower()
    if u.startswith("kg"):
        return ("mass", amount * 1000.0)
    if u in ("g", "gm", "gms", "gram", "grams"):
        return ("mass", amount)
    if u in ("l", "ltr", "ltrs", "litre", "litres"):
        return ("volume", amount * 1000.0)
    if u == "ml":
        return ("volume", amount)
    if u.startswith("pc") or u.startswith("piece"):
        return ("count", amount)
    return (u, amount)


def _quantity_specs(text: str):
    """Normalized pack sizes in a query/title so '1 kg' matches '1000 g'."""
    specs = []
    for match in _QUANTITY_SPEC_RE.finditer(text or ""):
        try:
            specs.append(_normalize_quantity(float(match.group(1)), match.group(2)))
        except ValueError:
            continue
    return specs


def _query_tokens(query: str):
    """Significant product tokens in request order, stopwords removed."""
    tokens = []
    # Pack sizes are compared separately, so "1 kg" must not become a name
    # token that a "1000 g" listing can never contain.
    text = _QUANTITY_SPEC_RE.sub(" ", query or "")
    for word in re.findall(r"[A-Za-z0-9]+", text):
        low = word.lower()
        if len(low) < 2 or low in _QUERY_STOPWORDS:
            continue
        if low.isdigit() and len(low) < 2:
            continue
        tokens.append(low)
    return list(dict.fromkeys(tokens))


def _strict_product_matches(name: str, query: str) -> bool:
    """True only when the title contains EVERY significant query token
    (with plural/size variants) and, when the user gave a pack size, the
    title's pack size is compatible. This is the fix for 'Pintola protein
    oats' returning unrelated oats."""
    tokens = _query_tokens(query)
    if not tokens:
        return True
    if _is_junk_name(name):
        return False
    haystack = re.sub(r"[^a-z0-9]", "", (name or "").lower())
    if not all(
        any(variant in haystack for variant in _token_variants(token))
        for token in tokens
    ):
        return False
    specs = _quantity_specs(query)
    if specs:
        name_specs = _quantity_specs(name)
        # A listing without a visible pack size can still be the product; it
        # is shown but marked quantity-unverified. A conflicting size is not.
        if name_specs:
            available = {(kind, round(amount, 3)) for kind, amount in name_specs}
            return all((kind, round(amount, 3)) in available for kind, amount in specs)
    return True


def _match_confidence(name: str, query: str) -> str:
    tokens = _query_tokens(query)
    if not tokens:
        return "unknown"
    normalized = re.sub(r"[^a-z0-9 ]", " ", (name or "").lower())
    phrase = " ".join(tokens)
    if phrase in re.sub(r"\s+", " ", normalized):
        return "exact"
    haystack = re.sub(r"[^a-z0-9]", "", (name or "").lower())
    if all(any(v in haystack for v in _token_variants(t)) for t in tokens):
        return "tokens"
    return "related"


def _matches_query(name: str, query: str, fallback_url: str) -> bool:
    """Shopping pages are filtered strictly; other listings stay lenient so
    movie/bus/train parsing is not broken by product-only rules."""
    if _is_shopping_url(fallback_url):
        return _strict_product_matches(name, query)
    tokens = [t for t in re.findall(r"[a-z]{3,}", (query or "").lower())]
    return _matches_tokens(name, tokens)


_JUNK_NAME_PREFIXES = (
    "quick filters",
    "sort by",
    "sort:",
    "filters",
    "filter by",
    "welcome to irctc",
    "welcome to",
    "you are seeing",
)


def _is_junk_name(name: Any) -> bool:
    """Filter-bar headings, page chrome and welcome banners that parsers
    sometimes pick up as product/train names (e.g. Instamart 'Quick
    filters' with a ₹99 chip price, IRCTC 'Welcome to IRCTC' headings).
    Junk must never reach the UI as a priced result."""
    low = re.sub(r"\s+", " ", str(name or "")).strip().lower()
    if not low:
        return True
    # Search-result headers ("Showing results for ...") contain the query
    # words and a nearby number, so they can masquerade as the cheapest
    # product unless rejected by shape.
    if re.search(r"\b(?:showing|see|view)\s+(?:results?|items?|products?)\s+for\b", low):
        return True
    if low.startswith(("results for", "search results", "search result", "showing results")):
        return True
    if "स्वागत" in low or "welcome to irctc" in low:
        return True
    if low in (
        "live tracking", "global sites", "our partners", "book",
        "add", "buy now", "view all", "see all", "show more", "load more",
        "sponsored", "ad", "ads", "results", "sort", "sort by", "filters",
        "popular", "recommended", "similar products", "more",
    ):
        return True
    return any(
        low == p or low.startswith(p + " ") or low.startswith(p + "·") or low.startswith(p + ":")
        for p in _JUNK_NAME_PREFIXES
    )


_SHOPPING_HOSTS = (
    "amazon.in",
    "flipkart.com",
    "myntra.com",
    "meesho.com",
    "zepto.com",
    "zeptonow.com",
    "blinkit.com",
    "instamart.in",
)


def _is_shopping_url(fallback_url: str) -> bool:
    return any(h in (fallback_url or "") for h in _SHOPPING_HOSTS)


# ---------------------------------------------------------------------------
# District movie showtimes / seat layout (pure parsers, unit-tested)
# ---------------------------------------------------------------------------
_TIME_CHIP_RE = re.compile(r"^\d{1,2}:\d{2}\s*(AM|PM)$", re.I)
_CERT_LINE_RE = re.compile(r"^(U/A|UA|A|U|PG|PG-13|R)(\d{0,2}\+?)?\s*\|")
_FORMAT_TOKENS = {"2D", "3D", "4DX", "IMAX", "MX4D", "4K LASER", "LASER"}
_LANGUAGE_LINES = {
    "tamil", "hindi", "telugu", "malayalam", "kannada", "english",
    "english subtitle", "tamil, hindi", "hindi, tamil",
}


def parse_district_showtime_lines(lines: List[str]) -> List[Dict[str, Any]]:
    """Parse a District theatre page's innerText lines into per-movie
    showtime blocks. Verified live layout:
        <Movie title>
        UA16+ | Tamil            <- certificate | languages line
        Action, Drama, Thriller  <- genre/details
        Tamil                    <- language/format detail lines
        09:00 AM                 <- showtime chips, one per line
        ...
        <Next movie title> ...
    Pure function (no browser) so it is unit-testable."""
    shows: List[Dict[str, Any]] = []
    current: Optional[Dict[str, Any]] = None
    title: Optional[str] = None
    for raw in lines or []:
        line = re.sub(r"\s+", " ", str(raw)).strip()
        if not line:
            continue
        if _TIME_CHIP_RE.match(line):
            if current is not None:
                current["times"].append(line)
            continue
        if _CERT_LINE_RE.match(line):
            current = {
                "movie": title or "",
                "meta": line,
                "details": [],
                "times": [],
            }
            shows.append(current)
            title = None
            continue
        upper = line.upper()
        is_format_line = upper in _FORMAT_TOKENS or line.lower() in _LANGUAGE_LINES
        if current is not None and (not current["times"] or is_format_line):
            if len(line) <= 80:
                current["details"].append(line)
            continue
        if current is not None and current["times"]:
            # A non-format line after times started = next movie title.
            title = line
            current = None
            continue
        title = line
    out: List[Dict[str, Any]] = []
    for show in shows:
        if not show["movie"] or not show["times"]:
            continue
        lang = None
        meta_parts = [p.strip() for p in show["meta"].split("|", 1)]
        if len(meta_parts) > 1 and meta_parts[1]:
            lang = meta_parts[1].split(",")[0].strip().title()
        fmt = None
        for detail in show["details"]:
            token = detail.strip().upper()
            if token in _FORMAT_TOKENS:
                fmt = token
                break
        out.append(
            {
                "movie": show["movie"],
                "language": lang,
                "format": fmt,
                "times": show["times"],
            }
        )
    return out


_SEAT_ARIA_RE = re.compile(
    r"(available|unavailable)\s*seat,\s*class\s+([^,]+),\s*row\s+(\S+),\s*column\s+(\d+)"
    r"(?:,\s*price\s+(\d+(?:\.\d+)?))?",
    re.I,
)


def parse_district_seat_aria(label: Any) -> Optional[Dict[str, Any]]:
    """District seat aria-labels look like:
    'available  seat, class EXECUTIVE, row L, column 3, price 183'."""
    match = _SEAT_ARIA_RE.search(str(label or ""))
    if not match:
        return None
    status = "AVAILABLE" if match.group(1).lower() == "available" else "OCCUPIED"
    row = match.group(3).strip()
    column = int(match.group(4))
    return {
        "row": row,
        "seatNumber": f"{row}{column}",
        "column": column,
        "category": match.group(2).strip().title(),
        "price": float(match.group(5)) if match.group(5) else None,
        "status": status,
    }


def _collect_json_items(soup, fallback_url: str) -> List[Dict[str, Any]]:
    """Embedded JSON state from all scripts (handles prefixed assignments
    like Myntra's window.__myx = {...}), deduplicated by name+price."""
    merged: List[Dict[str, Any]] = []
    seen = set()
    for script in soup.find_all("script"):
        text = script.string or script.get_text() or ""
        if '"price"' not in text:
            continue
        start = text.find("{")
        end = text.rfind("}")
        if start < 0 or end <= start:
            continue
        try:
            payload = json.loads(text[start : end + 1])
        except (ValueError, TypeError):
            continue
        for it in items_from_json_payload(payload, fallback_url):
            key = (it["name"].lower(), it["price"])
            if key in seen:
                continue
            seen.add(key)
            merged.append(it)
            if len(merged) >= MAX_ITEMS_PER_PLATFORM * 3:
                return merged
    return merged


_TIME_RANGE_RE = re.compile(r"\b(\d{1,2}:\d{2})\s*(?:—|–|-)\s*(\d{1,2}:\d{2})\b")


def _card_time_range(card_text: str) -> Optional[str]:
    match = _TIME_RANGE_RE.search(card_text)
    if match:
        return f"{match.group(1)} - {match.group(2)}"
    # Times often sit on separate lines (departure / arrival columns).
    times = re.findall(r"\b(\d{1,2}:\d{2})\b", card_text)
    if len(times) >= 2:
        return f"{times[0]} - {times[1]}"
    return None


def _abs_url(base: str, href) -> str:
    if not href or not isinstance(href, str):
        return base
    from urllib.parse import urljoin

    joined = urljoin(base, href)
    return joined if joined.startswith("http") else base


def _resolve_asset_url(value: Any, base_url: str) -> Optional[str]:
    if not value or not isinstance(value, str):
        return None
    value = value.strip()
    if not value or value.startswith("data:"):
        return None
    from urllib.parse import urljoin

    resolved = urljoin(base_url or "", value)
    return resolved if resolved.startswith("http") else None


def _srcset_first_url(value: str) -> Optional[str]:
    """First candidate of a srcset ('a.jpg 1x, b.jpg 2x')."""
    if not value or not isinstance(value, str):
        return None
    first = value.split(",")[0].strip().split(" ")[0].strip()
    return first or None


def _card_image_url(card, base_url: str = ""):
    """Product image across common lazy-loading layouts. Zepto/Blinkit/
    Instamart/Amazon/Flipkart all use at least one of these attributes, and
    several use relative or srcset URLs.

    Some layouts put the price/name in a wrapper that sits just inside the
    picture. When the chosen card has no <img>, a couple of ancestors are
    checked so the card still shows its real photo (never a stock image)."""
    if card is None or isinstance(card, str) or not hasattr(card, "find"):
        return None

    def _from_node(node):
        img = node.find("img")
        candidates = []
        if img is not None:
            for attr in ("src", "data-src", "data-lazy-src", "data-original", "data-old-hires"):
                value = img.get(attr)
                # Some sites put a whole srcset into data-src.
                if value and isinstance(value, str) and re.search(r"\s\d+(?:\.\d+)?x\b", value):
                    value = _srcset_first_url(value)
                candidates.append(value)
            for attr in ("srcset", "data-srcset"):
                candidates.append(_srcset_first_url(img.get(attr) or ""))
        for source in node.find_all("source"):
            candidates.append(_srcset_first_url(source.get("srcset") or source.get("data-srcset") or ""))
        for candidate in candidates:
            resolved = _resolve_asset_url(candidate, base_url)
            if resolved:
                return resolved
        return None

    found = _from_node(card)
    if found:
        return found
    node = card
    for _ in range(3):
        node = getattr(node, "parent", None)
        if node is None or getattr(node, "name", None) in ("body", "html"):
            break
        try:
            if len(node.get_text(" ", strip=True)) > 2000:
                break
        except Exception:
            break
        found = _from_node(node)
        if found:
            return found
    return None


_PRODUCT_URL_PATTERNS: Dict[str, tuple] = {
    "zepto": (r"/product/", r"/pn/"),
    "blinkit": (r"/prid/",),
    "instamart": (r"/product/", r"/item/"),
    "amazon": (r"/dp/", r"/gp/product/", r"/gp/aw/d/"),
    "flipkart": (r"/p/",),
    "meesho": (r"/product/", r"/p/"),
    "myntra": (r"/buy/", r"/product/"),
}


def _valid_product_url(platform: str, url: str) -> bool:
    if not url or not url.startswith("http"):
        return False
    patterns = _PRODUCT_URL_PATTERNS.get(str(platform or "").lower())
    if not patterns:
        return True
    path = re.sub(r"^https?://[^/]+", "", url.split("?")[0])
    return any(re.search(pattern, path, re.I) for pattern in patterns)


def _best_product_url(card, fallback_url: str, platform: str) -> str:
    """The exact product-detail URL from the card when one exists.

    Cards often contain several anchors (image, promo, rating). Prefer one
    whose path is that platform's product pattern; fall back to the card's
    first anchor resolved against the search page, and ultimately to the
    search page itself. Callers mark the latter as search-confidence.
    """
    from urllib.parse import urljoin

    if card is None or isinstance(card, str) or not hasattr(card, "find_all"):
        return fallback_url
    anchors = [card] if getattr(card, "name", None) == "a" else []
    anchors.extend(card.find_all("a", href=True))
    first_absolute = None
    for anchor in anchors:
        href = anchor.get("href") if hasattr(anchor, "get") else None
        if not href:
            continue
        joined = urljoin(fallback_url, href)
        if not joined.startswith("http"):
            continue
        if first_absolute is None:
            first_absolute = joined
        if _valid_product_url(platform, joined):
            return joined
    return first_absolute or fallback_url


def _card_anchor(card):
    if card is None or isinstance(card, str) or not hasattr(card, "find"):
        return None
    return card if getattr(card, "name", None) == "a" else card.find("a", href=True)


_DISCOUNT_PCT_RE = re.compile(r"(\d{1,2}(?:\.\d+)?)\s*%\s*(?:off|discount)", re.I)
_DISCOUNT_AMT_RE = re.compile(r"(?:₹|rs\.?)\s*([\d,]+(?:\.\d+)?)\s*off\b", re.I)


def _card_discount(card_text: str, price: Optional[float], mrp: Optional[float]):
    """(display text, percent) from the card when present, else derived from
    MRP. Never invents a discount when neither source exists."""
    text = card_text or ""
    percent = None
    match = _DISCOUNT_PCT_RE.search(text)
    if match:
        try:
            percent = round(float(match.group(1)))
        except ValueError:
            percent = None
    label = None
    amount_match = _DISCOUNT_AMT_RE.search(text)
    if amount_match:
        label = f"₹{amount_match.group(1)} off"
    if percent is None and price and mrp and mrp > price:
        percent = round(((mrp - price) / mrp) * 100)
    if percent is not None and not (0 < percent < 100):
        percent = None
    if not label and percent:
        label = f"{percent}% off"
    return label, percent


def parse_cart_snapshot(
    html: str, base_url: str, platform: str = ""
) -> List[Dict[str, Any]]:
    """Best-effort cart line items from a rendered cart page.

    Every provider renders its cart differently, so this looks for the
    smallest container that has both a product image and a rupee amount,
    which is true of the cart rows on all five supported platforms. It never
    invents values: a row without a readable price is skipped.
    """
    soup = BeautifulSoup(html or "", "html.parser")
    rows: List[Dict[str, Any]] = []
    seen = set()
    candidates = list(soup.find_all(["div", "li", "article", "tr"]))
    candidates.sort(key=lambda el: len(el.get_text(" ", strip=True)))
    for card in candidates:
        text = card.get_text(" ", strip=True)
        if not text or not (15 <= len(text) <= 600):
            continue
        if "₹" not in text and not re.search(r"\brs\.?\s*\d", text, re.I):
            continue
        if card.find("img") is None:
            continue
        if "you may also" in text.lower() or "similar products" in text.lower():
            continue
        # Both helpers expect one rendered line per element: with space-joined
        # text the "25% off" badge shares a line with the price and the whole
        # line is discarded as a discount.
        lines_text = card.get_text("\n", strip=True)
        amounts = _card_amounts(lines_text)
        if not amounts:
            continue
        name = _card_name(lines_text)
        if not name or len(name) < 5 or _is_junk_name(name):
            continue
        key = name.lower()
        if key in seen:
            continue
        seen.add(key)
        price = min(amounts)
        mrp = max(amounts) if len(amounts) > 1 and max(amounts) > price else None
        discount, discount_percent = _card_discount(text, price, mrp)
        url = _best_product_url(card, base_url, platform)
        rows.append(
            {
                "name": name,
                "price": price,
                "mrp": mrp,
                "discount": discount,
                "discountPercent": discount_percent,
                "quantity": _card_quantity(text),
                "imageUrl": _card_image_url(card, base_url),
                "url": url,
                "urlConfidence": "product" if _valid_product_url(platform, url) else "search",
            }
        )
        if len(rows) >= 50:
            break
    # Smallest (innermost) containers are the real rows; larger wrappers
    # contain every row and would otherwise win.
    return rows


def _card_quantity(card_text: str, name: str = "") -> Optional[str]:
    """Pack size of the product, not the protein/fibre content.

    Amazon titles read "26g High Protein ... 400g"; taking the first spec
    reported "26g" for a 400 g pack. Prefer the largest pack-like size in the
    product name, falling back to the whole card.
    """
    specs = []
    for source in (name, card_text):
        for match in _QUANTITY_SPEC_RE.finditer(source or ""):
            try:
                kind, amount = _normalize_quantity(float(match.group(1)), match.group(2))
            except ValueError:
                continue
            if (kind == "mass" and amount >= 10) or kind in ("volume", "count"):
                specs.append(((kind, amount), match.group(0)))
        # Keep collecting from both sources: the title may mention only
        # "26g protein" while the pack size ("1 kg") sits on the next line.
    if specs:
        _, raw = max(specs, key=lambda pair: pair[0][1])
        return re.sub(r"\s+", " ", raw).strip()
    return None


_HOST_PLATFORM_HINTS = (
    ("zeptonow", "zepto"),
    ("zepto", "zepto"),
    ("blinkit", "blinkit"),
    ("instamart", "instamart"),
    ("amazon", "amazon"),
    ("flipkart", "flipkart"),
    ("meesho", "meesho"),
    ("myntra", "myntra"),
    ("district", "district"),
    ("zomato", "zomato"),
    ("redbus", "redbus"),
    ("irctc", "irctc"),
)


def _infer_platform(url: str) -> str:
    haystack = (url or "").lower()
    for needle, platform in _HOST_PLATFORM_HINTS:
        if needle in haystack:
            return platform
    return ""


def items_from_html(
    html: str, query: str, fallback_url: str, platform: str = ""
) -> List[Dict[str, Any]]:
    """Extract priced product cards from a rendered search page. Live page only.

    DOM search-result cards are authoritative for the query, so they are
    tried first. Embedded JSON state is only a fallback — pages also embed
    unrelated recommendation widgets whose products must not win.
    """
    soup = BeautifulSoup(html, "html.parser")
    platform = platform or _infer_platform(fallback_url)

    # 1) DOM cards containing a ₹ price. A product card is typically an <a>
    #    wrapping ADD + ₹price + name + pack size + rating; stop climbing at
    #    the first <a> ancestor or the smallest ancestor with a name.
    items: List[Dict[str, Any]] = []
    seen = set()
    processed_cards = set()
    for element in soup.find_all(
        string=lambda t: t and ("₹" in t or re.search(r"\bRs[.\s-]*\d", t))
    ):
        if element.parent is not None and element.parent.name in ("script", "style"):
            continue
        if _is_chrome(element):
            continue
        card, card_text = _find_card(element)
        if not card_text or card is None or id(card) in processed_cards:
            continue
        processed_cards.add(id(card))
        # On shopping hosts the climb can land on a grid fragment holding
        # several products; its mixed prices must never become one price.
        if _is_shopping_url(fallback_url) and _looks_multi_product(card, card_text):
            continue
        # Prices come from the whole card (selling + struck MRP), not one span.
        # Only ₹-prefixed amounts on non-offer lines count.
        amounts = _card_amounts(card_text)
        if not amounts:
            continue
        heading = _heading_name(card)
        candidate = _card_name(card_text)
        if heading and _is_junk_name(heading):
            heading = None
        name = heading or candidate
        # Amazon/Flipkart ad cards print the brand on its own line just above
        # the title. Without it a real Pintola item fails the strict query
        # matcher ("Pintola protein oats" needs the brand token).
        if heading:
            brand = _brand_line(card_text, heading)
            if brand and brand.lower() not in heading.lower():
                name = f"{brand} {heading}"
        # Brand-heading layouts (Myntra: brand h3 + product line beneath):
        # combine a short heading with the next product line when distinct.
        if heading and len(heading) < 40:
            rest = "\n".join(l for l in card_text.splitlines() if l.strip() != heading)
            product_line = _card_name(rest)
            if (
                product_line
                and product_line != heading
                and heading not in product_line
                and product_line not in heading
                and len(re.findall(r"[A-Za-z]{3,}", product_line)) >= 3
            ):
                name = f"{heading} {product_line}"
        if not name or _is_junk_name(name):
            continue
        # Selling price is the lowest genuine amount; MRP is a larger struck amount.
        price = min(amounts)
        mrp = max(amounts) if len(amounts) > 1 and max(amounts) > price else None
        discount, discount_percent = _card_discount(card_text, price, mrp)
        dedupe_key = (name.lower(), price)
        if dedupe_key in seen:
            continue
        seen.add(dedupe_key)
        product_url = _best_product_url(card, fallback_url, platform)
        items.append(
            {
                "name": name,
                "price": price,
                "mrp": mrp,
                "discount": discount,
                "discountPercent": discount_percent,
                "quantity": _card_quantity(card_text, name),
                "variant": _card_time_range(card_text),
                "brand": None,
                "url": product_url,
                "urlConfidence": "product" if _valid_product_url(platform, product_url) else "search",
                "imageUrl": _card_image_url(card, fallback_url),
                "inStock": "out of stock" not in card_text.lower(),
                "matchConfidence": _match_confidence(name, query),
                "_cardLen": len(card_text),
            }
        )
        if len(items) >= MAX_ITEMS_PER_PLATFORM * 3:
            break

    # Prefer items that actually match the query (promo-labeled cards are
    # already excluded as names, so an unmatched list here is genuine results
    # whose titles use different words than the query).
    tokens = [t for t in re.findall(r"[a-z]{3,}", query.lower()) if t not in ("the", "and", "for")]
    # Real product cards are small; merged containers (SEO text, filter bars,
    # whole grids) are large. Rank by card size so genuine cards win the cap.
    items.sort(key=lambda it: it.get("_cardLen", 9999))
    if tokens:
        # Time-range cards (bus/train departures) are trusted: operator names
        # never contain route tokens. Shopping pages use the strict matcher.
        matched = [
            it for it in items
            if _matches_query(it["name"], query, fallback_url) or it.get("variant")
        ]
        if matched:
            items = matched
        elif _is_shopping_url(fallback_url):
            # Nothing on a shopping/grocery results page matches the request:
            # report honestly empty instead of unrelated products/prices.
            return []
    if items:
        # Relevance first, then the cheapest exact match. No 10/20-result cap:
        # return every unique card the live page exposed, up to the
        # configurable per-platform ceiling.
        confidence_rank = {"exact": 0, "tokens": 1, "related": 2, "unknown": 3}
        items.sort(
            key=lambda it: (
                confidence_rank.get(it.get("matchConfidence"), 3),
                it.get("price") if it.get("price") is not None else 10**9,
                it.get("_cardLen", 9999),
            )
        )
        items = items[:MAX_ITEMS_PER_PLATFORM]
        for it in items:
            it.pop("_cardLen", None)
        return items

    # 1a) Embedded JSON state (e.g. Myntra window.__myx searchData products).
    # Token-filtered so unrelated widget JSON cannot win over real results.
    json_items = _collect_json_items(soup, fallback_url)
    if json_items:
        if tokens:
            matched_json = [
                it for it in json_items if _matches_query(it["name"], query, fallback_url)
            ]
            if matched_json:
                return matched_json[:MAX_ITEMS_PER_PLATFORM]
        else:
            return json_items[:MAX_ITEMS_PER_PLATFORM]

    # 1b) Bare-integer price cards (e.g. Instamart, where ₹ is a CSS
    #     pseudo-element and DOM text is just "30"). Only used when no
    #     ₹-text cards were found; integer-only amounts (no decimals) avoid
    #     mistaking ratings like 4.8 for prices.
    numeric_items: List[Dict[str, Any]] = []
    numeric_seen = set()
    numeric_processed = set()
    for element in soup.find_all(
        string=lambda t: t and re.fullmatch(r"[0-9][0-9,]*", t.strip() or "")
    ):
        if element.parent is not None and element.parent.name in ("script", "style"):
            continue
        if _is_chrome(element):
            continue
        card, card_text = _find_card(element)
        if not card_text or card is None or id(card) in numeric_processed:
            continue
        numeric_processed.add(id(card))
        amounts = [
            a
            for a in (
                parse_money(line)
                for line in card_text.splitlines()
                if re.fullmatch(r"[0-9][0-9,]*", line.strip() or "")
            )
            if a
        ]
        if not amounts:
            continue
        heading = _heading_name(card)
        if heading and _is_junk_name(heading):
            heading = None
        name = heading or _card_name(card_text)
        if not name or _is_junk_name(name):
            continue
        price = min(amounts)
        mrp = max(amounts) if len(amounts) > 1 and max(amounts) > price else None
        discount, discount_percent = _card_discount(card_text, price, mrp)
        dedupe_key = (name.lower(), price)
        if dedupe_key in numeric_seen:
            continue
        numeric_seen.add(dedupe_key)
        product_url = _best_product_url(card, fallback_url, platform)
        numeric_items.append(
            {
                "name": name,
                "price": price,
                "mrp": mrp,
                "discount": discount,
                "discountPercent": discount_percent,
                "quantity": _card_quantity(card_text),
                "variant": _card_time_range(card_text),
                "brand": None,
                "url": product_url,
                "urlConfidence": "product" if _valid_product_url(platform, product_url) else "search",
                "imageUrl": _card_image_url(card, fallback_url),
                "inStock": "out of stock" not in card_text.lower(),
                "matchConfidence": _match_confidence(name, query),
                "_cardLen": len(card_text),
            }
        )
        if len(numeric_items) >= MAX_ITEMS_PER_PLATFORM * 3:
            break
    numeric_items.sort(key=lambda it: it.get("_cardLen", 9999))
    if tokens:
        matched_numeric = [
            it for it in numeric_items
            if _matches_query(it["name"], query, fallback_url) or it.get("variant")
        ]
        if matched_numeric:
            numeric_items = matched_numeric
        elif _is_shopping_url(fallback_url):
            numeric_items = []
    if numeric_items:
        numeric_items = numeric_items[:MAX_ITEMS_PER_PLATFORM]
        for it in numeric_items:
            it.pop("_cardLen", None)
        return numeric_items

    # 1b2) Result tables (IRCTC train list): train number/fare rows.
    table_items = _table_items(soup, fallback_url)
    if table_items:
        return table_items

    # 1b3) Train result cards (IRCTC div cards with '(12345)' + times).
    train_items = _train_card_items(soup, fallback_url)
    if train_items:
        return train_items

    # 1c) Unpriced listings (District/Zomato/BookMyShow search results show
    #     names + links; prices live on detail pages). Honest price=None.
    listing_items = _listing_items(soup, fallback_url)
    if tokens:
        matched_listings = [
            it for it in listing_items if _matches_query(it["name"], query, fallback_url)
        ]
        if matched_listings:
            listing_items = matched_listings
    if listing_items:
        return listing_items

    return []


# --------------------------------------------------------------------------
# Live browser fetch (Playwright, persistent logged-in profile per platform)
# --------------------------------------------------------------------------


_REDBUS_CITY_ALIASES = {
    # redBus uses its legacy city names in search URLs; "Bengaluru" returns
    # an empty results page (verified live in TC-08), "bangalore" works.
    "bengaluru": "bangalore",
    "mysuru": "mysore",
}


def _slugify(value: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", value.strip().lower())
    slug = re.sub(r"-{2,}", "-", slug).strip("-")
    return _REDBUS_CITY_ALIASES.get(slug, slug)


def _tomorrow_ist_iso() -> str:
    from datetime import timedelta

    ist = timezone(timedelta(hours=5, minutes=30))
    return (datetime.now(ist).date() + timedelta(days=1)).isoformat()


def _redbus_search_url(from_city: str, to_city: str, date_iso: str) -> str:
    """redBus pattern: /bus-tickets/<from>-to-<to>?onward=DD-Mon-YYYY (site-native format)."""
    try:
        from datetime import datetime as _dt

        onward = _dt.strptime(date_iso, "%Y-%m-%d").strftime("%d-%b-%Y")
    except (ValueError, TypeError):
        onward = date_iso
    return f"https://www.redbus.in/bus-tickets/{_slugify(from_city)}-to-{_slugify(to_city)}?onward={onward}"


def _clean_city_name(text: str) -> str:
    """Strip trailing itinerary words/dates a free-text route query adds
    after the city ('Salem buses 2026-12-13' -> 'Salem')."""
    cleaned = re.sub(
        r"\b(buses?|bus tickets?|tickets?|trains?|tomorrow|today|tonight)\b.*$",
        "",
        text.strip(),
        flags=re.I,
    )
    cleaned = re.sub(r"\b\d{4}-\d{2}-\d{2}\b.*$", "", cleaned).strip()
    cleaned = re.sub(r"\s+(on|for|from)\s*$", "", cleaned, flags=re.I).strip()
    return re.sub(r"\s+", " ", cleaned).strip(" ,-")


def _parse_route_query(query: str):
    match = re.match(r"^(.+?)\s+to\s+(.+)$", query.strip(), re.I)
    if match:
        src = re.sub(
            r"^(show|find|search|get|book)?\s*(buses?|trains?)?\s*(from\s+)?",
            "",
            match.group(1).strip(),
            flags=re.I,
        )
        return _clean_city_name(src), _clean_city_name(match.group(2))
    return query.strip(), ""


async def _irctc_pick_station(page, selector: str, text: str) -> None:
    """Type a station and pick its autocomplete entry (token-matched).
    Best-effort: falls back to ArrowDown+Enter. Never bypasses OTP/CAPTCHA —
    if IRCTC demands verification, the search simply yields no results."""
    box = page.locator(selector).first
    await box.click(timeout=10_000)
    await box.fill("")
    await box.press_sequentially(text, delay=50)
    token = text.strip().upper()
    picked = False
    for _ in range(12):
        await page.wait_for_timeout(400)
        items = page.locator(".ui-menu-item, .ui-autocomplete li, li[role='option']")
        count = await items.count()
        for i in range(min(count, 12)):
            try:
                label = await items.nth(i).inner_text(timeout=800)
            except Exception:
                continue
            if token in label.upper():
                await items.nth(i).click(timeout=5_000)
                picked = True
                break
        if picked or count:
            break
    if not picked:
        await page.keyboard.press("ArrowDown")
        await page.keyboard.press("Enter")
    await page.wait_for_timeout(500)


async def _irctc_fill_and_search(page, from_station: str, to_station: str, date_iso: str) -> None:
    try:
        await page.locator("button:has-text('English')").first.click(timeout=3_000)
        await page.wait_for_timeout(1_000)
    except Exception:
        pass
    if from_station:
        await _irctc_pick_station(page, "#origin", from_station)
    if to_station:
        await _irctc_pick_station(page, "#destination", to_station)
    try:
        from datetime import datetime as _dt

        date_text = _dt.strptime(date_iso, "%Y-%m-%d").strftime("%d/%m/%Y")
    except (ValueError, TypeError):
        date_text = date_iso
    picked = False
    if date_text:
        # Preferred: open the Angular datepicker and really click the day
        # cell (fill()+events alone leave the model at today on IRCTC).
        try:
            # Type the date slowly + Tab: PrimeNG commits the model on
            # typed input; calendar-cell clicks and fill() do not (verified
            # live — search silently fell back to today with those).
            box = page.locator("#jDate")
            await box.click(timeout=5_000)
            await page.keyboard.press("Control+A")
            await box.press_sequentially(date_text, delay=80)
            await page.wait_for_timeout(500)
            await page.keyboard.press("Tab")
            await page.wait_for_timeout(500)
            picked = (await box.input_value()).strip() == date_text
        except Exception:
            picked = False
        if not picked:
            try:
                await page.locator("#jDate").fill(date_text)
            except Exception:
                pass
            try:
                await page.evaluate(
                    f"""() => {{ const el = document.querySelector('#jDate'); if (el) {{ el.removeAttribute('readonly'); el.value = '{date_text}'; el.dispatchEvent(new Event('input', {{bubbles:true}})); el.dispatchEvent(new Event('change', {{bubbles:true}})); el.dispatchEvent(new Event('blur', {{bubbles:true}})); }} }}"""
                )
            except Exception:
                pass
    if not picked:
        # Only dismiss the calendar on the fallback path — Escape after a
        # real day-cell click reverts the Angular date model to today.
        await page.keyboard.press("Escape")
    await page.wait_for_timeout(600)
    await page.evaluate(
        """() => { const b = Array.from(document.querySelectorAll('button')).find(x => (x.innerText||'').includes('Search Trains')); if (b) b.click(); }"""
    )


# Worker platformKeys sometimes differ from Feed-B keys (e.g. the Worker's
# Instamart def uses key "swiggy_instamart"); normalize at the boundary.
PLATFORM_ALIASES = {
    "swiggy_instamart": "instamart",
    "grofers": "blinkit",
}


def normalize_platform(platform: str) -> str:
    key = platform.strip().lower()
    return PLATFORM_ALIASES.get(key, key)


async def _verify_top_item_price(page, url: str) -> Optional[float]:
    """Open a product page and read its actual current selling price.
    Amazon: prioritized price selectors. Flipkart/generic: the largest
    non-struck exact ₹ amount element on the page. Returns None when the
    price cannot be verified (caller keeps the search-listing price)."""
    try:
        await page.goto(url, wait_until="domcontentloaded", timeout=30_000)
        try:
            await page.wait_for_load_state("networkidle", timeout=6_000)
        except Exception:
            pass
        await page.wait_for_timeout(1_200)
        price_text = await page.evaluate(
            """() => {
                const sels = [
                    '#corePriceDisplay_desktop_feature_div .a-offscreen',
                    '#apex_desktop .a-offscreen',
                    '#priceblock_ourprice',
                    '#priceblock_dealprice',
                    '.a-price .a-offscreen'
                ];
                for (const s of sels) {
                    const el = document.querySelector(s);
                    if (el && (el.innerText || '').trim()) return (el.innerText || '').trim();
                }
                const cands = [];
                for (const el of document.querySelectorAll('*')) {
                    const t = (el.textContent || '').trim();
                    if (!/^₹[\\d,]+(\\.\\d+)?$/.test(t) || el.children.length > 1) continue;
                    const cs = getComputedStyle(el);
                    if ((cs.textDecorationLine || '').includes('line-through')) continue;
                    const r = el.getBoundingClientRect();
                    if (r.width < 10 || r.height < 8) continue;
                    cands.push({t, area: r.width * r.height});
                }
                cands.sort((a, b) => b.area - a.area);
                return cands.length ? cands[0].t : '';
            }"""
        )
        return parse_money(price_text)
    except Exception:
        return None


async def _verify_product_page(page, url: str) -> Dict[str, Any]:
    """Open a PDP and return its real title/price/image so a listing price
    can be corrected only when the page is the same product (title tokens
    match). Never substitutes a different variant."""
    try:
        await page.goto(url, wait_until="domcontentloaded", timeout=30_000)
        try:
            await page.wait_for_load_state("networkidle", timeout=6_000)
        except Exception:
            pass
        await page.wait_for_timeout(1_000)
        data = await page.evaluate(
            """() => {
                const pick = (sels) => {
                    for (const s of sels) {
                        const el = document.querySelector(s);
                        const t = el ? (el.innerText || el.textContent || '').trim() : '';
                        if (t) return t;
                    }
                    return '';
                };
                const title = pick(['#productTitle', 'h1', 'h1 span', '[class*="product-title"]', '[class*="ProductTitle"]']);
                const price = pick([
                    '#corePriceDisplay_desktop_feature_div .a-offscreen',
                    '#apex_desktop .a-offscreen',
                    '#priceblock_ourprice', '#priceblock_dealprice',
                    '.a-price .a-offscreen', '[class*="price"] .a-offscreen',
                    '[class*="Price"]', '[class*="price"]'
                ]);
                const img = document.querySelector('meta[property="og:image"]');
                return { title: title.slice(0, 220), price, imageUrl: img ? img.content : '' };
            }"""
        )
        price = parse_money(data.get("price"))
        if not price:
            price = await _verify_top_item_price(page, url)
        return {
            "title": str(data.get("title") or "").strip(),
            "price": price,
            "imageUrl": _resolve_asset_url(data.get("imageUrl"), page.url),
            "url": page.url,
        }
    except Exception:
        return {}


async def _scroll_results(page, max_scrolls: int = 0, deadline: float = 0.0) -> None:
    """Scroll the live results page until it stops growing. This is what
    replaces the old fixed 2-scroll batch and lets every below-fold card
    enter the DOM (up to the per-platform ceiling)."""
    limit = max_scrolls or MAX_SCROLLS
    stable = 0
    last_height = -1
    for _ in range(limit):
        if deadline and time.time() > deadline - 4:
            break
        try:
            height = await page.evaluate(
                "() => Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0)"
            )
            await page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 0.9))")
            await page.wait_for_timeout(700)
            new_height = await page.evaluate(
                "() => Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0)"
            )
        except Exception:
            break
        if new_height <= last_height:
            stable += 1
            if stable >= 2:
                break
        else:
            stable = 0
        last_height = new_height


async def _click_next_page(page) -> bool:
    """Best-effort next-page click (Amazon pagination and Flipkart 'Next')."""
    selectors = (
        "a.s-pagination-next:not(.s-pagination-disabled)",
        "a[aria-label='Next']",
        "a[rel='next']",
        "a[aria-label='Next page']",
    )
    for selector in selectors:
        try:
            locator = page.locator(selector).first
            if await locator.count() == 0:
                continue
            await locator.scroll_into_view_if_needed(timeout=2_000)
            await locator.click(timeout=5_000)
            return True
        except Exception:
            continue
    try:
        locator = page.get_by_role("link", name=re.compile(r"^\s*next\s*$", re.I)).first
        if await locator.count() == 0:
            return False
        await locator.click(timeout=4_000)
        return True
    except Exception:
        return False


def _merge_items(groups: List[List[Dict[str, Any]]], cap: int) -> List[Dict[str, Any]]:
    """Merge pages/platform groups, de-duplicating by canonical product URL
    (falling back to name+price) and preserving first-seen order."""
    merged: List[Dict[str, Any]] = []
    seen = set()
    for group in groups:
        for item in group or []:
            url = str(item.get("url") or "").split("?")[0]
            key = url if item.get("urlConfidence") == "product" and url else (
                str(item.get("name") or "").lower(),
                item.get("price"),
            )
            if key in seen:
                continue
            seen.add(key)
            merged.append(item)
    return merged[:cap]


async def fetch_platform_items(
    platform: str,
    query: str,
    pincode: str,
    location: str,
    from_station: str = "",
    to_station: str = "",
    date_iso: str = "",
    diagnostics: Optional[Dict[str, Any]] = None,
    deadline: float = 0.0,
    deep: bool = True,
) -> List[Dict[str, Any]]:
    platform = normalize_platform(platform)
    diag = diagnostics if diagnostics is not None else {}
    diag.setdefault("platformKey", platform)
    started_at = time.time()

    def mark(label: str) -> None:
        diag.setdefault("timings", []).append([label, round(time.time() - started_at, 1)])

    def remaining() -> float:
        """Seconds left in this platform's budget (large when unbounded)."""
        return (deadline - time.time()) if deadline else 10_000.0

    try:
        from playwright.async_api import async_playwright
    except ImportError as exc:  # pragma: no cover - environment dependent
        raise HTTPException(
            status_code=503,
            detail="Playwright is not installed on this PC. Run: py -m pip install playwright && py -m playwright install chromium",
        ) from exc

    from urllib.parse import quote_plus

    route_from, route_to = _parse_route_query(query)
    from_city = (from_station or route_from).strip()
    to_city = (to_station or route_to).strip()
    journey_date = (date_iso or _tomorrow_ist_iso()).strip()
    if platform == "redbus":
        search_url = _redbus_search_url(from_city, to_city, journey_date)
    elif platform == "irctc":
        search_url = PLATFORMS[platform]["search_url"]
    else:
        search_url = PLATFORMS[platform]["search_url"].format(q=quote_plus(query))
    profile_dir = PROFILE_ROOT / platform
    profile_dir.mkdir(parents=True, exist_ok=True)
    verified_items = None
    extra_pages_html: List[str] = []
    final_url = search_url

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
                # Amazon/Flipkart serve heavy pages; under the 5-platform
                # fan-out their main document can need >30 s of CPU. The
                # budget checks below still bound the total work.
                search_goto_timeout = 45_000 if platform in ("amazon", "flipkart") else 30_000
                await page.goto(search_url, wait_until="domcontentloaded", timeout=search_goto_timeout)
                mark("goto")
                if platform == "irctc":
                    try:
                        await _irctc_fill_and_search(page, from_city, to_city, journey_date)
                    except Exception:
                        pass  # honest empty result if IRCTC blocks automation/login/captcha
                # Give the SPA time to render live prices for this exact query.
                # Keep waits tight: pages with analytics polling never reach
                # networkidle, and every extra second risks Worker timeouts.
                marketplace = platform in ("amazon", "flipkart")
                if marketplace:
                    # Amazon/Flipkart poll forever; wait for the result cards
                    # instead of a network state that never arrives.
                    try:
                        await page.wait_for_selector(
                            "div[data-component-type='s-search-result'], div[data-id]",
                            timeout=max(2_000, min(12_000, int(remaining() * 1_000) - 6_000)),
                        )
                    except Exception:
                        pass
                else:
                    try:
                        await page.wait_for_load_state(
                            "networkidle", timeout=max(1_000, min(6_000, int(remaining() * 1_000) - 4_000))
                        )
                    except Exception:
                        pass
                    try:
                        await page.wait_for_function(
                            "() => document.body && document.body.innerText && document.body.innerText.length > 500",
                            timeout=max(1_000, min(8_000, int(remaining() * 1_000) - 2_000)),
                        )
                    except Exception:
                        pass
                await page.wait_for_timeout(800)
                mark("render")
                # Lazy-rendered result lists: scroll until the page stops
                # growing so every available card enters the DOM. Amazon and
                # Flipkart render their whole first page up front, and a
                # scroll triggers a 30-50 s main-thread freeze there, so they
                # use pagination instead (deep mode).
                if platform in (
                    "myntra", "meesho", "zepto", "blinkit", "instamart", "redbus",
                ):
                    await _scroll_results(page, deadline=deadline)
                html = await page.content()
                mark("content")
                # Amazon/Flipkart paginate instead of infinite-scrolling;
                # collect the next page(s) too so the result list is not
                # limited to one page. Only for deep single-platform searches
                # with a healthy budget — a fan-out must stay inside the
                # tunnel window.
                if platform in ("amazon", "flipkart") and deep and remaining() > 30:
                    for _ in range(max(0, MAX_PAGES - 1)):
                        if remaining() < 25:
                            break
                        if not await _click_next_page(page):
                            break
                        try:
                            await page.wait_for_load_state(
                                "domcontentloaded",
                                timeout=max(3_000, min(10_000, int(remaining() * 1_000) - 8_000)),
                            )
                        except Exception:
                            pass
                        await page.wait_for_timeout(1_200)
                        await _scroll_results(page, deadline=deadline)
                        extra_pages_html.append(await page.content())
                mark("pagination")
                final_url = page.url
                # Price verification (spec §5.5): open the top results' actual
                # product pages and correct a listing price only when the PDP
                # title still matches the requested product. A different
                # variant is flagged, never relabelled as the request. Only a
                # bounded number of candidates: a PDP visit is ~10-30 s.
                if platform in ("amazon", "flipkart") and deep and remaining() > 25:
                    try:
                        prefetched = items_from_html(html, query, search_url, platform)
                        if platform == "amazon":
                            for _item in prefetched:
                                _clean = normalize_amazon_url(_item.get("url"))
                                if _clean:
                                    _item["url"] = _clean
                        verify_limit = 1 if platform == "amazon" else 2
                        for candidate in prefetched[:verify_limit]:
                            if remaining() < 22:
                                break
                            candidate_url = candidate.get("url")
                            if not candidate_url or not _valid_product_url(platform, candidate_url):
                                continue
                            try:
                                page_data = await asyncio.wait_for(
                                    _verify_product_page(page, candidate_url),
                                    timeout=max(8, min(15, remaining() - 8)),
                                )
                            except (asyncio.TimeoutError, Exception):
                                continue
                            page_price = page_data.get("price")
                            if not page_price:
                                continue
                            page_title = page_data.get("title") or ""
                            if page_title and not _strict_product_matches(page_title, query):
                                candidate["variantMismatch"] = True
                                continue
                            if candidate.get("price") and abs(page_price - candidate["price"]) > 0.5:
                                candidate["searchPrice"] = candidate["price"]
                            candidate["price"] = page_price
                            candidate["priceVerifiedAt"] = datetime.now(timezone.utc).isoformat()
                            if page_data.get("imageUrl") and not candidate.get("imageUrl"):
                                candidate["imageUrl"] = page_data["imageUrl"]
                        verified_items = prefetched
                    except Exception:
                        verified_items = None
                mark("verify")
            finally:
                try:
                    await asyncio.wait_for(context.close(), timeout=8)
                except Exception:
                    pass
                mark("closed")

    # Anti-bot block pages (e.g. BookMyShow Cloudflare) must yield honest
    # empty — never listings scraped from the block page itself.
    html_low = html.lower()
    if "you have been blocked" in html_low or "sorry, you have been blocked" in html_low:
        diag["status"] = "BLOCKED"
        diag["finalUrl"] = final_url
        return []
    page_groups: List[List[Dict[str, Any]]] = []
    if verified_items is not None:
        page_groups.append(verified_items)
    else:
        page_groups.append(items_from_html(html, query, search_url, platform))
    for extra_html in extra_pages_html:
        page_groups.append(items_from_html(extra_html, query, search_url, platform))
    items = _merge_items(page_groups, MAX_ITEMS_PER_PLATFORM)
    if platform == "amazon":
        # Sponsored-ad click URLs are useless for opening/reviews/cart;
        # normalize every item to its clean /dp/<ASIN> product page.
        for item in items:
            clean = normalize_amazon_url(item.get("url"))
            if clean:
                item["url"] = clean
                item["urlConfidence"] = "product"
    diag["finalUrl"] = final_url
    diag["itemCount"] = len(items)
    if items:
        diag["status"] = "OK"
    elif looks_like_login_wall(final_url, html):
        diag["status"] = "LOGIN_REQUIRED"
    else:
        diag["status"] = "EMPTY"
    return items


# --------------------------------------------------------------------------
# HTTP API
# --------------------------------------------------------------------------

def looks_like_login_wall(url: str, text: str) -> bool:
    """True when an account page bounced to a sign-in wall. Pure helper."""
    low_url = (url or "").lower()
    if any(token in low_url for token in ("signin", "sign-in", "/login", "login?")):
        return True
    low_text = (text or "").lower()[:3000]
    has_order_context = any(
        word in low_text for word in ("your orders", "my bookings", "order history", "my orders", "booking history")
    )
    return (
        "sign in" in low_text or "login to your account" in low_text or "enter email" in low_text
    ) and not has_order_context


_BOOKING_REF_RE = re.compile(r"\b(?:Order|Booking|PNR|Ticket)(?:\s*(?:ID|No|Number|Ref))?\s*[:#]?\s*([A-Z0-9][A-Z0-9-]{5,24})\b", re.I)
_BOOKING_STATUSES = ("cancelled", "canceled", "delivered", "upcoming", "completed", "confirmed", "in progress", "shipped", "travelled", "traveled")


def parse_booking_card_text(text: str) -> Dict[str, Any]:
    """Extract ref/title/status from one orders-page card's text. Pure."""
    lines = [re.sub(r"\s+", " ", l).strip() for l in (text or "").splitlines()]
    lines = [l for l in lines if l]
    ref = None
    m = _BOOKING_REF_RE.search(" ".join(lines))
    if m and re.search(r"\d", m.group(1)):
        # Real order/booking refs contain digits (402-…, TB…); words like
        # "PLACED" matched from prose ("order placed on…") are not refs.
        ref = m.group(1).strip()
    status = None
    for line in lines:
        low = line.lower()
        if any(s in low for s in _BOOKING_STATUSES) and len(line) <= 60:
            status = line
            break
    title = next((l for l in lines if not _BOOKING_REF_RE.search(l) and len(l) >= 4), None)
    return {"ref": ref, "title": title, "status": status}


class ReviewsRequest(BaseModel):
    platform: str
    url: str


async def _reviews_impl(platform: str, url: str) -> Dict[str, Any]:
    """Extract genuine customer reviews from a live product page.
    Amazon: structured review cards (rating/title/body from data-hooks).
    Flipkart: best-effort generic containers containing a star rating."""
    from playwright.async_api import async_playwright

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
                await page.goto(url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=10_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_000)
                # Scroll toward the reviews section so lazy content renders.
                try:
                    anchor = page.locator("#reviewsMedley, #productReviews").first
                    if await anchor.count() > 0:
                        await anchor.scroll_into_view_if_needed(timeout=8_000)
                    else:
                        await page.evaluate("() => window.scrollBy(0, document.body.scrollHeight * 0.6)")
                except Exception:
                    pass
                await page.wait_for_timeout(2_500)
                if platform == "amazon":
                    raw_reviews = await page.evaluate(
                        """() => {
                            const cards = Array.from(document.querySelectorAll('[data-hook="review"]'));
                            return cards.slice(0, 20).map(c => {
                                const ratingEl = c.querySelector('[data-hook="review-star-rating"]');
                                const aria = ratingEl ? (ratingEl.getAttribute('aria-label') || ratingEl.innerText || '') : '';
                                const rm = aria.match(/([0-9.]+)\\s*out of 5/i);
                                const titleEl = c.querySelector('[data-hook="reviewTitle"]');
                                const bodyEl = c.querySelector('[data-hook="reviewRichContentContainer"]') || c.querySelector('[data-hook="reviewText"]');
                                return {
                                    rating: rm ? parseFloat(rm[1]) : null,
                                    title: titleEl ? (titleEl.innerText || '').trim().slice(0, 160) : '',
                                    text: bodyEl ? (bodyEl.innerText || '').trim().slice(0, 600) : ''
                                };
                            });
                        }"""
                    )
                else:
                    raw_reviews = await page.evaluate(
                        """() => {
                            const out = [];
                            const seen = new Set();
                            const all = Array.from(document.querySelectorAll('div, span, p'));
                            for (const el of all) {
                                const cls = String(el.className || '').toLowerCase();
                                if (!cls.includes('review')) continue;
                                const txt = (el.innerText || '').trim();
                                if (txt.length < 60 || txt.length > 900 || seen.has(txt)) continue;
                                const rm = txt.match(/([0-9]+(?:\\.[0-9])?)\\s*★/);
                                if (!rm) continue;
                                seen.add(txt);
                                out.push({ rating: parseFloat(rm[1]), title: '', text: txt.slice(0, 600) });
                                if (out.length >= 12) break;
                            }
                            return out;
                        }"""
                    )
                final_url = page.url
            finally:
                await context.close()

    positives: List[Dict[str, Any]] = []
    negatives: List[Dict[str, Any]] = []
    for r in raw_reviews or []:
        rating = r.get("rating")
        text = (r.get("text") or "").strip()
        if rating is None or not text:
            continue
        item = {"rating": rating, "title": (r.get("title") or "").strip(), "text": text}
        if rating >= 4 and len(positives) < 2:
            positives.append(item)
        elif rating <= 2 and len(negatives) < 2:
            negatives.append(item)
    return {
        "ok": True,
        "platform": platform,
        "url": final_url,
        "positives": positives,
        "negatives": negatives,
        "totalCollected": len(raw_reviews or []),
        "collectedAt": datetime.now(timezone.utc).isoformat(),
    }


class SeatmapRequest(BaseModel):
    platform: str
    query: str = ""
    from_station: str = ""
    to_station: str = ""
    date: str = ""
    operator: str = ""


async def _redbus_seatmap_impl(from_city: str, to_city: str, date_iso: str, operator: str) -> Dict[str, Any]:
    """Open the exact bus on redBus, click its 'View seats', extract the
    structured seat list (aria-labels carry number/deck/type/price/status)
    and capture a live screenshot of the seat-layout panel."""
    import base64

    from playwright.async_api import async_playwright

    search_url = _redbus_search_url(from_city, to_city, date_iso or _tomorrow_ist_iso())
    profile_dir = PROFILE_ROOT / "redbus"
    profile_dir.mkdir(parents=True, exist_ok=True)

    async with _lock_for("redbus"):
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
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_000)
                # Real locator click (JS .click() does not trigger React handlers).
                click_info = {"clicked": False}
                try:
                    btn_index = await page.evaluate(
                        """(operator) => {
                            const btns = Array.from(document.querySelectorAll('button')).filter(b =>
                                (b.getAttribute('aria-label') || '').toLowerCase().startsWith('view seats for'));
                            const wanted = (operator || '').toLowerCase();
                            const idx = btns.findIndex(b => !wanted || (b.getAttribute('aria-label') || '').toLowerCase().includes(wanted));
                            return idx;
                        }""",
                        operator or "",
                    )
                    if btn_index is not None and btn_index >= 0:
                        target = page.locator('button[aria-label^="View seats for"]').nth(btn_index)
                        trip_id = await target.evaluate(
                            "el => { const li = el.closest('li'); return li ? (li.id || '') : ''; }"
                        )
                        aria_label = await target.get_attribute("aria-label") or ""
                        await target.scroll_into_view_if_needed()
                        await target.click(timeout=10_000)
                        click_info = {
                            "clicked": True,
                            "tripId": trip_id or "",
                            "operator": re.sub(r"^View seats for\s*", "", aria_label, flags=re.I).strip(),
                        }
                except Exception:
                    click_info = {"clicked": False}
                if not click_info.get("clicked"):
                    click_info = await page.evaluate(
                        """(operator) => {
                            const btns = Array.from(document.querySelectorAll('button'));
                            const wanted = operator ? operator.toLowerCase() : '';
                            const btn = btns.find(b => {
                                const aria = (b.getAttribute('aria-label') || '').toLowerCase();
                                return aria.startsWith('view seats') && (!wanted || aria.includes(wanted));
                            });
                            if (!btn) return { clicked: false };
                            btn.scrollIntoView({ block: 'center' });
                            const card = btn.closest('li');
                            const tripId = card ? (card.id || '') : '';
                            const aria = btn.getAttribute('aria-label') || '';
                            const opName = aria.replace(/^View seats for\\s*/i, '').trim();
                            btn.click();
                            return { clicked: true, tripId, operator: opName };
                        }""",
                        operator or "",
                    )
                if not click_info or not click_info.get("clicked"):
                    return {
                        "ok": False,
                        "error": "BUS_NOT_FOUND",
                        "message": f"No matching bus with a View seats button was found for '{operator or from_city + ' to ' + to_city}'.",
                    }
                await page.wait_for_timeout(4_000)
                try:
                    await page.wait_for_selector(
                        '[class*="seat__"][aria-label*="Seat number"]', timeout=15_000
                    )
                except Exception:
                    pass  # extraction below will report honestly empty
                raw_seats = await page.evaluate(
                    """() => {
                        const els = Array.from(document.querySelectorAll('[class*="seat__"]')).filter(el => {
                            const aria = el.getAttribute('aria-label') || '';
                            return aria.toLowerCase().includes('seat number');
                        });
                        return els.map(el => {
                            const r = el.getBoundingClientRect();
                            return { id: el.id || '', aria: el.getAttribute('aria-label') || '', x: r.x, y: r.y };
                        });
                    }"""
                )
                shot = await page.screenshot(
                    type="jpeg",
                    quality=70,
                    clip={"x": 0, "y": 0, "width": 640, "height": 800},
                )
            finally:
                await context.close()

    seats = []
    # Group by deck + rounded Y into rows; column = order within row.
    parsed = []
    for raw in raw_seats or []:
        aria = str(raw.get("aria") or "")
        seat_match = re.search(r"Seat number\s+([^,]+)", aria)
        seat_number = (raw.get("id") or (seat_match.group(1).strip() if seat_match else ""))
        if not seat_number:
            continue
        price_match = re.search(r"price\s+(\d+)\s*rupees", aria, re.I)
        parsed.append(
            {
                "seatNumber": seat_number,
                "deck": "UPPER" if "upper deck" in aria.lower() else "LOWER",
                "isSleeper": "seat type sleeper" in aria.lower(),
                "ladiesSeat": bool(re.search(r"reserved for (female|ladies|women)", aria, re.I)),
                "price": float(price_match.group(1)) if price_match else None,
                "status": "AVAILABLE" if "availability available" in aria.lower() else "OCCUPIED",
                "_x": float(raw.get("x") or 0),
                "_y": float(raw.get("y") or 0),
            }
        )
    # Row grouping per deck by Y proximity.
    for deck in ("LOWER", "UPPER"):
        deck_seats = sorted([s for s in parsed if s["deck"] == deck], key=lambda s: (s["_y"], s["_x"]))
        row_index = -1
        last_y = None
        col = 0
        for s in deck_seats:
            if last_y is None or abs(s["_y"] - last_y) > 8:
                row_index += 1
                col = 0
                last_y = s["_y"]
            s["row"] = row_index
            s["column"] = col
            col += 1
    for s in parsed:
        s.pop("_x", None)
        s.pop("_y", None)
        seats.append(s)

    return {
        "ok": True,
        "operator": click_info.get("operator") or operator,
        "tripId": click_info.get("tripId") or "",
        "seats": seats,
        "screenshotBase64": base64.b64encode(shot).decode("ascii"),
        "screenshotMime": "image/jpeg",
        "collectedAt": datetime.now(timezone.utc).isoformat(),
    }


class CartAddRequest(BaseModel):
    platform: str
    query: str
    pincode: str = ""
    location: str = ""
    url: str = ""
    # The price the user saw in the search results. When supplied, the cart
    # add aborts with PRICE_CHANGED rather than silently adding a variant at
    # a different price.
    expectPrice: float = 0
    quantity: int = 1


def _price_matches(actual: Optional[float], expected: float, tolerance_pct: float = 3.0) -> bool:
    """Cart adds are only safe when the product page still shows the price the
    user approved. Small drift (<3%) is normal; a different variant is not."""
    if not expected or not actual:
        return True
    return abs(actual - expected) <= max(1.0, expected * tolerance_pct / 100.0)


_CART_URL_HINTS = ("/cart", "viewcart", "cart/view", "/gp/cart")


def _looks_like_cart_url(url: str) -> bool:
    low = (url or "").lower()
    return any(hint in low for hint in _CART_URL_HINTS)


async def _collect_cart_snapshot(
    page, cart_url: str, platform: str
) -> Dict[str, Any]:
    """Open the provider's real cart page in this session and read its lines.

    Returns images/prices/discounts only for what the page actually shows, plus
    the total line. Never fabricates totals or line items.
    """
    try:
        if cart_url and not _looks_like_cart_url(page.url):
            await page.goto(cart_url, wait_until="domcontentloaded", timeout=30_000)
            try:
                await page.wait_for_load_state("networkidle", timeout=8_000)
            except Exception:
                pass
        await page.wait_for_timeout(2_000)
        # Zepto opens the cart as a right-side drawer whose rows load after
        # the shell. Parse that drawer only: the home page behind it also
        # contains product cards that are NOT cart lines.
        drawer_text = ""
        drawer_html = ""
        try:
            drawer = page.locator('[role="dialog"][data-vaul-drawer]').first
            if await drawer.count() > 0:
                for _ in range(12):
                    try:
                        drawer_text = await drawer.inner_text()
                    except Exception:
                        drawer_text = ""
                    if "₹" in drawer_text or re.search(r"to pay|total", drawer_text, re.I):
                        break
                    await page.wait_for_timeout(1_000)
                try:
                    drawer_html = await drawer.inner_html()
                except Exception:
                    drawer_html = ""
        except Exception:
            pass
        html = drawer_html or await page.content()
        try:
            body_text = drawer_text or await page.locator("body").inner_text()
        except Exception:
            body_text = drawer_text or ""
        try:
            page_text = await page.locator("body").inner_text()
        except Exception:
            page_text = ""
        count_match = re.search(
            r"(?:you\s+have\s+)?(\d+)\s+items?\s+in\s+your\s+cart", page_text or "", re.I
        )
        cart_count = int(count_match.group(1)) if count_match else None
        items = parse_cart_snapshot(html, page.url, platform)
        items = parse_cart_snapshot(html, page.url, platform)
        total_text = None
        for line in (body_text or "").splitlines():
            if (
                re.search(r"(to pay|grand total|bill total|total amount|subtotal|order total|cart subtotal)", line, re.I)
                and "₹" in line
            ):
                total_text = re.sub(r"\s+", " ", line).strip()[:160]
                break
        if not total_text:
            match = re.search(
                r"(?:to pay|grand total|bill total|total amount|subtotal|order total|cart subtotal)[^₹]{0,40}?(?:₹|rs\.?)\s*([\d,]+(?:\.\d+)?)",
                body_text or "",
                re.I | re.S,
            )
            if match:
                total_text = re.sub(r"\s+", " ", match.group(0)).strip()[:160]
        return {"items": items, "totalText": total_text, "cartUrl": page.url, "text": (body_text or "")[:20000], "cartCount": cart_count}
    except Exception:
        return {"items": [], "totalText": None, "cartUrl": page.url, "text": "", "cartCount": None}


async def _shopping_cart_add_impl(
    platform: str,
    query: str,
    url: str,
    expect_price: float = 0.0,
) -> Dict[str, Any]:
    """Amazon/Flipkart: resolve a direct product page, click its real
    Add-to-Cart button in the logged-in/guest profile, verify the cart
    confirmation, and report the cart subtotal when shown. Never pays."""
    from playwright.async_api import async_playwright

    product_url = (url or "").strip()
    if platform == "amazon" and product_url:
        clean = normalize_amazon_url(product_url)
        if clean:
            product_url = clean
    if not product_url:
        found = await fetch_platform_items(platform, query, "", "")
        for item in found or []:
            candidate = item.get("url") or ""
            if "/dp/" in candidate or "/p/" in candidate:
                product_url = candidate
                break
        if not product_url and found:
            product_url = found[0].get("url") or ""
    if not product_url:
        return {"ok": False, "error": "PRODUCT_NOT_FOUND", "message": f"No matching product found for '{query}'."}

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
                await page.goto(product_url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_000)
                # Search-page URL handed in instead of a product page: jump
                # straight to the first result's ASIN product page.
                if "/dp/" not in page.url and ("/s?" in page.url or "search?" in page.url or "/s/" in page.url):
                    try:
                        hrefs = await page.evaluate(
                            """() => Array.from(document.querySelectorAll('a[href*="/dp/"], a[href*="/gp/"], a[href*="/p/"]')).map(a => a.getAttribute('href') || '').filter(Boolean).slice(0, 8)"""
                        )
                    except Exception:
                        hrefs = []
                    target = None
                    for href in hrefs or []:
                        target = normalize_amazon_url(href) if platform == "amazon" else href
                        if target:
                            break
                    if target:
                        await page.goto(target, wait_until="domcontentloaded", timeout=30_000)
                        await page.wait_for_timeout(2_000)
                title = await page.evaluate(
                    """() => {
                        const el = document.querySelector('#productTitle');
                        return el ? (el.innerText || '').trim().slice(0, 160) : document.title.slice(0, 160);
                    }"""
                )
                price_text = await page.evaluate(
                    """() => {
                        const selectors = [
                            '#corePriceDisplay_desktop_feature_div .a-offscreen',
                            '#apex_desktop .a-offscreen',
                            '#priceblock_ourprice',
                            '#priceblock_dealprice',
                            '.a-price .a-offscreen',
                            '.a-offscreen',
                            'span.a-price-whole'
                        ];
                        for (const sel of selectors) {
                            const el = document.querySelector(sel);
                            if (el && (el.innerText || '').trim()) return (el.innerText || '').trim();
                        }
                        return '';
                    }"""
                )
                page_price = parse_money(price_text)
                page_title = str(title or "").strip()
                # Never add a different variant than the one the user picked.
                if query.strip() and page_title and not _strict_product_matches(page_title, query):
                    return {
                        "ok": False,
                        "error": "PRODUCT_MISMATCH",
                        "message": (
                            f"The {platform} product page is not the requested product "
                            f"('{query}'). Nothing was added to the cart."
                        ),
                        "actualName": page_title[:200],
                        "productUrl": page.url,
                    }
                if expect_price and page_price and not _price_matches(page_price, expect_price):
                    return {
                        "ok": False,
                        "error": "PRICE_CHANGED",
                        "message": (
                            f"The live {platform} price is ₹{page_price:g}, not the "
                            f"₹{expect_price:g} shown earlier. Nothing was added to the cart."
                        ),
                        "expectedPrice": expect_price,
                        "actualPrice": page_price,
                        "productUrl": page.url,
                    }
                product_page_url = page.url
                clicked = False
                for selector in ("#add-to-cart-button",):
                    try:
                        await page.locator(selector).first.click(timeout=8_000)
                        clicked = True
                        break
                    except Exception:
                        continue
                if not clicked:
                    # Flipkart renders its CTA in a sticky bar that only
                    # mounts after scrolling, as plain clickable elements:
                    # scroll first, then real-click by exact visible text.
                    try:
                        await page.evaluate("() => window.scrollBy(0, document.body.scrollHeight)")
                        await page.wait_for_timeout(1_500)
                        for sel in (
                            'button:text-is("Add to cart")',
                            ':text-is("Add to cart")',
                            'button:has-text("Add to cart")',
                        ):
                            try:
                                loc = page.locator(sel).first
                                await loc.scroll_into_view_if_needed(timeout=3_000)
                                await loc.click(timeout=8_000)
                                clicked = True
                                break
                            except Exception:
                                continue
                    except Exception:
                        clicked = False
                if not clicked and platform == "flipkart":
                    # Flipkart's new PDP renders "Add to cart" outside the
                    # DOM text tree (no text node exists for it — verified
                    # live), in a sticky bottom bar left of "Buy now".
                    # At this impl's fixed 1280x800 viewport its centre is
                    # ~(0.69 * width, height - 36) — coordinate-click there
                    # (verified live -> /viewcart). Never clicks Buy now.
                    try:
                        vs = page.viewport_size or {"width": 1280, "height": 800}
                        await page.mouse.click(vs["width"] * 0.6875, vs["height"] - 36)
                        clicked = True
                    except Exception:
                        clicked = False
                if not clicked:
                    # Last resort: any element whose visible text is exactly
                    # "Add to cart" (Flipkart uses plain divs/buttons).
                    try:
                        clicked = await page.evaluate(
                            """() => {
                                const els = Array.from(document.querySelectorAll('button, a, div, span'));
                                const el = els.find(e => /^add to cart$/i.test((e.textContent || '').trim()));
                                if (!el) return false;
                                el.scrollIntoView({block: 'center'});
                                el.click();
                                return true;
                            }"""
                        )
                    except Exception:
                        clicked = False
                if not clicked:
                    return {
                        "ok": False,
                        "error": "ADD_BUTTON_NOT_FOUND",
                        "message": f"Could not find an Add to Cart button on the {platform} product page (login may be required).",
                        "productUrl": page.url,
                    }
                await page.wait_for_timeout(4_000)
                body_text = await page.locator("body").inner_text()
                body_low = body_text.lower()
                confirmed = (
                    "added to cart" in body_low
                    or "cart subtotal" in body_low
                    or bool(re.search(r"(viewcart|/cart)", page.url))
                    or "my cart" in body_low[:3000]
                )
                total_text = None
                m = re.search(r"(cart subtotal|price \( indian rupees|subtotal|total)[^₹]{0,40}?(?:₹|Rs\.?)\s*([\d,]+(?:\.\d+)?)", body_text, re.I | re.S)
                if m:
                    total_text = re.sub(r"\s+", " ", m.group(0)).strip()[:160]
                if not confirmed:
                    return {
                        "ok": False,
                        "error": "ADD_NOT_CONFIRMED",
                        "message": f"The {platform} page did not confirm the item was added. Open the product page to check your cart.",
                        "productUrl": page.url,
                    }
                snapshot = await _collect_cart_snapshot(
                    page, PLATFORMS[platform].get("cart_url") or "", platform
                )
                return {
                    "ok": True,
                    "added": {
                        "name": title or query,
                        "price": page_price or parse_money(price_text),
                        "imageUrl": None,
                        "productUrl": product_page_url,
                    },
                    "items": snapshot["items"],
                    "totalText": snapshot["totalText"] or total_text,
                    "cartUrl": snapshot["cartUrl"],
                    "collectedAt": datetime.now(timezone.utc).isoformat(),
                }
            finally:
                await context.close()


async def _cart_add_from_product_url(
    page,
    platform: str,
    product_url: str,
    query: str,
    expect_price: float,
    cart_url: str,
) -> Dict[str, Any]:
    """Add an exact product the user selected, from its own PDP.

    Verification order matters: the PDP must still be the requested product
    and still show the approved price *before* the ADD button is clicked.
    """
    if not _valid_product_url(platform, product_url):
        return {
            "ok": False,
            "error": "NOT_A_PRODUCT_URL",
            "message": (
                f"That link is a {PLATFORMS[platform]['name']} search/results page, not a "
                "single product page. Open it, choose the exact product, then ask again. "
                "Nothing was added to the cart."
            ),
            "productUrl": product_url,
        }
    await page.goto(product_url, wait_until="domcontentloaded", timeout=30_000)
    try:
        await page.wait_for_load_state("networkidle", timeout=8_000)
    except Exception:
        pass
    await page.wait_for_timeout(2_000)
    details = await page.evaluate(
        """() => {
            const h = document.querySelector('h1');
            const og = document.querySelector('meta[property="og:image"]');
            return {
                title: (h ? (h.innerText || h.textContent || '') : document.title || '').trim().slice(0, 220),
                imageUrl: og ? (og.content || '') : ''
            };
        }"""
    )
    page_title = str((details or {}).get("title") or "").strip()
    if query.strip() and page_title and not _strict_product_matches(page_title, query):
        return {
            "ok": False,
            "error": "PRODUCT_MISMATCH",
            "message": (
                f"The {PLATFORMS[platform]['name']} page is not the requested product "
                f"('{query}'). Nothing was added to the cart."
            ),
            "actualName": page_title,
            "productUrl": page.url,
        }
    try:
        body_text = await page.locator("body").inner_text()
    except Exception:
        body_text = ""
    amounts = _card_amounts(body_text[:30_000])
    page_price = min(amounts) if amounts else None
    if expect_price and amounts and not any(_price_matches(a, expect_price) for a in amounts):
        shown = f"₹{page_price:g}" if page_price else "a different price"
        return {
            "ok": False,
            "error": "PRICE_CHANGED",
            "message": (
                f"The live {PLATFORMS[platform]['name']} page shows {shown}, not the "
                f"approved ₹{expect_price:g} (different pack size or a price change). "
                f"Nothing was added to the cart."
            ),
            "expectedPrice": expect_price,
            "actualPrice": page_price,
            "productUrl": page.url,
        }
    cart_badge_js = """() => {
        const nodes = document.querySelectorAll('[data-testid="cart-btn"], [aria-label="Cart" i], [data-testid*="cart" i], a[href*="cart" i]');
        let best = null;
        for (const n of nodes) {
            const t = (n.innerText || '').trim();
            const m = t.match(/\\d+/);
            if (!m) continue;
            const v = parseInt(m[0], 10);
            if (best === null || v > best) best = v;
        }
        return best;
    }"""
    # Zepto's own "Add to Cart" button is mislabeled aria "Increase quantity
    # by one", so the aria label alone cannot identify a quantity stepper. The
    # real stepper buttons have no text; the Add button always says "Add...".
    stepper_js = """() => {
        const nodes = Array.from(document.querySelectorAll('button, [role="button"]'));
        for (const el of nodes) {
            const a = (el.getAttribute('aria-label') || '').toLowerCase();
            const t = (el.innerText || '').trim();
            const r = el.getBoundingClientRect();
            if (r.width < 10 || r.height < 10) continue;
            if (r.top < 0 || r.top > window.innerHeight) continue;
            if (t) continue;
            if (a.includes('increase quantity') || a.includes('decrease quantity')
                || t === '+' || t === '-') return true;
        }
        return false;
    }"""
    try:
        already_in_cart = await page.evaluate(stepper_js)
    except Exception:
        already_in_cart = False
    if already_in_cart:
        try:
            badge_now = await page.evaluate(cart_badge_js)
        except Exception:
            badge_now = None
        return {
            "ok": True,
            "alreadyInCart": True,
            "added": {
                "name": page_title or query,
                "price": expect_price or page_price,
                "imageUrl": _resolve_asset_url((details or {}).get("imageUrl"), page.url),
                "productUrl": product_url,
            },
            "items": [],
            "totalText": None,
            "cartCount": badge_now if isinstance(badge_now, int) else None,
            "cartUrl": cart_url,
            "collectedAt": datetime.now(timezone.utc).isoformat(),
        }
    try:
        badge_before = await page.evaluate(cart_badge_js)
    except Exception:
        badge_before = None
    # Pick the real, clickable Add button. Quick-commerce PDPs often render a
    # tiny duplicate add control inside the sticky header/overlay plus the
    # product's own large button; the header one can be covered by the search
    # bar, so a plain element.click() silently does nothing. Tag the largest
    # visible button (buttons before links) and click it with real mouse input.
    tag_add_js = """() => {
        const norm = s => (s || '').trim().toUpperCase();
        const els = Array.from(document.querySelectorAll('button, [role="button"], a'))
            .filter(el => {
                if (el.hasAttribute('data-nasha-tried')) return false;
                const t = norm(el.innerText || el.textContent);
                const a = (el.getAttribute('aria-label') || '').toLowerCase();
                const isAdd = t === 'ADD' || t === 'ADD TO CART' || t === 'ADD ITEM'
                    || a.includes('add to cart') || a.includes('add item');
                if (!isAdd) return false;
                const r = el.getBoundingClientRect();
                const s = getComputedStyle(el);
                return r.width >= 20 && r.height >= 10
                    && s.visibility !== 'hidden' && s.display !== 'none'
                    && r.top < window.innerHeight && r.bottom > 0;
            });
        els.sort((x, y) => {
            const bx = x.tagName === 'BUTTON' ? 1 : 0;
            const by = y.tagName === 'BUTTON' ? 1 : 0;
            if (bx !== by) return by - bx;
            const rx = x.getBoundingClientRect(), ry = y.getBoundingClientRect();
            return ry.width * ry.height - rx.width * rx.height;
        });
        if (!els.length) return null;
        els[0].setAttribute('data-nasha-add', '1');
        const r = els[0].getBoundingClientRect();
        return {text: (els[0].innerText || '').trim().slice(0, 40),
                x: Math.round(r.x), y: Math.round(r.y)};
    }"""
    clicked = False
    badge_after = badge_before
    before_count = badge_before if isinstance(badge_before, int) else 0
    for _ in range(4):
        info = await page.evaluate(tag_add_js)
        if not info:
            break
        locator = page.locator('[data-nasha-add="1"]').first
        try:
            await locator.scroll_into_view_if_needed(timeout=4_000)
            await page.wait_for_timeout(400)
            await locator.click(timeout=6_000)
            clicked = True
        except Exception:
            try:
                await locator.click(force=True, timeout=4_000)
                clicked = True
            except Exception:
                clicked = False
        if not clicked:
            await page.evaluate(
                """() => {
                    const el = document.querySelector('[data-nasha-add="1"]');
                    if (el) {
                        el.setAttribute('data-nasha-tried', '1');
                        el.removeAttribute('data-nasha-add');
                    }
                }"""
            )
            continue
        for _ in range(8):
            await page.wait_for_timeout(1_000)
            try:
                badge_after = await page.evaluate(cart_badge_js)
            except Exception:
                badge_after = None
            if isinstance(badge_after, int) and badge_after > before_count:
                break
        if isinstance(badge_after, int) and badge_after > before_count:
            break
        # The click did not change the cart; try the next candidate control.
        await page.evaluate(
            """() => {
                const el = document.querySelector('[data-nasha-add="1"]');
                if (el) {
                    el.setAttribute('data-nasha-tried', '1');
                    el.removeAttribute('data-nasha-add');
                }
            }"""
        )
        clicked = False
    if not clicked:
        # A PDP whose product is already in the cart swaps its Add button for
        # a quantity stepper. That is a real "already in your cart" state, not
        # a failure, and re-adding would duplicate the line. Confirm it only
        # when the stepper is actually visible in the product area.
        stepper_js = """() => {
            const nodes = Array.from(document.querySelectorAll('button, [role="button"]'));
            for (const el of nodes) {
                const a = (el.getAttribute('aria-label') || '').toLowerCase();
                const t = (el.innerText || '').trim();
                const r = el.getBoundingClientRect();
                if (r.width < 10 || r.height < 10) continue;
                if (r.top < 0 || r.top > window.innerHeight) continue;
                if (t) continue;
                if (a.includes('increase quantity') || a.includes('decrease quantity')
                    || t === '+' || t === '-') return true;
            }
            return false;
        }"""
        try:
            already_in_cart = await page.evaluate(stepper_js)
        except Exception:
            already_in_cart = False
        if already_in_cart:
            try:
                badge_now = await page.evaluate(cart_badge_js)
            except Exception:
                badge_now = badge_before
            return {
                "ok": True,
                "alreadyInCart": True,
                "added": {
                    "name": page_title or query,
                    "price": expect_price or page_price,
                    "imageUrl": _resolve_asset_url((details or {}).get("imageUrl"), page.url),
                    "productUrl": product_url,
                },
                "items": [],
                "totalText": None,
                "cartCount": badge_now if isinstance(badge_now, int) else badge_before,
                "cartUrl": cart_url,
                "collectedAt": datetime.now(timezone.utc).isoformat(),
            }
        return {
            "ok": False,
            "error": "ADD_BUTTON_NOT_FOUND",
            "message": (
                f"Could not find an Add to Cart button on the {PLATFORMS[platform]['name']} "
                "product page (login may be required)."
            ),
            "productUrl": page.url,
        }
    # The provider's own cart badge incrementing is a real confirmation; when
    # there is no badge, the cart page must show the item instead.
    badge_confirmed = isinstance(badge_after, int) and badge_after > before_count
    # Never claim an add on the strength of the click alone: the provider's
    # own cart page must show the item. Some sessions silently ignore ADD
    # (login wall, variant picker, network), and a false success is worse
    # than an honest failure.
    snapshot = {"items": [], "totalText": None, "cartUrl": cart_url, "text": ""}
    cart_text = ""
    if cart_url and not badge_confirmed:
        try:
            await page.goto(cart_url, wait_until="domcontentloaded", timeout=30_000)
            try:
                await page.wait_for_load_state("networkidle", timeout=8_000)
            except Exception:
                pass
            await page.wait_for_timeout(2_500)
        except Exception:
            pass
        snapshot = await _collect_cart_snapshot(page, cart_url, platform)
        cart_text = snapshot.get("text") or ""
    tokens = _query_tokens(query or page_title)
    confirmed = badge_confirmed or (
        bool(cart_text) and all(tok in cart_text.lower() for tok in tokens if tok)
    )
    if not confirmed:
        return {
            "ok": False,
            "error": "CART_NOT_CONFIRMED",
            "message": (
                f"{PLATFORMS[platform]['name']} did not show this item in your live cart, "
                "so I cannot say it was added. Open the cart to check (login or a variant "
                "choice may be needed). Nothing was paid."
            ),
            "productUrl": product_url,
            "cartUrl": snapshot.get("cartUrl") or cart_url,
            "items": snapshot.get("items") or [],
        }
    return {
        "ok": True,
        "added": {
            "name": page_title or query,
            # The PDP also lists cross-sell/related prices, so the *lowest*
            # number on the page is not this product. When the user approved
            # a specific price and we just verified it is on the page, that
            # is the honest price to report back.
            "price": expect_price or page_price,
            "imageUrl": _resolve_asset_url((details or {}).get("imageUrl"), page.url),
            "productUrl": product_url,
        },
        "items": snapshot["items"],
        "totalText": snapshot["totalText"],
        "cartCount": badge_after if isinstance(badge_after, int) else snapshot.get("cartCount"),
        "cartUrl": snapshot["cartUrl"] or cart_url,
        "collectedAt": datetime.now(timezone.utc).isoformat(),
    }


async def _cart_add_impl(
    platform: str,
    query: str,
    pincode: str,
    location: str,
    url: str = "",
    expect_price: float = 0.0,
) -> Dict[str, Any]:
    """Add the requested product to the cart in the logged-in persistent
    browser profile, then read the real cart lines.

    When `url` is supplied the exact product page is opened (no "first
    match" guessing). `expect_price` aborts the add when the live price no
    longer matches what the user approved. Payment itself is NEVER touched —
    the user completes it on the provider's page."""
    from playwright.async_api import async_playwright
    from urllib.parse import quote_plus

    qty_match = re.search(r"(\d+)\s*(ml|g|kg|ltr|litre|l)\b", query.lower())
    qty_token = (qty_match.group(0).replace(" ", "") if qty_match else "")
    # Blinkit-only: search without the quantity phrase — its ranking drops
    # the exact card when "1 ltr" is in the query text (verified live),
    # while the matcher below still enforces quantity on the card itself.
    # Zepto ranks correctly with the full query, so keep it there.
    search_query = query
    if qty_match and platform == "blinkit":
        stripped = re.sub(r"\s*\d+\s*(ml|g|kg|ltr|litre|l)\b", "", query, flags=re.I).strip(" ,-")
        if stripped:
            search_query = stripped
    search_url = PLATFORMS[platform]["search_url"].format(q=quote_plus(search_query))
    cart_url = PLATFORMS[platform].get("cart_url") or search_url
    profile_dir = PROFILE_ROOT / platform
    profile_dir.mkdir(parents=True, exist_ok=True)
    tokens = _query_tokens(search_query)
    direct_url = (url or "").strip()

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
                if direct_url:
                    return await _cart_add_from_product_url(
                        page,
                        platform,
                        direct_url,
                        query,
                        expect_price,
                        cart_url,
                    )
                await page.goto(search_url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=6_000)
                except Exception:
                    pass
                await page.wait_for_timeout(1_500)
                # Scroll-and-scan: exact variants (e.g. Cold Coffee vs Badam)
                # can rank below the first viewport batch.
                click_result = {"clicked": False}
                for _attempt in range(6):
                    # Strict single-ADD-card match first (Blinkit rows),
                    # then loose smallest-match (Zepto-style cards).
                    strict = _attempt < 3
                    click_result = await page.evaluate(
                    """({ tokens, qty, strict, expected }) => {
                        const norm = s => (s || '').toLowerCase().replace(/[^a-z0-9]/g, '');
                        const btns = Array.from(document.querySelectorAll('button, a, [role="button"], div')).filter(b => {
                            const t = (b.innerText || '').trim().toUpperCase();
                            if (!(t.startsWith('ADD') || t === '+' || (b.getAttribute('aria-label') || '').toLowerCase().includes('add'))) return false;
                            // Skip large containers that merely start with the word.
                            return t.length <= 12 || b.tagName === 'BUTTON';
                        });
                        const isAddControl = b => {
                            const t = (b.innerText || '').trim().toUpperCase();
                            return (t.startsWith('ADD') || t === '+' || (b.getAttribute('aria-label') || '').toLowerCase().includes('add')) && (t.length <= 12 || b.tagName === 'BUTTON');
                        };
                        let fallbackCard = '';
                        for (const btn of btns) {
                            // Smallest card-sized ancestor that contains every
                            // token AND exactly one ADD control: looser matches
                            // overshoot into row/grid containers on Blinkit
                            // and click the wrong product's button.
                            let n = btn; let best = '';
                            for (let d = 0; d < 10 && n; d++) {
                                n = n.parentElement;
                                if (!n || !n.innerText) continue;
                                const txt = n.innerText;
                                if (txt.length > 900) break;
                                if (txt.length < 25) continue;
                                const hay = norm(txt);
                                const allTokens = tokens.every(tok => hay.includes(norm(tok)));
                                const qtyOk = !qty || hay.includes(norm(qty));
                                const amts = (txt.match(/(?:₹|rs\\.?)\\s*([\\d,]+(?:\\.\\d+)?)/gi) || [])
                                    .map(v => parseFloat(v.replace(/[^0-9.]/g, '')))
                                    .filter(v => !isNaN(v));
                                const priceOk = !expected || !amts.length
                                    || amts.some(v => Math.abs(v - expected) <= Math.max(1, expected * 0.03));
                                if (!allTokens || !qtyOk || !priceOk) continue;
                                const addMatches = Array.from(n.querySelectorAll('button, a, [role="button"], div')).filter(isAddControl);
                                const addCount = addMatches.filter(el => !addMatches.some(o => o !== el && o.contains(el))).length;
                                if ((!strict || addCount === 1) && (!best || txt.length < best.length)) best = txt;
                                // Already-in-cart cards show a stepper instead
                                // of ADD: remember the exact-match card so we
                                // can report it honestly instead of NOT_FOUND.
                                if (addCount === 0 && /(?:\\n|\\|)\\s*\\d+\\s*$/.test(txt.trim()) && (!fallbackCard || txt.length < fallbackCard.length)) fallbackCard = txt;
                            }
                            if (best) {
                                btn.click();
                                return { clicked: true, cardText: best.slice(0, 300) };
                            }
                        }
                        if (!fallbackCard) {
                            for (const d of Array.from(document.querySelectorAll('div'))) {
                                const txt = d.innerText || '';
                                if (txt.length < 25 || txt.length > 400) continue;
                                const hay = norm(txt);
                                if (!tokens.every(tok => hay.includes(norm(tok)))) continue;
                                if (qty && !hay.includes(norm(qty))) continue;
                                const addMatches = Array.from(d.querySelectorAll('button, a, [role="button"], div')).filter(isAddControl);
                                const innermost = addMatches.filter(el => !addMatches.some(o => o !== el && o.contains(el))).length;
                                if (innermost === 0 && /(?:\\n|\\|)\\s*\\d+\\s*$/.test(txt.trim())) {
                                    if (!fallbackCard || txt.length < fallbackCard.length) fallbackCard = txt;
                                }
                            }
                        }
                        return { clicked: false, total: btns.length, alreadyInCartCard: fallbackCard.slice(0, 300) };
                    }""",
                    {
                        "tokens": tokens,
                        "qty": qty_token,
                        "strict": strict,
                        "expected": expect_price or 0,
                    },
                )
                    if click_result and click_result.get("clicked"):
                        break
                    try:
                        await page.evaluate("() => window.scrollBy(0, window.innerHeight)")
                        await page.wait_for_timeout(1_200)
                    except Exception:
                        break
                if not click_result or not click_result.get("clicked"):
                    already_card = (click_result or {}).get("alreadyInCartCard") or ""
                    if already_card:
                        already_amounts = _card_amounts(already_card)
                        snapshot = await _collect_cart_snapshot(page, cart_url, platform)
                        return {
                            "ok": True,
                            "added": {
                                "name": _card_name(already_card) or query,
                                "price": min(already_amounts) if already_amounts else None,
                                "imageUrl": None,
                                "productUrl": (url or None),
                            },
                            "items": snapshot["items"],
                            "alreadyInCart": True,
                            "totalText": snapshot["totalText"],
                            "cartUrl": snapshot["cartUrl"],
                            "collectedAt": datetime.now(timezone.utc).isoformat(),
                        }
                    return {
                        "ok": False,
                        "error": "ITEM_NOT_FOUND",
                        "message": f"No exact-match product with an ADD button was found for '{query}' on {PLATFORMS[platform]['name']}.",
                    }
                card_text = click_result.get("cardText") or ""
                added_name = _card_name(card_text)
                amounts = _card_amounts(card_text)
                added_price = min(amounts) if amounts else None
                await page.wait_for_timeout(2_500)
                snapshot = await _collect_cart_snapshot(page, cart_url, platform)
                return {
                    "ok": True,
                    "added": {
                        "name": added_name,
                        "price": added_price,
                        "imageUrl": None,
                        "productUrl": (url or None),
                    },
                    "items": snapshot["items"],
                    "totalText": snapshot["totalText"],
                    "cartUrl": snapshot["cartUrl"],
                    "collectedAt": datetime.now(timezone.utc).isoformat(),
                }
            finally:
                await context.close()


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
    from_station: str = Query(default=""),
    to_station: str = Query(default=""),
    date: str = Query(default=""),
) -> JSONResponse:
    platform_key = normalize_platform(platform)
    if platform_key not in PLATFORMS:
        raise HTTPException(
            status_code=400,
            detail=f"unsupported platform '{platform}'. Supported: {sorted(PLATFORMS)}",
        )
    if not query.strip():
        raise HTTPException(status_code=400, detail="query is required")
    diagnostics: Dict[str, Any] = {}
    try:
        items = await asyncio.wait_for(
            fetch_platform_items(
                platform_key,
                query.strip(),
                pincode.strip(),
                location.strip(),
                from_station.strip(),
                to_station.strip(),
                date.strip(),
                diagnostics=diagnostics,
                deadline=time.time() + max(10, SEARCH_TIMEOUT_S - 6),
            ),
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
            "status": diagnostics.get("status") or ("OK" if items else "EMPTY"),
            "collectedAt": datetime.now(timezone.utc).isoformat(),
            "items": items,
        }
    )


class SearchAllRequest(BaseModel):
    query: str
    platforms: List[str] = []
    pincode: str = ""
    location: str = ""
    maxPerPlatform: int = 0


async def _search_one_platform(
    platform_key: str,
    query: str,
    pincode: str,
    location: str,
    semaphore: asyncio.Semaphore,
    deadline: float = 0.0,
    deep: bool = True,
) -> Dict[str, Any]:
    diagnostics: Dict[str, Any] = {}
    async with semaphore:
        timeout = FANOUT_TIMEOUT_S
        if deadline:
            timeout = max(12.0, min(FANOUT_TIMEOUT_S, deadline - time.time() + 10))
        try:
            items = await asyncio.wait_for(
                fetch_platform_items(
                    platform_key,
                    query,
                    pincode,
                    location,
                    diagnostics=diagnostics,
                    deadline=deadline,
                    deep=deep,
                ),
                timeout=timeout,
            )
            status = diagnostics.get("status") or ("OK" if items else "EMPTY")
        except asyncio.TimeoutError:
            items, status = [], "TIMEOUT"
            diagnostics["error"] = f"exceeded {timeout:.0f}s"
        except Exception as exc:  # honest per-platform failure, never fatal
            items, status = [], "ERROR"
            diagnostics["error"] = str(exc)[:200]
    return {
        "platformKey": platform_key,
        "platform": PLATFORMS[platform_key]["name"],
        "status": status,
        "items": items,
        "finalUrl": diagnostics.get("finalUrl"),
        "error": diagnostics.get("error"),
    }


@app.post("/search-all", dependencies=[Depends(require_api_key)])
async def search_all(req: SearchAllRequest) -> JSONResponse:
    """Search several live platforms in parallel for one product query.

    If platforms are omitted, the default is every product platform the
    Worker compares (Blinkit, Instamart, Zepto, Amazon, Flipkart). Each
    platform reports its own status, and a slow/failed site never hides the
    others' results.
    """
    query = (req.query or "").strip()
    if not query:
        raise HTTPException(status_code=400, detail="query is required")
    requested = [normalize_platform(p) for p in (req.platforms or [])]
    requested = list(dict.fromkeys(requested)) or list(ALL_SEARCH_PLATFORMS)
    unsupported = [p for p in requested if p not in PLATFORMS]
    if unsupported:
        raise HTTPException(
            status_code=400,
            detail=f"unsupported platforms {unsupported}. Supported: {sorted(PLATFORMS)}",
        )
    cap = req.maxPerPlatform or MAX_ITEMS_PER_PLATFORM
    # All five platforms must fit inside the ~100 s tunnel window. Heavy
    # marketplaces start first so their slow first paint still falls inside
    # the shared budget; the fast grocery sites finish in one wave. A starved
    # browser returns TIMEOUT for that platform instead of blocking the answer.
    deadline = time.time() + PLATFORM_BUDGET_S
    priority = {"amazon": 0, "flipkart": 1, "blinkit": 2, "zepto": 3, "instamart": 4}
    order = {key: index for index, key in enumerate(requested)}
    scheduled = sorted(requested, key=lambda key: (priority.get(key, 9), order[key]))
    semaphore = asyncio.Semaphore(int(os.environ.get("PRICE_FEED_FANOUT_CONCURRENCY", "3")))
    gathered = await asyncio.gather(
        *[
            _search_one_platform(
                platform_key,
                query,
                (req.pincode or "").strip(),
                (req.location or "").strip(),
                semaphore,
                deadline,
                deep=False,
            )
            for platform_key in scheduled
        ]
    )
    results = sorted(gathered, key=lambda row: order.get(row["platformKey"], 99))
    flat: List[Dict[str, Any]] = []
    platform_reports: List[Dict[str, Any]] = []
    collected_at = datetime.now(timezone.utc).isoformat()
    for result in results:
        items = result["items"][:cap]
        for item in items:
            item["platform"] = result["platform"]
            item["platformKey"] = result["platformKey"]
            flat.append(item)
        platform_reports.append(
            {
                "platformKey": result["platformKey"],
                "platform": result["platform"],
                "status": result["status"],
                "itemCount": len(items),
                "reportedCount": len(result["items"]),
                "capReached": len(result["items"]) >= cap,
                "finalUrl": result.get("finalUrl"),
                "error": result.get("error"),
            }
        )
    return JSONResponse(
        {
            "ok": True,
            "query": query,
            "pincode": (req.pincode or "").strip() or None,
            "location": (req.location or "").strip() or None,
            "collectedAt": collected_at,
            "source": "Feed-B (live local browser)",
            "platforms": platform_reports,
            "total": len(flat),
            "hasMore": any(report["capReached"] for report in platform_reports),
            "items": flat,
        }
    )


@app.post("/reviews", dependencies=[Depends(require_api_key)])
async def reviews(req: ReviewsRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key not in ("amazon", "flipkart"):
        raise HTTPException(
            status_code=400,
            detail=f"reviews not supported for platform '{req.platform}'. Use amazon or flipkart.",
        )
    url = (req.url or "").strip()
    expected_host = "amazon.in" if platform_key == "amazon" else "flipkart.com"
    if expected_host not in url:
        raise HTTPException(status_code=400, detail=f"url must be a {expected_host} product page")
    if platform_key == "amazon":
        clean_url = normalize_amazon_url(url)
        if clean_url:
            url = clean_url
    try:
        result = await asyncio.wait_for(
            _reviews_impl(platform_key, url), timeout=max(SEARCH_TIMEOUT_S, 180)
        )
    except asyncio.TimeoutError:
        result = {"ok": False, "error": "TIMEOUT", "message": "Review fetch timed out; open the product page to read reviews."}
    return JSONResponse({**result, "platformKey": platform_key})


class ShowtimesRequest(BaseModel):
    platform: str = "district"
    city: str
    movieName: str = ""
    date: str = ""


async def _district_theatres_for(movie_title: str, city: str, cap: int) -> List[Dict[str, Any]]:
    found = await fetch_platform_items("district", f"{movie_title} {city}".strip(), "", "")
    return [
        it for it in (found or [])
        if str(it.get("variant") or "").startswith("Theatre") and it.get("url")
    ][:cap]


async def _district_showtimes_impl(city: str, movie_name: str, date_iso: str) -> Dict[str, Any]:
    """Live District showtimes: search theatres for the city, open each
    theatre page, parse per-movie showtime blocks from the real page.
    With no movie name, discover now-playing titles from the city movies
    page first. Date chips are clicked best-effort; `dateApplied=false`
    tells the caller the times are today's (never silently mislabelled).
    BookMyShow is Cloudflare-blocked from this PC (honest empty there);
    District is the supported working source."""
    from playwright.async_api import async_playwright

    profile_dir = PROFILE_ROOT / "district"
    profile_dir.mkdir(parents=True, exist_ok=True)

    # Resolve (movie -> theatres) targets.
    targets: List[Dict[str, Any]] = []
    if movie_name:
        theatres = await _district_theatres_for(movie_name, city, 6)
        if theatres:
            targets.append({"movie": movie_name, "theatres": theatres})
    else:
        # Discovery phase: top titles from the city movies listing page.
        discovered: List[str] = []
        async with _lock_for("district"):
            async with async_playwright() as pw:
                context = await pw.chromium.launch_persistent_context(
                    user_data_dir=str(profile_dir),
                    headless=HEADLESS,
                    viewport={"width": 1280, "height": 800},
                    locale="en-IN",
                )
                try:
                    page = context.pages[0] if context.pages else await context.new_page()
                    slug = re.sub(r"[^a-z0-9]+", "-", city.strip().lower()).strip("-")
                    await page.goto(
                        f"https://www.district.in/movies?city={slug}",
                        wait_until="domcontentloaded",
                        timeout=30_000,
                    )
                    try:
                        await page.wait_for_load_state("networkidle", timeout=8_000)
                    except Exception:
                        pass
                    await page.wait_for_timeout(2_500)
                    discovered = await page.evaluate(
                        """() => {
                            const seen = new Set();
                            const out = [];
                            for (const a of Array.from(document.querySelectorAll('a[href]'))) {
                                const href = a.getAttribute('href') || '';
                                if (!href.includes('-movie-tickets-')) continue;
                                const title = (a.innerText || '').trim().split('\\n')[0].trim();
                                if (title.length < 3 || seen.has(href)) continue;
                                seen.add(href);
                                out.push(title);
                                if (out.length >= 2) break;
                            }
                            return out;
                        }"""
                    ) or []
                finally:
                    await context.close()
        for title in discovered:
            theatres = await _district_theatres_for(title, city, 3)
            if theatres:
                targets.append({"movie": title, "theatres": theatres})

    if not targets:
        return {"ok": True, "theatres": [], "collectedAt": datetime.now(timezone.utc).isoformat()}

    # Date chip parameters (best-effort click on the theatre page strip).
    mon_abbrev = ""
    day_num = ""
    try:
        from datetime import datetime as _dt

        parsed_date = _dt.strptime(date_iso, "%Y-%m-%d")
        mon_abbrev = parsed_date.strftime("%b").upper()
        day_num = str(parsed_date.day)
    except (ValueError, TypeError):
        pass

    results: List[Dict[str, Any]] = []
    date_applied = not date_iso
    async with _lock_for("district"):
        async with async_playwright() as pw:
            context = await pw.chromium.launch_persistent_context(
                user_data_dir=str(profile_dir),
                headless=HEADLESS,
                viewport={"width": 1280, "height": 800},
                locale="en-IN",
            )
            try:
                page = context.pages[0] if context.pages else await context.new_page()
                for target in targets:
                    wanted_tokens = [
                        t for t in re.findall(r"[a-z]{3,}", (target["movie"] or "").lower())
                    ]
                    for theatre in target["theatres"]:
                        try:
                            await page.goto(theatre["url"], wait_until="domcontentloaded", timeout=30_000)
                            try:
                                await page.wait_for_load_state("networkidle", timeout=8_000)
                            except Exception:
                                pass
                            await page.wait_for_timeout(2_500)
                            if mon_abbrev and day_num:
                                try:
                                    clicked = await page.evaluate(
                                        """({mon, day}) => {
                                            const norm = s => (s || '').replace(/\\s+/g, ' ').trim();
                                            const els = Array.from(document.querySelectorAll('button, a, div')).filter(e => {
                                                const t = norm(e.innerText || '');
                                                return t.length <= 24 && (t.startsWith(mon + ' ' + day) || t === mon + ' ' + day || t.startsWith(day + ' ' + mon));
                                            });
                                            const el = els[0];
                                            if (!el) return false;
                                            el.scrollIntoView({block: 'center'});
                                            el.click();
                                            return true;
                                        }""",
                                        {"mon": mon_abbrev, "day": day_num},
                                    )
                                    if clicked:
                                        date_applied = True
                                        await page.wait_for_timeout(2_500)
                                except Exception:
                                    pass
                            lines = await page.evaluate(
                                "() => (document.body.innerText || '').split('\\n').map(s => s.trim()).filter(Boolean)"
                            )
                            shows = parse_district_showtime_lines(lines or [])
                            if wanted_tokens:
                                shows = [
                                    s for s in shows
                                    if _matches_tokens(s["movie"], wanted_tokens)
                                ]
                            if shows:
                                results.append(
                                    {
                                        "theatre": theatre.get("name") or "",
                                        "theatreUrl": theatre.get("url") or "",
                                        "shows": shows,
                                    }
                                )
                        except Exception:
                            continue
            finally:
                await context.close()
    return {
        "ok": True,
        "city": city,
        "movieName": movie_name or None,
        "dateApplied": date_applied,
        "theatres": results,
        "collectedAt": datetime.now(timezone.utc).isoformat(),
    }


class MovieSeatmapRequest(BaseModel):
    platform: str = "district"
    theatreUrl: str
    movieName: str = ""
    time: str


async def _district_movie_seatmap_impl(theatre_url: str, movie_name: str, time_text: str) -> Dict[str, Any]:
    """Click a real showtime chip on a District theatre page, wait for the
    live seat-layout page, parse structured seats (aria-labels) and take a
    screenshot of the actual layout. Never invents seats."""
    import base64

    from playwright.async_api import async_playwright

    wanted_token = next(
        (t for t in re.findall(r"[A-Za-z]{3,}", movie_name or "")), ""
    ).lower()
    profile_dir = PROFILE_ROOT / "district"
    profile_dir.mkdir(parents=True, exist_ok=True)
    time_variants = {time_text.strip()}
    m = re.match(r"^(\d{1,2}):(\d{2})\s*(AM|PM)$", time_text.strip(), re.I)
    if m:
        hh = int(m.group(1))
        time_variants.add(f"{hh:02d}:{m.group(2)} {m.group(3).upper()}")
        time_variants.add(f"{hh}:{m.group(2)} {m.group(3).upper()}")
    async with _lock_for("district"):
        async with async_playwright() as pw:
            context = await pw.chromium.launch_persistent_context(
                user_data_dir=str(profile_dir),
                headless=HEADLESS,
                viewport={"width": 1280, "height": 800},
                locale="en-IN",
            )
            try:
                page = context.pages[0] if context.pages else await context.new_page()
                await page.goto(theatre_url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_500)
                clicked = False
                for variant in time_variants:
                    chips = page.locator(f':text-is("{variant}")')
                    count = await chips.count()
                    for idx in range(count):
                        chip = chips.nth(idx)
                        try:
                            if wanted_token:
                                in_block = await chip.evaluate(
                                    """(el, token) => {
                                        let p = el;
                                        for (let d = 0; d < 9 && p; d++) {
                                            if (p.innerText && p.innerText.toLowerCase().includes(token)) return true;
                                            p = p.parentElement;
                                        }
                                        return false;
                                    }""",
                                    wanted_token,
                                )
                                if not in_block:
                                    continue
                            await chip.scroll_into_view_if_needed(timeout=4_000)
                            await chip.click(timeout=8_000)
                            clicked = True
                            break
                        except Exception:
                            continue
                    if clicked:
                        break
                if not clicked:
                    return {
                        "ok": False,
                        "error": "SHOWTIME_NOT_FOUND",
                        "message": f"Could not find the {time_text} showtime chip on the theatre page.",
                    }
                await page.wait_for_timeout(4_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_000)
                seat_labels = await page.evaluate(
                    """() => Array.from(document.querySelectorAll('[aria-label]'))
                        .map(e => e.getAttribute('aria-label') || '')
                        .filter(a => /seat/i.test(a))"""
                )
                seats = []
                for label in seat_labels or []:
                    parsed = parse_district_seat_aria(label)
                    if parsed:
                        seats.append(parsed)
                if not seats and "seat-layout" not in page.url:
                    return {
                        "ok": False,
                        "error": "SEAT_LAYOUT_NOT_LOADED",
                        "message": "The live seat layout did not load (login or an adult-confirmation step may be required).",
                        "url": page.url,
                    }
                shot = await page.screenshot(type="jpeg", quality=70)
                theatre_name = await page.evaluate(
                    "() => { const h = document.querySelector('h1'); return h ? (h.innerText || '').trim().slice(0, 120) : document.title.slice(0, 120); }"
                )
                return {
                    "ok": True,
                    "seats": seats,
                    "screenshotBase64": base64.b64encode(shot).decode("ascii"),
                    "screenshotMime": "image/jpeg",
                    "theatreName": theatre_name or None,
                    "movieName": movie_name or None,
                    "showtime": time_text,
                    "url": page.url,
                    "collectedAt": datetime.now(timezone.utc).isoformat(),
                }
            finally:
                await context.close()


class OrdersRequest(BaseModel):
    platform: str


async def _orders_impl(platform: str) -> Dict[str, Any]:
    """List bookings/orders from the provider account page in the Feed-B
    persistent profile. Honest LOGIN_REQUIRED when the session is not
    signed in — never fabricates bookings."""
    from playwright.async_api import async_playwright

    orders_url = PLATFORMS[platform].get("orders_url") or PLATFORMS[platform]["login_url"]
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
                await page.goto(orders_url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_500)
                body_text = await page.locator("body").inner_text()
                if looks_like_login_wall(page.url, body_text):
                    return {
                        "ok": False,
                        "status": "LOGIN_REQUIRED",
                        "message": f"Please sign in to {PLATFORMS[platform]['name']} once in the Feed-B browser (py login.py {platform}), then I can list your bookings.",
                        "loginUrl": PLATFORMS[platform]["login_url"],
                        "ordersUrl": page.url,
                    }
                cards = await page.evaluate(
                    """() => {
                        const out = [];
                        const sels = ['a[href*=\"order\"]', 'a[href*=\"booking\"]', 'a[href*=\"ticket\"]'];
                        // Card = smallest ancestor (<=1400 chars) of a Cancel control or orders link.
                        const seeds = Array.from(document.querySelectorAll('button, a'));
                        for (const el of seeds) {
                            const t = (el.innerText || el.textContent || '').trim();
                            if (!/^(cancel|view|track|invoice)/i.test(t)) continue;
                            let p = el;
                            for (let d = 0; d < 7 && p; d++) {
                                p = p.parentElement;
                                if (p && (p.innerText || '').length > 60 && (p.innerText || '').length < 1400) break;
                            }
                            if (p && p.innerText) out.push({text: p.innerText, hasCancel: /cancel/i.test(p.innerText)});
                            if (out.length >= 12) break;
                        }
                        if (!out.length) {
                            const headings = Array.from(document.querySelectorAll('h1,h2,h3,h4'));
                            for (const h of headings.slice(0, 12)) {
                                let p = h;
                                for (let d = 0; d < 5 && p; d++) {
                                    p = p.parentElement;
                                    if (p && (p.innerText || '').length > 60 && (p.innerText || '').length < 1400) break;
                                }
                                if (p && p.innerText) out.push({text: p.innerText, hasCancel: /cancel/i.test(p.innerText)});
                            }
                        }
                        return out;
                    }"""
                )
                bookings = []
                seen_refs = set()
                for card in cards or []:
                    parsed = parse_booking_card_text(card.get("text") or "")
                    ref = parsed.get("ref")
                    title = parsed.get("title") or ""
                    # Logged-out account pages render marketing/footer blocks;
                    # a real booking has a reference or a substantive title.
                    if _is_junk_name(title):
                        continue
                    if any(p in title.lower() for p in ("browsing history", "track package", "view or edit")):
                        continue
                    # Date-only fragments ("10 December 2026") are card
                    # sub-lines, not bookings (TC-22 retest junk).
                    if not ref and re.fullmatch(r"\d{1,2}\s+[A-Za-z]+\s+\d{4}", title.strip()):
                        continue
                    if not ref and (len(title) < 10 or title.lower() in ("redbus", "about", "consumer policy")):
                        continue
                    key = ref or title[:60]
                    if not key or key in seen_refs:
                        continue
                    seen_refs.add(key)
                    bookings.append(
                        {
                            "ref": ref,
                            "title": parsed.get("title"),
                            "status": parsed.get("status"),
                            "cancelAvailable": bool(card.get("hasCancel")),
                        }
                    )
                return {
                    "ok": True,
                    "status": "OK",
                    "platform": PLATFORMS[platform]["name"],
                    "bookings": bookings,
                    "ordersUrl": page.url,
                    "collectedAt": datetime.now(timezone.utc).isoformat(),
                }
            finally:
                await context.close()


class CancelRequest(BaseModel):
    platform: str
    bookingRef: str = ""
    confirm: bool = False


async def _cancel_impl(platform: str, booking_ref: str) -> Dict[str, Any]:
    """Cancel one booking/order inside the signed-in Feed-B profile.
    Only ever called after the Worker enforced confirmed=true. Success is
    reported ONLY when the provider page itself confirms cancellation."""
    from playwright.async_api import async_playwright

    orders_url = PLATFORMS[platform].get("orders_url") or PLATFORMS[platform]["login_url"]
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
                await page.goto(orders_url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_500)
                body_text = await page.locator("body").inner_text()
                if looks_like_login_wall(page.url, body_text):
                    return {
                        "ok": False,
                        "status": "LOGIN_REQUIRED",
                        "message": f"Please sign in to {PLATFORMS[platform]['name']} once in the Feed-B browser (py login.py {platform}) so I can manage that booking.",
                        "loginUrl": PLATFORMS[platform]["login_url"],
                    }
                # Find and click the Cancel control inside the target card.
                clicked = await page.evaluate(
                    """(ref) => {
                        const seeds = Array.from(document.querySelectorAll('button, a'))
                            .filter(el => /^cancel/i.test((el.innerText || el.textContent || '').trim()));
                        for (const el of seeds) {
                            let p = el;
                            for (let d = 0; d < 8 && p; d++) {
                                p = p.parentElement;
                                if (p && ref && (p.innerText || '').includes(ref)) {
                                    el.scrollIntoView({block: 'center'});
                                    el.click();
                                    return true;
                                }
                                if (p && !ref) {
                                    el.scrollIntoView({block: 'center'});
                                    el.click();
                                    return true;
                                }
                            }
                        }
                        return false;
                    }""",
                    booking_ref,
                )
                if not clicked:
                    return {
                        "ok": False,
                        "status": "CANCEL_NOT_FOUND",
                        "message": "I couldn't find a cancellable booking matching that reference on your account page. It may already be cancelled, travelled, or outside the cancellable window.",
                        "ordersUrl": page.url,
                    }
                await page.wait_for_timeout(3_000)
                # Reason selection (first option) then final confirm button.
                try:
                    await page.evaluate(
                        """() => {
                            const opt = document.querySelector('label, [role=\"radio\"], [role=\"option\"]');
                            if (opt) opt.click();
                        }"""
                    )
                except Exception:
                    pass
                confirm_clicked = False
                for pattern in (
                    r"confirm cancellation",
                    r"yes,?\s*cancel",
                    r"cancel booking",
                    r"^cancel$",
                    r"proceed",
                ):
                    try:
                        btn = page.get_by_role("button", name=re.compile(pattern, re.I)).first
                        await btn.click(timeout=4_000)
                        confirm_clicked = True
                        break
                    except Exception:
                        continue
                if not confirm_clicked:
                    try:
                        confirm_clicked = await page.evaluate(
                            """() => {
                                const btns = Array.from(document.querySelectorAll('button, a'));
                                const el = btns.find(b => /confirm cancellation|yes,? cancel|cancel booking/i.test(b.innerText || b.textContent || ''));
                                if (el) { el.click(); return true; }
                                return false;
                            }"""
                        )
                    except Exception:
                        confirm_clicked = False
                await page.wait_for_timeout(4_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=6_000)
                except Exception:
                    pass
                final_text = await page.locator("body").inner_text()
                low = final_text.lower()
                confirmed = any(
                    phrase in low
                    for phrase in (
                        "cancelled successfully",
                        "cancellation successful",
                        "has been cancelled",
                        "refund initiated",
                        "refund will be processed",
                        "cancelled!",
                    )
                )
                snippet = re.sub(r"\s+", " ", final_text)[:300]
                if confirmed:
                    return {
                        "ok": True,
                        "status": "CANCELLED",
                        "bookingRef": booking_ref or None,
                        "confirmationText": snippet,
                        "url": page.url,
                        "collectedAt": datetime.now(timezone.utc).isoformat(),
                    }
                if not confirm_clicked:
                    guidance = "The provider asked for extra steps I can't complete automatically (e.g. a reason/confirmation screen). "
                else:
                    guidance = "The provider page did not show a cancellation confirmation yet. "
                return {
                    "ok": False,
                    "status": "UNCONFIRMED",
                    "message": guidance + "I have NOT cancelled it — please open your bookings page to finish cancelling safely.",
                    "ordersUrl": page.url,
                    "pageText": snippet,
                }
            finally:
                await context.close()


@app.post("/orders", dependencies=[Depends(require_api_key)])
async def orders(req: OrdersRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key not in ("redbus", "amazon", "flipkart", "irctc"):
        raise HTTPException(
            status_code=400,
            detail=f"orders listing not supported for platform '{req.platform}'. Use redbus, amazon, flipkart or irctc.",
        )
    try:
        result = await asyncio.wait_for(
            _orders_impl(platform_key), timeout=max(SEARCH_TIMEOUT_S, 120)
        )
    except asyncio.TimeoutError:
        result = {"ok": False, "status": "TIMEOUT", "message": "Orders page fetch timed out; open the provider app to view bookings."}
    return JSONResponse({**result, "platformKey": platform_key})


@app.post("/cancel", dependencies=[Depends(require_api_key)])
async def cancel(req: CancelRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key not in ("redbus", "amazon", "flipkart", "irctc"):
        raise HTTPException(
            status_code=400,
            detail=f"cancellation not supported for platform '{req.platform}'. Use redbus, amazon, flipkart or irctc.",
        )
    if not req.confirm:
        raise HTTPException(
            status_code=400,
            detail="confirm=true is required: cancellation needs explicit user confirmation first.",
        )
    try:
        result = await asyncio.wait_for(
            _cancel_impl(platform_key, (req.bookingRef or "").strip()),
            timeout=max(SEARCH_TIMEOUT_S, 180),
        )
    except asyncio.TimeoutError:
        result = {"ok": False, "status": "TIMEOUT", "message": "Cancellation flow timed out; check the provider page before retrying — do not assume it cancelled."}
    return JSONResponse({**result, "platformKey": platform_key})


@app.post("/showtimes", dependencies=[Depends(require_api_key)])
async def showtimes(req: ShowtimesRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key != "district":
        raise HTTPException(
            status_code=400,
            detail=f"showtimes not supported for platform '{req.platform}'. Use district (BookMyShow automation is blocked).",
        )
    if not (req.city or "").strip():
        raise HTTPException(status_code=400, detail="city is required")
    try:
        result = await asyncio.wait_for(
            _district_showtimes_impl(req.city.strip(), (req.movieName or "").strip(), (req.date or "").strip()),
            timeout=max(SEARCH_TIMEOUT_S, 300),
        )
    except asyncio.TimeoutError:
        result = {"ok": False, "error": "TIMEOUT", "message": "Showtime fetch timed out; open District for live times."}
    return JSONResponse({**result, "platformKey": platform_key})


@app.post("/movie-seatmap", dependencies=[Depends(require_api_key)])
async def movie_seatmap(req: MovieSeatmapRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key != "district":
        raise HTTPException(
            status_code=400,
            detail=f"movie seatmap not supported for platform '{req.platform}'. Use district.",
        )
    url = (req.theatreUrl or "").strip()
    if "district.in" not in url:
        raise HTTPException(status_code=400, detail="theatreUrl must be a district.in theatre page")
    if not (req.time or "").strip():
        raise HTTPException(status_code=400, detail="time is required")
    try:
        result = await asyncio.wait_for(
            _district_movie_seatmap_impl(url, (req.movieName or "").strip(), req.time.strip()),
            timeout=max(SEARCH_TIMEOUT_S, 180),
        )
    except asyncio.TimeoutError:
        result = {"ok": False, "error": "TIMEOUT", "message": "Seat layout fetch timed out; open District to view seats."}
    return JSONResponse({**result, "platformKey": platform_key})


@app.post("/seatmap", dependencies=[Depends(require_api_key)])
async def seatmap(req: SeatmapRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key != "redbus":
        raise HTTPException(
            status_code=400,
            detail=f"seatmap not supported for platform '{req.platform}' yet (redbus only).",
        )
    route_from, route_to = _parse_route_query(req.query)
    from_city = (req.from_station or route_from).strip()
    to_city = (req.to_station or route_to).strip()
    if not from_city or not to_city:
        raise HTTPException(status_code=400, detail="from_station and to_station are required for bus seatmaps")
    try:
        result = await asyncio.wait_for(
            _redbus_seatmap_impl(from_city, to_city, req.date.strip(), req.operator.strip()),
            timeout=SEARCH_TIMEOUT_S,
        )
    except asyncio.TimeoutError:
        result = {"ok": False, "error": "TIMEOUT", "message": "Seat layout fetch timed out; open redBus to view seats."}
    return JSONResponse({**result, "platform": "redBus", "platformKey": platform_key})


@app.get("/cart/snapshot", dependencies=[Depends(require_api_key)])
async def cart_snapshot(platform: str = "zepto") -> JSONResponse:
    """Read-only view of the provider's real cart in the paired profile."""
    platform_key = normalize_platform(platform)
    if platform_key not in ("zepto", "blinkit", "instamart", "amazon", "flipkart"):
        raise HTTPException(status_code=400, detail=f"cart snapshot not supported for platform '{platform}'")
    cart_url = PLATFORMS[platform_key].get("cart_url") or ""
    if not cart_url:
        raise HTTPException(status_code=400, detail="no cart URL for this platform")

    from playwright.async_api import async_playwright

    profile_dir = PROFILE_ROOT / platform_key
    profile_dir.mkdir(parents=True, exist_ok=True)
    async with _lock_for(platform_key):
        async with async_playwright() as pw:
            context = await pw.chromium.launch_persistent_context(
                user_data_dir=str(profile_dir),
                headless=HEADLESS,
                viewport={"width": 1280, "height": 900},
                locale="en-IN",
            )
            try:
                page = context.pages[0] if context.pages else await context.new_page()
                await page.goto(cart_url, wait_until="domcontentloaded", timeout=30_000)
                try:
                    await page.wait_for_load_state("networkidle", timeout=8_000)
                except Exception:
                    pass
                await page.wait_for_timeout(2_500)
                snapshot = await _collect_cart_snapshot(page, cart_url, platform_key)
                return JSONResponse(
                    {
                        "ok": True,
                        "platform": PLATFORMS[platform_key]["name"],
                        "platformKey": platform_key,
                        "items": snapshot.get("items") or [],
                        "totalText": snapshot.get("totalText"),
                        "cartCount": snapshot.get("cartCount"),
                        "cartUrl": snapshot.get("cartUrl") or cart_url,
                        "collectedAt": datetime.now(timezone.utc).isoformat(),
                    }
                )
            except Exception as exc:
                return JSONResponse(
                    {"ok": False, "error": "CART_READ_FAILED", "message": str(exc)[:200]},
                    status_code=502,
                )
            finally:
                await context.close()


@app.post("/cart/add", dependencies=[Depends(require_api_key)])
async def cart_add(req: CartAddRequest) -> JSONResponse:
    platform_key = normalize_platform(req.platform)
    if platform_key not in ("zepto", "blinkit", "instamart", "amazon", "flipkart"):
        raise HTTPException(
            status_code=400,
            detail=f"cart add not supported for platform '{req.platform}'. Use prepareQuickCommercePurchase handoff instead.",
        )
    if not req.query.strip() and not (req.url or "").strip():
        raise HTTPException(status_code=400, detail="query is required")
    try:
        if platform_key in ("amazon", "flipkart"):
            result = await asyncio.wait_for(
                _shopping_cart_add_impl(
                    platform_key,
                    req.query.strip(),
                    (req.url or "").strip(),
                    float(req.expectPrice or 0),
                ),
                timeout=max(SEARCH_TIMEOUT_S, 240),
            )
        else:
            result = await asyncio.wait_for(
                _cart_add_impl(
                    platform_key,
                    req.query.strip(),
                    req.pincode.strip(),
                    req.location.strip(),
                    (req.url or "").strip(),
                    float(req.expectPrice or 0),
                ),
                timeout=SEARCH_TIMEOUT_S,
            )
    except asyncio.TimeoutError:
        result = {"ok": False, "error": "TIMEOUT", "message": "Cart add timed out; open the platform app to add the item manually."}
    return JSONResponse({**result, "platform": PLATFORMS[platform_key]["name"], "platformKey": platform_key, "query": req.query.strip()})


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host=LISTEN_HOST, port=LISTEN_PORT)
