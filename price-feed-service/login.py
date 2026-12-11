"""One-time headed-browser login for Feed-B platform profiles.

Run once per platform:  py login.py zepto
A real Chrome window opens. Log in (phone/OTP as usual), make sure your
delivery pincode/location is set correctly in the site, then return here
and press Enter. The session is stored in browser-profiles/<platform>/
(git-ignored) and reused by server.py for live price fetches.
"""

from __future__ import annotations

import argparse
import asyncio
import sys
from pathlib import Path

from server import PLATFORMS, PROFILE_ROOT


async def login(platform: str) -> None:
    from playwright.async_api import async_playwright

    profile_dir = PROFILE_ROOT / platform
    profile_dir.mkdir(parents=True, exist_ok=True)
    url = PLATFORMS[platform].get("login_url") or PLATFORMS[platform]["search_url"].format(q="milk")
    async with async_playwright() as pw:
        context = await pw.chromium.launch_persistent_context(
            user_data_dir=str(profile_dir),
            headless=False,
            viewport={"width": 1280, "height": 800},
            locale="en-IN",
        )
        page = context.pages[0] if context.pages else await context.new_page()
        await page.goto(url, wait_until="domcontentloaded", timeout=60_000)
        print(f"\n[{platform}] Browser opened at {url}")
        if platform == "instamart":
            print("   Swiggy login is the 'Login' popup (top-right) on this homepage — same account works for Instamart.")
        print("1) Log in with your account.")
        print("2) Confirm your delivery pincode/location is correct on the site.")
        print("3) Close any popups, then return here and press Enter.")
        input("Press Enter when done... ")
        await context.close()
        print(f"[{platform}] Session saved to {profile_dir}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Feed-B one-time platform login")
    parser.add_argument(
        "platforms",
        nargs="*",
        choices=sorted(PLATFORMS.keys()),
        help="Platform(s) to log into (default: all, one by one)",
    )
    args = parser.parse_args()
    targets = args.platforms or sorted(PLATFORMS.keys())
    for platform in targets:
        asyncio.run(login(platform))
    print("All done. Start the service with: py server.py")


if __name__ == "__main__":
    sys.exit(main())
