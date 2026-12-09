---
title: LoveBot Kokoro TTS
emoji: 🎙️
colorFrom: purple
colorTo: indigo
sdk: docker
app_port: 7860
pinned: false
---

# LoveBot Kokoro-82M Cloud TTS Space (Option A)

Free, laptop-free Kokoro-82M neural TTS microservice designed to run inside a **Private** Hugging Face Space (`cpu-basic`, 16 GB RAM, $0/month) behind your `nasha-ai` Cloudflare Worker.

## Setup (5 minutes, 100% Free)

1. Go to [huggingface.co/new-space](https://huggingface.co/new-space):
   - **Space name**: `lovebot-kokoro-tts`
   - **SDK**: `Docker` (Blank)
   - **Hardware**: `CPU basic · 2 vCPU · 16 GB RAM · FREE`
   - **Visibility**: **Private** (recommended for security)
2. Upload the 4 files from `huggingface-tts-space/`:
   - `Dockerfile`
   - `requirements.txt`
   - `app.py`
   - `README.md`
3. In your Space **Settings → Variables and secrets**, add a **Secret**:
   - `LOVEBOT_TTS_API_KEY` = any strong random string (e.g. `lovebot_tts_sec_...`)
4. Create a Hugging Face Read Access Token at [huggingface.co/settings/tokens](https://huggingface.co/settings/tokens) (`hf_...`).
5. In `cloudflare-worker/`, upload these 3 secrets to your Worker:
   ```powershell
   npx wrangler secret put HF_TTS_SPACE_URL
   # Enter: https://<your-hf-username>-lovebot-kokoro-tts.hf.space

   npx wrangler secret put HF_TOKEN
   # Enter: hf_...

   npx wrangler secret put LOVEBOT_TTS_API_KEY
   # Enter: the exact same LOVEBOT_TTS_API_KEY you set in the Space
   ```
6. Deploy the updated Cloudflare Worker:
   ```powershell
   npx wrangler deploy
   ```

Once deployed, your **Love Voice** AIbot in the Android app (and future tiny ESP32 hardware) works over 5G/Wi-Fi anywhere without your laptop turned on.
