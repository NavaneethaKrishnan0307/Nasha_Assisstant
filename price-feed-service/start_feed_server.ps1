param(
    [int]$Port = 17861,
    [string]$ApiKey = ""
)

$env:PRICE_FEED_PORT = "$Port"
if ($ApiKey) { $env:PRICE_FEED_API_KEY = $ApiKey }

Write-Host "Starting LoveBot Feed-B live price service on http://127.0.0.1:$Port ..."
Write-Host "One-time setup first (per platform):  py login.py zepto"
Write-Host "Expose securely (free):              cloudflared tunnel --url http://localhost:$Port"
Write-Host "Then set the same key + tunnel URL as Worker secrets:"
Write-Host "  npx wrangler secret put ZEPTO_API_KEY   (value: your API key)"
Write-Host "  npx wrangler secret put ZEPTO_API_URL   (value: https://<tunnel-host>)"

Set-Location $PSScriptRoot
py server.py
