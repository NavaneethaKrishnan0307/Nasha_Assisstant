"""Feed-B tests: parsing, auth, contract shape, and the no-cache freshness rule.

Run from this directory:  py -m unittest test_price_feed -v
"""

import os
import unittest
from unittest.mock import AsyncMock, patch

from fastapi.testclient import TestClient

import server

CARD_HTML = """
<html><body>
  <div class="card">
    <div>Amul Taaza Toned Milk</div>
    <div>500 ml</div>
    <div><span>₹27</span> <s>₹28</s></div>
    <a href="https://www.zeptonow.com/product/amul-taaza">View</a>
  </div>
  <div class="card">
    <div>Amul Taaza Toned Milk</div>
    <div>500 ml</div>
    <div><span>₹27</span> <s>₹28</s></div>
  </div>
  <div class="card">
    <div>Country Eggs</div>
    <div><span>₹90</span></div>
  </div>
</body></html>
"""

INSTAMART_HTML = """
<html><body>
  <div class="card">
    <h3>Amul Taaza Milky Milk</h3>
    <div>Fresh and creamy dairy milk</div>
    <div>500 ml</div>
    <div><span>30</span></div>
    <a href="https://instamart.in/product/1">View</a>
  </div>
  <div class="card">
    <h3>Amul Taaza Tetra</h3>
    <div>Long-life tetra pack toned milk</div>
    <div>200 ml</div>
    <div><span>18</span></div>
  </div>
</body></html>
"""

NEXT_DATA_HTML = """
<html><head>
<script id="__NEXT_DATA__" type="application/json">
{"props":{"pageProps":{"products":[
  {"name":"Amul Taaza Milk 500 ml","price":"₹27","mrp":28,
   "url":"https://www.zeptonow.com/product/1","quantity":"500 ml"},
  {"name":"Amul Taaza Milk 500 ml","price":27,"mrp":28}
]}}}
</script>
</head><body></body></html>
"""


class HeadingNameGuardTests(unittest.TestCase):
    def test_heading_name_tolerates_text_nodes(self):
        # Regression: _find_card can return a NavigableString fallback;
        # _heading_name must not crash on it (caused Feed-B 500s on redBus).
        self.assertIsNone(server._heading_name("Rs500 text node"))
        self.assertIsNone(server._heading_name(None))


class ParseMoneyTests(unittest.TestCase):
    def test_card_amounts_skip_cashback_lines(self):
        amounts = server._card_amounts("₹32\nRs2 cashback offer\nRs500 OFF")
        self.assertEqual(amounts, [32.0])

    def test_card_amounts_skip_split_off_badge(self):
        # Zepto discount badge splits as "₹1" / "OFF" on separate lines.
        amounts = server._card_amounts("ADD\n₹249\n₹250\n₹1\nOFF\nAmul Fresh Cream")
        self.assertEqual(amounts, [249.0, 250.0])

    def test_card_amounts_skip_unit_price_lines(self):
        # "₹19.9/100 g" unit pricing must never become the selling price.
        amounts = server._card_amounts("Yoga Bar High Protein Oats\n₹407\n₹490\n₹40.7/100 g")
        self.assertEqual(amounts, [407.0, 490.0])
        amounts2 = server._card_amounts("Oats 1 Kg\n₹19.9/100g\n₹1,299")
        self.assertEqual(amounts2, [1299.0])

    def test_parse_money(self):
        self.assertEqual(server.parse_money("₹1,299"), 1299.0)
        self.assertEqual(server.parse_money("MRP 28"), 28.0)
        self.assertEqual(server.parse_money(27.5), 27.5)
        self.assertIsNone(server.parse_money(None))
        self.assertIsNone(server.parse_money("free"))
        self.assertIsNone(server.parse_money(0))


class AmazonAsinTests(unittest.TestCase):
    def test_dp_url(self):
        url = "https://www.amazon.in/Noise-Buds/dp/B0H6FSKJ5K?th=1"
        self.assertEqual(server.amazon_asin_from_url(url), "B0H6FSKJ5K")
        self.assertEqual(
            server.normalize_amazon_url(url),
            "https://www.amazon.in/dp/B0H6FSKJ5K",
        )

    def test_gp_aw_d_url(self):
        url = "https://www.amazon.in/gp/aw/d/B0D4QJY239?pd_rd_plhdr=t"
        self.assertEqual(server.amazon_asin_from_url(url), "B0D4QJY239")

    def test_sponsored_redirect_url(self):
        # Real target sits percent-encoded in the r= parameter.
        url = (
            "https://sponsored-ads.amazon.in/clk/?p=abc&"
            "r=https%3A%2F%2Fwww.amazon.in%2Fgp%2Faw%2Fd%2FB0D4QJY239%3Fpd_rd_plhdr%3Dt"
        )
        self.assertEqual(server.amazon_asin_from_url(url), "B0D4QJY239")
        self.assertEqual(
            server.normalize_amazon_url(url),
            "https://www.amazon.in/dp/B0D4QJY239",
        )

    def test_non_product_url(self):
        self.assertIsNone(server.amazon_asin_from_url("https://www.amazon.in/s?k=earbuds"))
        self.assertIsNone(server.amazon_asin_from_url(""))
        self.assertIsNone(server.normalize_amazon_url(None))


class ExtractItemsTests(unittest.TestCase):
    def test_dom_cards_parsed_and_deduplicated(self):
        items = server.items_from_html(CARD_HTML, "Amul Taaza milk 500 ml", "https://example.test/search")
        names = [i["name"] for i in items]
        # Duplicate identical card must collapse to one item.
        self.assertEqual(names.count("Amul Taaza Toned Milk"), 1)
        milk = next(i for i in items if i["name"] == "Amul Taaza Toned Milk")
        self.assertEqual(milk["price"], 27.0)
        self.assertEqual(milk["mrp"], 28.0)
        self.assertEqual(milk["quantity"], "500 ml")

    def test_bare_integer_prices_parsed_for_instamart_style_cards(self):
        # Instamart renders ₹ via CSS, so DOM text is a bare integer "30".
        items = server.items_from_html(INSTAMART_HTML, "Amul Taaza milk 500 ml", "https://example.test/search")
        self.assertEqual(len(items), 2)
        first = next(i for i in items if i["name"] == "Amul Taaza Milky Milk")
        self.assertEqual(first["price"], 30.0)
        self.assertEqual(first["quantity"], "500 ml")

    def test_unrelated_related_products_filtered_by_query_tokens(self):
        html = """
        <html><body>
          <div class="card"><div>Tomato Hybrid</div><div>500 g</div><div>₹22</div></div>
          <div class="card"><div>Capsicum Green</div><div>500 g</div><div>₹14</div></div>
          <div class="card"><div>Sweet Corn</div><div>₹18</div></div>
        </body></html>
        """
        items = server.items_from_html(html, "Tomato 500g", "https://example.test/search")
        self.assertEqual([i["name"] for i in items], ["Tomato Hybrid"])

    def test_next_data_json_parsed_and_deduplicated(self):
        items = server.items_from_html(NEXT_DATA_HTML, "milk", "https://example.test/search")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Amul Taaza Milk 500 ml")
        self.assertEqual(items[0]["price"], 27.0)
        self.assertEqual(items[0]["mrp"], 28.0)
        self.assertEqual(items[0]["quantity"], "500 ml")


DISTRICT_HTML = """
<html><body>
  <a href="https://www.district.in/restaurant/chicken-thokku">
    <h3>Chicken Thokku Biriyani | Kolathur</h3>
    <div>Restaurant • 13.6km</div>
  </a>
  <a href="https://www.district.in/restaurant/a1-biryani">
    <h3>A1 Chicken Biryani | Porur</h3>
    <div>Restaurant • 17.4km</div>
  </a>
</body></html>
"""

OFFER_HTML = """
<html><body>
  <div class="card">
    <div>Waves Bar &amp; Lounge</div>
    <div>North Indian • ₹2600 for two</div>
    <div>Flat 40% OFF + FLAT ₹250 OFF</div>
  </div>
</body></html>
"""


REDBUS_HTML = """
<html><body>
  <div class="buscard">
    <div>Direct Bus</div>
    <div>zingbus plus</div>
    <div>A/C Semi Sleeper / Sleeper (2+1)</div>
    <div>21:40 — 06:30</div>
    <div><span>₹977</span><span>₹855</span><div>Onwards</div></div>
  </div>
</body></html>
"""


class RedBusCardTests(unittest.TestCase):
    def test_operator_name_wins_over_price_container_label(self):
        items = server.items_from_html(REDBUS_HTML, "Chennai to Madurai bus", "https://www.redbus.in/")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "zingbus plus")
        self.assertEqual(items[0]["price"], 855.0)
        self.assertEqual(items[0]["mrp"], 977.0)
        self.assertEqual(items[0]["variant"], "21:40 - 06:30")


PROMO_ONLY_HTML = """
<html><body>
  <div class="card">
    <div>FREE DELIVERY</div>
    <div><span>₹99</span></div>
  </div>
</body></html>
"""


class PromoFilterTests(unittest.TestCase):
    def test_unrelated_promo_not_returned_as_product_price(self):
        items = server.items_from_html(PROMO_ONLY_HTML, "Amul Taaza milk 500 ml", "https://example.test/search")
        self.assertEqual(items, [])


FLIPKART_HTML = """
<html><body>
  <div class="card">
    <div><div>Upto</div><div>₹550</div></div>
    <div>Noise Buds Wireless Earbuds</div>
    <div>55% off</div>
  </div>
</body></html>
"""


class FlipkartCardTests(unittest.TestCase):
    def test_upto_promo_label_not_product_name(self):
        items = server.items_from_html(FLIPKART_HTML, "wireless earbuds", "https://www.flipkart.com/search")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Noise Buds Wireless Earbuds")
        self.assertEqual(items[0]["price"], 550.0)


class PlatformConfigTests(unittest.TestCase):
    def test_exact_platform_urls(self):
        p = server.PLATFORMS
        self.assertEqual(p["blinkit"]["login_url"], "https://blinkit.com/")
        self.assertTrue(p["instamart"]["search_url"].startswith("https://instamart.in/search?query="))
        self.assertEqual(p["instamart"]["login_url"], "https://instamart.in/")
        self.assertTrue(p["zomato"]["search_url"].startswith("https://www.zomato.com/chennai/restaurants?q="))
        self.assertEqual(p["zomato"]["login_url"], "https://www.zomato.com/login")
        self.assertEqual(p["swiggy"]["login_url"], "https://www.swiggy.com/")
        self.assertEqual(p["bookmyshow"]["login_url"], "https://in.bookmyshow.com/explore/home/chennai")
        self.assertTrue(p["district"]["search_url"].startswith("https://www.district.in/search?tabId=FOR_YOU&search="))
        self.assertEqual(p["district"]["login_url"], "https://www.district.in/")
        self.assertEqual(p["flipkart"]["login_url"], "https://www.flipkart.com/account/login")
        self.assertTrue(p["amazon"]["search_url"].startswith("https://www.amazon.in/s?k="))
        self.assertEqual(p["amazon"]["login_url"], "https://www.amazon.in/ap/signin")
        self.assertEqual(p["meesho"]["login_url"], "https://www.meesho.com/")
        self.assertEqual(p["myntra"]["login_url"], "https://www.myntra.com/login")
        self.assertEqual(p["redbus"]["login_url"], "https://www.redbus.in/")
        self.assertEqual(p["irctc"]["login_url"], "https://www.irctc.co.in/nget/train-search")
        self.assertEqual(p["irctc"]["search_url"], "https://www.irctc.co.in/nget/train-search")

    def test_isolated_profile_per_platform(self):
        dirs = {str(server.PROFILE_ROOT / k) for k in server.PLATFORMS}
        self.assertEqual(len(dirs), len(server.PLATFORMS))


class ListingAndOfferTests(unittest.TestCase):
    def test_district_listings_without_prices(self):
        items = server.items_from_html(DISTRICT_HTML, "chicken biryani", "https://www.district.in/search")
        self.assertEqual(len(items), 2)
        self.assertEqual(items[0]["name"], "Chicken Thokku Biriyani | Kolathur")
        self.assertIsNone(items[0]["price"])
        self.assertTrue(items[0]["url"].startswith("https://www.district.in/restaurant/"))

    def test_offer_amounts_not_mistaken_for_price(self):
        items = server.items_from_html(OFFER_HTML, "Waves Bar", "https://www.district.in/")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Waves Bar & Lounge")
        self.assertEqual(items[0]["price"], 2600.0)


TABLE_HTML = """
<html><body><table>
  <tr><td>12635</td><td>Vaigai Express</td><td>13:50</td><td>SL ₹340</td></tr>
  <tr><td>HEADERONLY</td><td>x</td><td>y</td></tr>
</table></body></html>
"""


class RouteAndTableTests(unittest.TestCase):
    def test_redbus_url_builder(self):
        url = server._redbus_search_url("Chennai", "Madurai", "2026-12-12")
        self.assertEqual(url, "https://www.redbus.in/bus-tickets/chennai-to-madurai?onward=12-Dec-2026")

    def test_route_query_parse(self):
        self.assertEqual(server._parse_route_query("Chennai to Madurai"), ("Chennai", "Madurai"))
        self.assertEqual(server._parse_route_query("milk"), ("milk", ""))

    def test_table_items_extract_train_rows(self):
        items = server.items_from_html(TABLE_HTML, "Chennai to Madurai train", "https://www.irctc.co.in/nget/train-search")
        self.assertEqual(len(items), 1)
        # DOM card pass wins: name from the row text, fare as price.
        self.assertIn("Vaigai", items[0]["name"])
        self.assertEqual(items[0]["price"], 340.0)


TRAIN_CARD_HTML = """
<html><body>
  <div class="card">
    <div>MS NCJ VB EXP (20627)</div>
    <div>05:00 | CHENNAI EGMORE | 10:38 | MADURAI JN.</div>
    <div>AC Chair car (CC) Refresh</div>
  </div>
  <div class="card">
    <div>TEJAS EXPRESS (22671)</div>
    <div>06:15 | CHENNAI EGMORE | 13:10 | MADURAI JN.</div>
    <div>Sleeper (SL) Refresh</div>
  </div>
</body></html>
"""


class TrainCardTests(unittest.TestCase):
    def test_train_cards_extracted_with_number_and_times(self):
        items = server.items_from_html(TRAIN_CARD_HTML, "Chennai to Madurai train", "https://www.irctc.co.in/nget/train-search")
        self.assertEqual(len(items), 2)
        self.assertIn("20627", items[0]["name"])
        self.assertIn("05:00", items[0]["variant"])
        self.assertIsNone(items[0]["price"])  # fare behind Refresh -> honest None
        self.assertIsNone(items[1]["price"])


AMAZON_HTML = """
<html><body>
<header><div class="nav-search"><span>Under ₹500 deals</span></div></header>
<form id="s-search-form">
<ul>
  <li data-asin="B0TEST1234">
    <h2><a href="https://www.amazon.in/dp/B0TEST1234"><span>Noise Buds Mini X Truly Wireless Earbuds</span></a></h2>
    <div>4.1 out of 5 stars 12,345 ratings | Free delivery tomorrow by Amazon | Great audio quality with long battery backup and deep bass drivers for music lovers everywhere</div>
    <div><span class="a-price"><span class="a-offscreen">₹1,099</span></span> <span class="a-text-price">₹2,999</span></div>
  </li>
</ul>
</form>
</body></html>
"""

ZOMATO_CARD_HTML = """
<html><body>
  <div class="wrap">
    <a href="https://www.zomato.com/chennai/yaghma-kababs">
      <div>Yaghma Kababs</div>
      <div>4.4</div>
      <div>Rolls, Kebab, North Indian, African</div>
      <div>₹200 for one</div>
      <div>30-35 min</div>
    </a>
  </div>
</body></html>
"""


class AmazonZomatoCardTests(unittest.TestCase):
    def test_amazon_data_asin_card_uses_heading_and_skips_chrome(self):
        items = server.items_from_html(AMAZON_HTML, "wireless earbuds", "https://www.amazon.in/s?k=earbuds")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Noise Buds Mini X Truly Wireless Earbuds")
        self.assertEqual(items[0]["price"], 1099.0)
        self.assertEqual(items[0]["mrp"], 2999.0)

    def test_zomato_anchor_card_name_not_cuisines(self):
        items = server.items_from_html(ZOMATO_CARD_HTML, "chicken biryani", "https://www.zomato.com/chennai/restaurants?q=x")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Yaghma Kababs")
        self.assertEqual(items[0]["price"], 200.0)


MYNTRA_HTML = """
<html><body>
  <aside class="filters"><div>PRICE</div><div>₹100 - ₹10,100+</div></aside>
  <ul>
    <li class="product-base">
      <a href="https://www.myntra.com/tshirts/brand/123/buy">
        <h3>Gini and Jony</h3>
        <div>Boys Printed T-shirt with Shorts</div>
        <div><span>Rs. 592</span> <span>Rs-1799</span> (67% OFF)</div>
      </a>
    </li>
  </ul>
</body></html>
"""


class MyntraCardTests(unittest.TestCase):
    def test_rs_prices_and_brand_plus_product_name(self):
        items = server.items_from_html(MYNTRA_HTML, "tshirt", "https://www.myntra.com/search?text=tshirt")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Gini and Jony Boys Printed T-shirt with Shorts")
        self.assertEqual(items[0]["price"], 592.0)
        self.assertEqual(items[0]["mrp"], 1799.0)


class CartAddTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(server.app)
        self._saved_key = os.environ.get("PRICE_FEED_API_KEY")
        os.environ["PRICE_FEED_API_KEY"] = "cart-secret"

    def tearDown(self):
        if self._saved_key is None:
            os.environ.pop("PRICE_FEED_API_KEY", None)
        else:
            os.environ["PRICE_FEED_API_KEY"] = self._saved_key

    def test_cart_add_requires_key(self):
        res = self.client.post("/cart/add", json={"platform": "zepto", "query": "milk"})
        self.assertEqual(res.status_code, 401)

    def test_cart_add_contract_with_mocked_impl(self):
        impl = AsyncMock(
            return_value={
                "ok": True,
                "added": {"name": "Amul Gold Special Fresh Milk | Pouch", "price": 38.0},
                "totalText": "To pay ₹38",
                "cartUrl": "https://zepto.com/cart",
                "collectedAt": "2026-12-11T10:00:00+00:00",
            }
        )
        with patch.object(server, "_cart_add_impl", impl):
            res = self.client.post(
                "/cart/add",
                json={"platform": "zepto", "query": "Amul Gold Special Fresh Milk 500 ml"},
                headers={"x-api-key": "cart-secret"},
            )
        self.assertEqual(res.status_code, 200)
        body = res.json()
        self.assertTrue(body["ok"])
        self.assertEqual(body["added"]["price"], 38.0)
        self.assertEqual(body["platformKey"], "zepto")

    def test_cart_add_rejects_unsupported_platform(self):
        res = self.client.post(
            "/cart/add",
            json={"platform": "district", "query": "movie"},
            headers={"x-api-key": "cart-secret"},
        )
        self.assertEqual(res.status_code, 400)

    def test_cart_add_forwards_selected_product_url_and_price(self):
        impl = AsyncMock(return_value={"ok": True, "added": {"name": "x", "price": 449.0}})
        with patch.object(server, "_cart_add_impl", impl):
            res = self.client.post(
                "/cart/add",
                json={
                    "platform": "zepto",
                    "query": "Pintola protein oats",
                    "url": "https://www.zeptonow.com/product/pintola-oats/p1",
                    "expectPrice": 449,
                },
                headers={"x-api-key": "cart-secret"},
            )
        self.assertEqual(res.status_code, 200)
        args = impl.await_args.args
        self.assertEqual(args[4], "https://www.zeptonow.com/product/pintola-oats/p1")
        self.assertEqual(args[5], 449.0)

    def test_price_tolerance_blocks_variant_switch(self):
        self.assertTrue(server._price_matches(449, 449))
        self.assertTrue(server._price_matches(455, 449))
        self.assertFalse(server._price_matches(699, 449))
        # No expectation or no readable price -> do not block.
        self.assertTrue(server._price_matches(699, 0))
        self.assertTrue(server._price_matches(None, 449))

    def test_parse_cart_snapshot_extracts_line_items(self):
        html = """
        <html><body>
          <div class="cart-line">
            <a href="/product/pintola-oats/p1"><img data-src="/img/p1.jpg"></a>
            <div>Pintola High Protein Oats 1 kg</div>
            <div>1 kg</div><div>₹449</div><div>₹599</div><div>25% off</div>
            <div>Qty: 1</div>
          </div>
        </body></html>
        """
        items = server.parse_cart_snapshot(
            html, "https://www.zeptonow.com/cart", "zepto"
        )
        self.assertEqual(len(items), 1)
        item = items[0]
        self.assertEqual(item["name"], "Pintola High Protein Oats 1 kg")
        self.assertEqual(item["price"], 449.0)
        self.assertEqual(item["mrp"], 599.0)
        self.assertEqual(item["discountPercent"], 25)
        self.assertEqual(item["imageUrl"], "https://www.zeptonow.com/img/p1.jpg")
        self.assertEqual(item["url"], "https://www.zeptonow.com/product/pintola-oats/p1")


class SeatmapTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(server.app)
        self._saved_key = os.environ.get("PRICE_FEED_API_KEY")
        os.environ["PRICE_FEED_API_KEY"] = "seat-secret"

    def tearDown(self):
        if self._saved_key is None:
            os.environ.pop("PRICE_FEED_API_KEY", None)
        else:
            os.environ["PRICE_FEED_API_KEY"] = self._saved_key

    def test_seatmap_requires_key(self):
        res = self.client.post(
            "/seatmap",
            json={"platform": "redbus", "from_station": "Chennai", "to_station": "Salem", "operator": "ATS Travels"},
        )
        self.assertEqual(res.status_code, 401)

    def test_seatmap_rejects_unsupported_platform(self):
        res = self.client.post(
            "/seatmap",
            json={"platform": "district", "from_station": "Chennai", "to_station": "Salem"},
            headers={"x-api-key": "seat-secret"},
        )
        self.assertEqual(res.status_code, 400)

    def test_seatmap_contract_with_mocked_impl(self):
        impl = AsyncMock(
            return_value={
                "ok": True,
                "operator": "ATS Travels",
                "tripId": "55986709",
                "seats": [
                    {"seatNumber": "4W", "deck": "LOWER", "isSleeper": False, "ladiesSeat": False, "price": 450.0, "status": "AVAILABLE", "row": 0, "column": 1},
                    {"seatNumber": "2W", "deck": "LOWER", "isSleeper": False, "ladiesSeat": False, "price": 450.0, "status": "OCCUPIED", "row": 0, "column": 0},
                ],
                "screenshotBase64": "Zm9v",
                "screenshotMime": "image/jpeg",
                "collectedAt": "2026-12-11T10:00:00+00:00",
            }
        )
        with patch.object(server, "_redbus_seatmap_impl", impl):
            res = self.client.post(
                "/seatmap",
                json={
                    "platform": "redbus",
                    "from_station": "Chennai",
                    "to_station": "Salem",
                    "date": "2026-12-12",
                    "operator": "ATS Travels",
                },
                headers={"x-api-key": "seat-secret"},
            )
        self.assertEqual(res.status_code, 200)
        body = res.json()
        self.assertTrue(body["ok"])
        self.assertEqual(body["seats"][0]["seatNumber"], "4W")
        self.assertEqual(body["platformKey"], "redbus")


class ReviewsTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(server.app)
        self._saved_key = os.environ.get("PRICE_FEED_API_KEY")
        os.environ["PRICE_FEED_API_KEY"] = "rev-secret"

    def tearDown(self):
        if self._saved_key is None:
            os.environ.pop("PRICE_FEED_API_KEY", None)
        else:
            os.environ["PRICE_FEED_API_KEY"] = self._saved_key

    def test_reviews_requires_key(self):
        res = self.client.post(
            "/reviews",
            json={"platform": "amazon", "url": "https://www.amazon.in/dp/B0TEST"},
        )
        self.assertEqual(res.status_code, 401)

    def test_reviews_rejects_unsupported_platform(self):
        res = self.client.post(
            "/reviews",
            json={"platform": "zepto", "url": "https://www.amazon.in/dp/B0TEST"},
            headers={"x-api-key": "rev-secret"},
        )
        self.assertEqual(res.status_code, 400)

    def test_reviews_contract_with_mocked_impl(self):
        impl = AsyncMock(
            return_value={
                "ok": True,
                "platform": "amazon",
                "url": "https://www.amazon.in/dp/B0TEST?th=1",
                "positives": [{"rating": 5.0, "title": "Great", "text": "Loved it"}],
                "negatives": [{"rating": 1.0, "title": "Bad", "text": "Battery poor"}],
                "totalCollected": 9,
                "collectedAt": "2026-12-11T10:00:00+00:00",
            }
        )
        with patch.object(server, "_reviews_impl", impl):
            res = self.client.post(
                "/reviews",
                json={"platform": "amazon", "url": "https://www.amazon.in/dp/B0TEST"},
                headers={"x-api-key": "rev-secret"},
            )
        self.assertEqual(res.status_code, 200)
        body = res.json()
        self.assertTrue(body["ok"])
        self.assertEqual(body["positives"][0]["title"], "Great")
        self.assertEqual(body["platformKey"], "amazon")


class JunkNameFilterTests(unittest.TestCase):
    def test_is_junk_name(self):
        self.assertTrue(server._is_junk_name("Quick filters"))
        self.assertTrue(server._is_junk_name("Quick filters · 1 kg"))
        self.assertTrue(server._is_junk_name("Welcome to IRCTC"))
        self.assertTrue(server._is_junk_name("आईआरसीटीसी में आपका स्वागत है"))
        self.assertTrue(server._is_junk_name("Sort by: Price"))
        self.assertFalse(server._is_junk_name("Yoga Bar High Protein Oats 1 kg"))
        self.assertFalse(server._is_junk_name("VAIGAI SF EXP (12635)"))
        self.assertTrue(server._is_junk_name(""))

    def test_filter_bar_heading_never_becomes_priced_item(self):
        # Regression (screenshot): Instamart merged card named the filter
        # bar "Quick filters" and priced it ₹99 next to a real product URL.
        html = (
            "<html><body><div>"
            "<h3>Quick filters</h3>"
            "<div>Yoga Bar High Protein Oats Dark Chocolate 1 kg</div>"
            "<div>₹407</div>"
            '<a href="/p/yoga-bar-oats">View</a>'
            "</div></body></html>"
        )
        items = server.items_from_html(
            html, "Yoga Bar protein oats", "https://instamart.in/search?q=oats"
        )
        for item in items:
            self.assertNotEqual(item["name"].lower(), "quick filters")
        if items:
            self.assertIn("Yoga Bar", items[0]["name"])

    def test_shopping_no_match_returns_honest_empty(self):
        html = (
            "<html><body><div>"
            "<h3>Samsung Galaxy S25 Ultra 5G</h3>"
            "<div>₹79999</div>"
            '<a href="/dp/B0TEST">View</a>'
            "</div></body></html>"
        )
        items = server.items_from_html(
            html, "motorola edge 70 pro", "https://www.amazon.in/s?k=motorola+edge+70+pro"
        )
        self.assertEqual(items, [])

    def test_irctc_listing_rejects_welcome_headings(self):
        html = (
            "<html><body>"
            "<h1>Welcome to IRCTC</h1>"
            "<h1>आईआरसीटीसी में आपका स्वागत है</h1>"
            "<h3>KASHI VISHWANATH EXP (15128)</h3>"
            "</body></html>"
        )
        items = server.items_from_html(
            html, "", "https://www.irctc.co.in/nget/train-search"
        )
        names = [i["name"] for i in items]
        self.assertTrue(any("KASHI VISHWANATH" in n for n in names), names)
        for n in names:
            self.assertNotIn("welcome", n.lower())
            self.assertNotIn("स्वागत", n)

    def test_result_cap_allows_more_than_six(self):
        cards = "".join(
            f'<div><h3>Edge Phone Model {i} 5G Android Smartphone</h3>'
            f"<div>₹{20000 + i * 100}</div>"
            f'<a href="/dp/B000000{i:03d}">View</a></div>'
            for i in range(10)
        )
        html = f"<html><body>{cards}</body></html>"
        items = server.items_from_html(
            html, "edge phone smartphone", "https://www.amazon.in/s?k=edge+phone"
        )
        self.assertEqual(len(items), 10)


class SlugAndTokenVariantTests(unittest.TestCase):
    def test_redbus_city_aliases(self):
        self.assertEqual(server._slugify("Bengaluru"), "bangalore")
        self.assertEqual(server._slugify("Mysuru"), "mysore")
        self.assertEqual(server._slugify("Chennai Egmore"), "chennai-egmore")
        url = server._redbus_search_url("Chennai", "Bengaluru", "2026-12-20")
        self.assertIn("chennai-to-bangalore", url)
        self.assertIn("onward=20-Dec-2026", url)

    def test_token_variants_singular_plural(self):
        self.assertTrue(server._matches_tokens("Fresh Tomato 500 g", ["tomatoes"]))
        self.assertTrue(server._matches_tokens("Desi Tomatoes", ["tomato"]))
        self.assertTrue(server._matches_tokens("Jivika Pretty Kurtis", ["kurti"]))
        self.assertFalse(server._matches_tokens("Samsung Galaxy S25", ["tomatoes"]))


class RouteQueryAndListingJunkTests(unittest.TestCase):
    def test_parse_route_query_strips_itinerary_tail(self):
        self.assertEqual(
            server._parse_route_query("Chennai to Salem buses 2026-12-13"),
            ("Chennai", "Salem"),
        )
        self.assertEqual(
            server._parse_route_query("show buses from Chennai to Madurai tomorrow"),
            ("Chennai", "Madurai"),
        )
        self.assertEqual(server._parse_route_query("Chennai"), ("Chennai", ""))

    def test_listing_footer_headings_are_not_results(self):
        # Regression: a failed redBus search returned footer headings
        # (About us / Support & Legal / Explore...) as bus listings.
        html = (
            "<html><body>"
            "<h3>About us</h3><h3>Support &amp; Legal</h3><h3>Explore</h3>"
            "<h3>ATS Travels</h3>"
            "</body></html>"
        )
        items = server.items_from_html(
            html, "ATS Travels", "https://www.redbus.in/search?from=CMA&to=SAL"
        )
        names = [i["name"] for i in items]
        self.assertIn("ATS Travels", names)
        for junk in ("About us", "Support & Legal", "Explore"):
            self.assertNotIn(junk, names)


class DistrictShowtimeParserTests(unittest.TestCase):
    # Line layout captured live from a District theatre page (Dec 2026).
    LINES = [
        "Movies", "Cinepolis BSR Mall OMR, Thoraipakkam, Chennai",
        "DEC", "12", "Sat", "Filters", "Tamil", "2D",
        "Makkal Kaavalan", "UA16+ | Tamil", "Action, Drama, Thriller", "Tamil",
        "09:00 AM", "11:05 AM", "02:05 PM", "05:05 PM", "08:05 PM", "11:05 PM",
        "Ramayana", "U | Tamil, Hindi", "Epic, Mythological", "Tamil",
        "10:15 AM", "12:00 PM", "03:05 PM", "3D", "Hindi", "06:55 PM", "3D",
        "Mr. Bhaarath", "U | Tamil", "Romance, Comedy", "Tamil", "01:55 PM",
    ]

    def test_parses_movie_blocks_with_times(self):
        shows = server.parse_district_showtime_lines(self.LINES)
        by_movie = {s["movie"]: s for s in shows}
        self.assertIn("Makkal Kaavalan", by_movie)
        self.assertEqual(by_movie["Makkal Kaavalan"]["language"], "Tamil")
        self.assertEqual(
            by_movie["Makkal Kaavalan"]["times"],
            ["09:00 AM", "11:05 AM", "02:05 PM", "05:05 PM", "08:05 PM", "11:05 PM"],
        )
        self.assertIn("Ramayana", by_movie)
        self.assertEqual(by_movie["Ramayana"]["language"], "Tamil")
        self.assertEqual(by_movie["Ramayana"]["format"], "3D")
        self.assertEqual(len(by_movie["Ramayana"]["times"]), 4)
        self.assertIn("Mr. Bhaarath", by_movie)

    def test_empty_and_nav_only_lines(self):
        self.assertEqual(server.parse_district_showtime_lines([]), [])
        self.assertEqual(
            server.parse_district_showtime_lines(["Movies", "Filters", "DEC", "12"]),
            [],
        )

    def test_seat_aria_parsing(self):
        avail = server.parse_district_seat_aria(
            "available  seat, class EXECUTIVE, row L, column 3, price 183"
        )
        self.assertEqual(avail["status"], "AVAILABLE")
        self.assertEqual(avail["seatNumber"], "L3")
        self.assertEqual(avail["category"], "Executive")
        self.assertEqual(avail["price"], 183.0)
        occ = server.parse_district_seat_aria(
            "unavailable seat, class NORMAL, row B, column 7"
        )
        self.assertEqual(occ["status"], "OCCUPIED")
        self.assertIsNone(occ["price"])
        self.assertIsNone(server.parse_district_seat_aria("Sort by price"))


class OrdersHelperTests(unittest.TestCase):
    def test_login_wall_detection(self):
        self.assertTrue(
            server.looks_like_login_wall(
                "https://www.amazon.in/ap/signin", "Hello, sign in to your account"
            )
        )
        self.assertTrue(
            server.looks_like_login_wall(
                "https://www.redbus.in/mybookings?login=true", "Enter email / mobile number"
            )
        )
        self.assertFalse(
            server.looks_like_login_wall(
                "https://www.amazon.in/gp/your-account/order-history",
                "Your Orders Order ID: 402-1234567-8901234 Upcoming",
            )
        )

    def test_parse_booking_card_text(self):
        parsed = server.parse_booking_card_text(
            "ATS Travels Chennai to Salem\nOrder ID: 402-1234567-8901234\nUpcoming\nCancel"
        )
        self.assertEqual(parsed["ref"], "402-1234567-8901234")
        self.assertEqual(parsed["status"], "Upcoming")
        self.assertIn("ATS Travels", parsed["title"])
        # Prose ("order placed on…") must not become a ref (TC-22 junk).
        prose = server.parse_booking_card_text("Your order placed on 10 December 2026\nTrack package")
        self.assertIsNone(prose["ref"])

    def test_cancel_endpoint_requires_confirm(self):
        client = TestClient(server.app)
        saved = os.environ.get("PRICE_FEED_API_KEY")
        os.environ["PRICE_FEED_API_KEY"] = "cancel-secret"
        try:
            res = client.post(
                "/cancel",
                json={"platform": "redbus", "bookingRef": "X1", "confirm": False},
                headers={"x-api-key": "cancel-secret"},
            )
            self.assertEqual(res.status_code, 400)
            self.assertIn("confirm", res.json()["detail"])
        finally:
            if saved is None:
                os.environ.pop("PRICE_FEED_API_KEY", None)
            else:
                os.environ["PRICE_FEED_API_KEY"] = saved


class HttpContractTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(server.app)
        self._saved_key = os.environ.get("PRICE_FEED_API_KEY")
        os.environ.pop("PRICE_FEED_API_KEY", None)

    def tearDown(self):
        if self._saved_key is None:
            os.environ.pop("PRICE_FEED_API_KEY", None)
        else:
            os.environ["PRICE_FEED_API_KEY"] = self._saved_key

    def test_health(self):
        res = self.client.get("/health")
        self.assertEqual(res.status_code, 200)
        self.assertTrue(res.json()["ok"])
        self.assertIn("zepto", res.json()["platforms"])

    def test_worker_platform_alias_normalized(self):
        # Worker sends platform=swiggy_instamart; Feed-B key is "instamart".
        fetcher = AsyncMock(return_value=[])
        with patch.object(server, "fetch_platform_items", fetcher):
            res = self.client.get(
                "/search",
                params={"platform": "swiggy_instamart", "query": "milk"},
            )
        self.assertEqual(res.status_code, 200)
        self.assertEqual(fetcher.await_args.args[0], "instamart")

    def test_unknown_platform_rejected(self):
        res = self.client.get("/search", params={"platform": "nope", "query": "milk"})
        self.assertEqual(res.status_code, 400)

    def test_search_contract_and_no_caching(self):
        sample = [
            {
                "name": "Amul Taaza Milk 500 ml",
                "price": 27.0,
                "mrp": 28.0,
                "quantity": "500 ml",
                "brand": None,
                "url": "https://www.zeptonow.com/product/1",
                "inStock": True,
            }
        ]
        fetcher = AsyncMock(return_value=sample)
        with patch.object(server, "fetch_platform_items", fetcher):
            first = self.client.get(
                "/search",
                params={"platform": "zepto", "query": "Amul Taaza milk 500 ml", "pincode": "600020"},
            )
            second = self.client.get(
                "/search",
                params={"platform": "zepto", "query": "Amul Taaza milk 500 ml", "pincode": "600020"},
            )
        self.assertEqual(first.status_code, 200)
        body = first.json()
        self.assertEqual(body["items"][0]["price"], 27.0)
        self.assertIn("collectedAt", body)
        self.assertEqual(second.status_code, 200)
        # Freshness: identical repeat query must fetch live again (no cache/replay).
        self.assertEqual(fetcher.await_count, 2)

    def test_api_key_required_when_configured(self):
        os.environ["PRICE_FEED_API_KEY"] = "test-secret-key"
        denied = self.client.get("/search", params={"platform": "zepto", "query": "milk"})
        self.assertEqual(denied.status_code, 401)

        fetcher = AsyncMock(return_value=[])
        with patch.object(server, "fetch_platform_items", fetcher):
            allowed = self.client.get(
                "/search",
                params={"platform": "zepto", "query": "milk"},
                headers={"x-api-key": "test-secret-key"},
            )
        self.assertEqual(allowed.status_code, 200)


class StrictProductMatchTests(unittest.TestCase):
    def test_pintola_query_only_accepts_pintola_oats(self):
        query = "What is the price of Pintola protein oats"
        self.assertTrue(
            server._strict_product_matches("Pintola High Protein Oats 1 kg", query)
        )
        # Same category, wrong brand -> must not be shown as the requested item.
        self.assertFalse(server._strict_product_matches("Quaker Oats 1 kg", query))
        # Same brand, wrong product -> must not be shown.
        self.assertFalse(
            server._strict_product_matches("Pintola All Natural Peanut Butter 1 kg", query)
        )

    def test_pack_size_must_not_conflict(self):
        self.assertFalse(server._strict_product_matches("Tomato 1 kg", "tomato 500 g"))
        self.assertTrue(server._strict_product_matches("Tomato Local 500g", "tomato 500 g"))
        self.assertTrue(server._strict_product_matches("Tomato Local 1000 g", "tomato 1 kg"))

    def test_plural_and_instructions_are_normalized(self):
        self.assertTrue(server._strict_product_matches("Farm Eggs 12 pieces", "price of eggs"))
        self.assertEqual(server._query_tokens("what is the price of Pintola protein oats on Blinkit"),
                         ["pintola", "protein", "oats"])

    def test_match_confidence(self):
        self.assertEqual(
            server._match_confidence("Pintola Protein Oats 1 kg", "pintola protein oats"),
            "exact",
        )
        self.assertEqual(server._match_confidence("Pintola Oats Protein 1 kg", "pintola protein oats"), "tokens")

    def test_multi_product_container_is_not_one_price(self):
        merged = (
            "1\n₹270\n₹310\nPintola Dark 400 g\nADD\n"
            "₹525\n₹620\nPintola Dark 1 kg\nADD\n"
            "₹19\n₹40\nPintola Choco 40 g"
        )
        self.assertTrue(server._looks_multi_product(None, merged))
        single = "₹270\n₹310\nPintola Dark Chocolate Oats\n400 g"
        self.assertFalse(server._looks_multi_product(None, single))

    def test_card_amounts_skip_delivery_threshold(self):
        amounts = server._card_amounts(
            "Pintola Muesli 400g\n₹284\nM.R.P: ₹325\n"
            "FREE delivery on orders over ₹149\nAdd to cart"
        )
        self.assertEqual(amounts, [284.0, 325.0])

    def test_card_amounts_skip_parenthesized_unit_price(self):
        amounts = server._card_amounts(
            "Pintola Oats 400g\n₹263.00\n₹\n263\n.00\n(\n₹657.50\n₹657.50\n /  kg)"
        )
        self.assertEqual(amounts, [263.0])

    def test_card_quantity_prefers_pack_size_over_protein(self):
        self.assertEqual(
            server._card_quantity(
                "Pintola 26g High Protein Oats 400g, No Refined Sugar",
                "Pintola 26g High Protein Oats 400g",
            ),
            "400g",
        )
        self.assertEqual(
            server._card_quantity("Pintola 26g High Protein Oats 1kg", "Pintola 26g High Protein Oats 1kg"),
            "1kg",
        )

    def test_brand_line_supplies_missing_amazon_brand(self):
        card_text = (
            "Sponsored\nYou are seeing this ad\nPintola\n"
            "26g High Protein Masala Oats 750g, Magic Masala\n"
            "₹375\nM.R.P: ₹425"
        )
        self.assertEqual(
            server._brand_line(card_text, "26g High Protein Masala Oats 750g, Magic Masala"),
            "Pintola",
        )

    def test_discount_from_text_and_mrp(self):
        self.assertEqual(server._card_discount("₹499 ₹599 20% off", 499, 599), ("20% off", 20))
        label, percent = server._card_discount("₹499 ₹599", 499, 599)
        self.assertEqual((label, percent), ("17% off", 17))

    def test_image_srcset_relative_and_lazy(self):
        from bs4 import BeautifulSoup

        card = BeautifulSoup(
            '<div><img data-src="/img/pintola.jpg 1x, /img/pintola@2x.jpg 2x"></div>',
            "html.parser",
        ).find("div")
        self.assertEqual(
            server._card_image_url(card, "https://www.zeptonow.com/search"),
            "https://www.zeptonow.com/img/pintola.jpg",
        )

    def test_best_product_url_prefers_real_pdp(self):
        from bs4 import BeautifulSoup

        card = BeautifulSoup(
            '<div><a href="/search?q=x">x</a><a href="/product/pintola-oats/p1">Pintola</a></div>',
            "html.parser",
        )
        self.assertEqual(
            server._best_product_url(card, "https://www.zeptonow.com/search", "zepto"),
            "https://www.zeptonow.com/product/pintola-oats/p1",
        )

    def test_live_pdp_url_shapes_are_accepted(self):
        cases = [
            ("zepto", "https://www.zeptonow.com/pn/pintola-oats/pvid/abc-123"),
            ("blinkit", "https://blinkit.com/prid/12345"),
            ("instamart", "https://www.swiggy.com/instamart/item/98765"),
            ("amazon", "https://www.amazon.in/Pintola-Oats/dp/B0ABCDEF12"),
            ("flipkart", "https://www.flipkart.com/pintola-oats/p/itm123"),
        ]
        for platform, url in cases:
            self.assertTrue(server._valid_product_url(platform, url), url)
        # A results page must never be treated as an addable product.
        self.assertFalse(
            server._valid_product_url("zepto", "https://www.zeptonow.com/search?query=pintola")
        )

    def test_cart_add_refuses_search_results_url(self):
        import asyncio

        result = asyncio.run(
            server._cart_add_from_product_url(
                None,
                "zepto",
                "https://www.zeptonow.com/search?query=pintola+protein+oats",
                "pintola protein oats",
                449,
                "https://www.zeptonow.com/cart",
            )
        )
        self.assertFalse(result["ok"])
        self.assertEqual(result["error"], "NOT_A_PRODUCT_URL")

    def test_image_found_in_ancestor_wrapper(self):
        from bs4 import BeautifulSoup

        card = BeautifulSoup(
            '<div class="card"><img src="https://cdn.example/pintola.jpg">'
            '<div class="price-name"><div>Pintola Protein Oats</div><div>₹449</div></div></div>',
            "html.parser",
        ).find("div", class_="price-name")
        self.assertEqual(
            server._card_image_url(card, "https://www.zeptonow.com/search"),
            "https://cdn.example/pintola.jpg",
        )

    def test_shopping_page_rejects_unrelated_products(self):
        html = """
        <html><body>
          <div class="card"><div>Pintola High Protein Oats 1 kg</div><div>₹449</div></div>
          <div class="card"><div>Quaker Oats 1 kg</div><div>₹199</div></div>
        </body></html>
        """
        items = server.items_from_html(
            html,
            "pintola protein oats",
            "https://www.zeptonow.com/search?query=pintola",
            "zepto",
        )
        self.assertEqual([item["name"] for item in items], ["Pintola High Protein Oats 1 kg"])

    def test_shopping_cards_carry_image_discount_and_product_link(self):
        html = """
        <html><body>
          <div class="card">
            <a href="/product/pintola-oats/p1"><img data-src="/img/p1.jpg"></a>
            <a href="/product/pintola-oats/p1">Pintola High Protein Oats 1 kg</a>
            <div>1 kg</div><div>₹449</div><div>₹599</div><div>25% off</div>
          </div>
        </body></html>
        """
        items = server.items_from_html(
            html,
            "pintola protein oats",
            "https://www.zeptonow.com/search?query=pintola",
            "zepto",
        )
        self.assertEqual(len(items), 1)
        item = items[0]
        self.assertEqual(item["imageUrl"], "https://www.zeptonow.com/img/p1.jpg")
        self.assertEqual(item["discountPercent"], 25)
        self.assertEqual(item["url"], "https://www.zeptonow.com/product/pintola-oats/p1")
        self.assertEqual(item["urlConfidence"], "product")


class SearchAllEndpointTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(server.app)
        self._saved_key = os.environ.get("PRICE_FEED_API_KEY")
        os.environ["PRICE_FEED_API_KEY"] = "fanout-secret"

    def tearDown(self):
        if self._saved_key is None:
            os.environ.pop("PRICE_FEED_API_KEY", None)
        else:
            os.environ["PRICE_FEED_API_KEY"] = self._saved_key

    def test_default_platforms_and_partial_status(self):
        async def fake(platform, query, pincode, location, **kwargs):
            diagnostics = kwargs.get("diagnostics")
            if platform == "amazon":
                if diagnostics is not None:
                    diagnostics["status"] = "EMPTY"
                return []
            if diagnostics is not None:
                diagnostics["status"] = "OK"
            return [
                {
                    "name": f"{platform} Pintola High Protein Oats 1 kg",
                    "price": 449,
                    "url": f"https://{platform}.example/product/p1",
                }
            ]

        with patch.object(server, "fetch_platform_items", AsyncMock(side_effect=fake)):
            res = self.client.post(
                "/search-all",
                json={"query": "pintola protein oats"},
                headers={"x-api-key": "fanout-secret"},
            )

        self.assertEqual(res.status_code, 200)
        body = res.json()
        self.assertEqual(
            {report["platformKey"] for report in body["platforms"]},
            {"blinkit", "instamart", "zepto", "amazon", "flipkart"},
        )
        statuses = {report["platformKey"]: report["status"] for report in body["platforms"]}
        self.assertEqual(statuses["amazon"], "EMPTY")
        self.assertEqual(statuses["blinkit"], "OK")
        self.assertEqual(body["total"], 4)
        self.assertTrue(all("platformKey" in item for item in body["items"]))

    def test_platform_filter_searches_only_that_platform(self):
        fetcher = AsyncMock(return_value=[])
        with patch.object(server, "fetch_platform_items", fetcher):
            res = self.client.post(
                "/search-all",
                json={"query": "pintola protein oats", "platforms": ["blinkit"]},
                headers={"x-api-key": "fanout-secret"},
            )
        self.assertEqual(res.status_code, 200)
        called = [call.args[0] for call in fetcher.call_args_list]
        self.assertEqual(called, ["blinkit"])


if __name__ == "__main__":
    unittest.main()
