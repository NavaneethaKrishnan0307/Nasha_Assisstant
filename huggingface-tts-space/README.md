---
title: LoveBot Kokoro TTS
emoji: 🎙️
colorFrom: purple
colorTo: indigo
sdk: gradio
sdk_version: 5.23.0
app_file: app.py
pinned: false
---

# LoveBot Kokoro-82M Cloud TTS Space (Free Gradio SDK)

Free, laptop-free Kokoro-82M neural TTS microservice designed to run on a **Hugging Face Gradio Space** (free tier — no paid Docker SDK required) behind your `nasha-ai` Cloudflare Worker.

## Setup (5 minutes, 100% Free)

1. Go to [huggingface.co/new-space](https://huggingface.co/new-space):
   - **Space name**: `lovebot-kokoro-tts`
   - **SDK**: `Gradio` (Blank)
   - **Hardware**: `ZeroGPU · FREE` (or `CPU basic · FREE` if shown)
   - **Visibility**: **Private** (recommended)
2. Upload these **4 files** from `huggingface-tts-space/` (you do **not** need `Dockerfile`):
   - `app.py`
   - `requirements.txt`
   - `packages.txt`
   - `README.md`
3. In your Space **Settings → Variables and secrets**, add a **Secret**:
   - Name: `LOVEBOT_TTS_API_KEY`
   - Value: any strong random string (e.g. `lovebot_tts_sec_...`)
4. Create a Hugging Face **Read** Access Token at [huggingface.co/settings/tokens](https://huggingface.co/settings/tokens) (`hf_...`).
5. In `cloudflare-worker/`, link your Space to `nasha-ai`:
   ```powershell
   npx wrangler secret put HF_TTS_SPACE_URL
   # Enter: https://<your-hf-username>-lovebot-kokoro-tts.hf.space

   npx wrangler secret put HF_TOKEN
   # Enter: hf_...

   npx wrangler secret put LOVEBOT_TTS_API_KEY
   # Enter: the exact same LOVEBOT_TTS_API_KEY you set in the Space

   npx wrangler deploy
   ```
6. Press **Reset** on your ESP32-S3—Serial Monitor will print:
   ```text
   [TTS] Cloud Kokoro configured: YES
   ```
   and Nasha will immediately speak in **Kokoro-82M**!
