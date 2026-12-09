# LoveBot Voice Studio TTS Gateway

Local Python TTS service connecting **LoveBot Connect (Android)** and **ESP32-S3** to your downloaded voice models and samples in `D:\VoiceboxModels\voice_box`, `D:\VoiceboxModels\huggingface\hub`, and `D:\LoveBotVoices` (strictly read-only — original files are never modified, renamed, or deleted).

## Components

- `scanner.py`: Scans `D:\VoiceboxModels\voice_box` and downloaded HuggingFace models (`Kokoro-82M`, `Qwen3-TTS-12Hz-0.6B-CustomVoice`), distinguishes actual neural TTS models vs. audio-only `.wav` samples, and builds a structured `voice_registry.json`.
- `server.py`: FastAPI gateway (`0.0.0.0:17860`) exposing:
  - `GET /health`
  - `GET /voices` (and `POST /voices/rescan`)
  - `GET /voices/{voice_id}/preview`
  - `POST /tts` (generates 16-bit mono WAV or raw PCM, with optional `targetSampleRate=16000` for ESP32-S3)

## Starting the Server

1. Ensure Voicebox is running on your PC (`http://127.0.0.1:17493`).
2. Run:
   ```powershell
   .\start_tts_server.ps1
   ```
3. **Connecting from Android**:
   - **USB Phone**: Run `adb reverse tcp:17860 tcp:17860`, then use `http://127.0.0.1:17860` in LoveBot Voice Settings.
   - **Android Emulator**: Use `http://10.0.2.2:17860`.
   - **Wi-Fi Phone (no USB)**: Use `http://<YOUR_PC_LAN_IP>:17860`.
