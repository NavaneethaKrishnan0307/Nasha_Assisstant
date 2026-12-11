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


class ParseMoneyTests(unittest.TestCase):
    def test_parse_money(self):
        self.assertEqual(server.parse_money("₹1,299"), 1299.0)
        self.assertEqual(server.parse_money("MRP 28"), 28.0)
        self.assertEqual(server.parse_money(27.5), 27.5)
        self.assertIsNone(server.parse_money(None))
        self.assertIsNone(server.parse_money("free"))
        self.assertIsNone(server.parse_money(0))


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

    def test_next_data_json_parsed_and_deduplicated(self):
        items = server.items_from_html(NEXT_DATA_HTML, "milk", "https://example.test/search")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "Amul Taaza Milk 500 ml")
        self.assertEqual(items[0]["price"], 27.0)
        self.assertEqual(items[0]["mrp"], 28.0)
        self.assertEqual(items[0]["quantity"], "500 ml")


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


if __name__ == "__main__":
    unittest.main()
