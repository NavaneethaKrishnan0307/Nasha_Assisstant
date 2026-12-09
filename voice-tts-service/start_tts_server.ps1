param(
    [int]$Port = 17860,
    [string]$VoiceboxUrl = "http://127.0.0.1:17493"
)

$env:LOVEBOT_TTS_PORT = "$Port"
$env:VOICEBOX_URL = $VoiceboxUrl

Write-Host "Starting LoveBot Voice Studio TTS Gateway on http://0.0.0.0:$Port (backend: $VoiceboxUrl)..."
Write-Host "Tip for USB Android device: run 'adb reverse tcp:$Port tcp:$Port' so http://127.0.0.1:$Port works on your phone."

Set-Location $PSScriptRoot
py server.py
