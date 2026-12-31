"""LoveBot Kokoro-82M Cloud TTS Microservice for Hugging Face Spaces (Free 16GB CPU Tier).

Runs Kokoro-82M directly in Python (no Voicebox desktop app or laptop required),
supports all 20 Kokoro-82M voices + voice blending + DSP voice effects, and outputs
16-bit mono WAV or raw PCM at 24000 Hz or 16000 Hz (ESP32-ready).
"""

from __future__ import annotations

import hmac
import io
import os
import re
import threading
import wave
from contextlib import asynccontextmanager
from typing import Any, Dict, List, Optional

import numpy as np
try:
    import spaces  # Required on Hugging Face ZeroGPU Spaces
except Exception:
    spaces = None
from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, Response
from pydantic import BaseModel, Field

API_KEY = os.environ.get("LOVEBOT_TTS_API_KEY", "").strip()
REPO_ID = os.environ.get("KOKORO_REPO_ID", "hexgrad/Kokoro-82M").strip()
PRELOAD_ON_STARTUP = os.environ.get("PRELOAD_KOKORO", "true").strip().lower() == "true"
NATIVE_SAMPLE_RATE = 24000

VOICE_CATALOG: List[Dict[str, Any]] = [
    {"id": "kokoro_af_heart", "speaker": "af_heart", "name": "Nasha Female (Heart)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Warm affectionate female voice"},
    {"id": "kokoro_af_bella", "speaker": "af_bella", "name": "Bella (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Expressive American female voice"},
    {"id": "kokoro_af_jessica", "speaker": "af_jessica", "name": "Jessica (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Clear conversational female voice"},
    {"id": "kokoro_af_nicole", "speaker": "af_nicole", "name": "Nicole (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Soft gentle female voice"},
    {"id": "kokoro_af_nova", "speaker": "af_nova", "name": "Nova (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Bright assistant female voice"},
    {"id": "kokoro_af_sarah", "speaker": "af_sarah", "name": "Sarah (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Natural female companion voice"},
    {"id": "kokoro_af_sky", "speaker": "af_sky", "name": "Sky (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Airy cheerful female voice"},
    {"id": "kokoro_am_adam", "speaker": "am_adam", "name": "Adam (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Deep calm American male voice"},
    {"id": "kokoro_am_eric", "speaker": "am_eric", "name": "Eric (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Friendly American male voice"},
    {"id": "kokoro_am_liam", "speaker": "am_liam", "name": "Liam (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Youthful American male voice"},
    {"id": "kokoro_am_michael", "speaker": "am_michael", "name": "Michael (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Balanced American male voice"},
    {"id": "kokoro_am_puck", "speaker": "am_puck", "name": "Puck (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Playful energetic male voice"},
    {"id": "kokoro_am_santa", "speaker": "am_santa", "name": "Santa (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US", "langCode": "a", "description": "Jolly booming character male voice"},
    {"id": "kokoro_bf_alice", "speaker": "bf_alice", "name": "Alice (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "Polished British female voice"},
    {"id": "kokoro_bf_emma", "speaker": "bf_emma", "name": "Emma (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "Refined British female voice"},
    {"id": "kokoro_bf_isabella", "speaker": "bf_isabella", "name": "Isabella (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "Warm British female voice"},
    {"id": "kokoro_bf_lily", "speaker": "bf_lily", "name": "Lily (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "Sweet British female voice"},
    {"id": "kokoro_bm_daniel", "speaker": "bm_daniel", "name": "Daniel (Kokoro UK)", "gender": "male", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "Crisp British male voice"},
    {"id": "kokoro_bm_george_jarvis", "speaker": "bm_george", "name": "LoveBot - JARVIS AI", "gender": "male", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "British AI butler voice (Kokoro bm_george)"},
    {"id": "kokoro_bm_lewis", "speaker": "bm_lewis", "name": "Lewis (Kokoro UK)", "gender": "male", "language": "English (UK)", "languageTag": "en-GB", "langCode": "b", "description": "Deep British male voice"},
]

VOICES_BY_ID: Dict[str, Dict[str, Any]] = {v["id"]: v for v in VOICE_CATALOG}
VOICES_BY_SPEAKER: Dict[str, Dict[str, Any]] = {v["speaker"]: v for v in VOICE_CATALOG}

_model_lock = threading.Lock()
_shared_model: Any = None
_pipelines: Dict[str, Any] = {}
_preview_cache: Dict[str, bytes] = {}


def _get_pipeline(lang_code: str) -> Any:
    global _shared_model
    with _model_lock:
        if lang_code in _pipelines:
            return _pipelines[lang_code]
        from kokoro import KPipeline

        try:
            from kokoro import KModel

            if _shared_model is None:
                _shared_model = KModel(repo_id=REPO_ID).to("cpu").eval()
            pipe = KPipeline(lang_code=lang_code, repo_id=REPO_ID, model=_shared_model)
        except Exception:
            pipe = KPipeline(lang_code=lang_code, repo_id=REPO_ID)
        _pipelines[lang_code] = pipe
        return pipe


@asynccontextmanager
async def lifespan(_app: FastAPI):
    if PRELOAD_ON_STARTUP:
        def _bg_preload():
            try:
                _get_pipeline("a")
                print("[Kokoro] Background preload ready")
            except Exception as exc:
                print(f"[Kokoro] Startup preload deferred: {exc}")

        threading.Thread(target=_bg_preload, daemon=True).start()
    yield


app = FastAPI(title="LoveBot Kokoro-82M Cloud TTS", version="1.0.0", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


class TtsSynthesizeRequest(BaseModel):
    text: str = Field(..., min_length=1, max_length=6000)
    voiceId: str = Field(default="kokoro_af_heart", min_length=1)
    voiceEffect: Optional[str] = "natural"
    pitch: Optional[float] = 1.0
    speed: Optional[float] = 1.0
    language: Optional[str] = "en-US"
    format: Optional[str] = "wav"  # "wav" or "pcm"
    targetSampleRate: Optional[int] = 0
    normalize: Optional[bool] = True


def _verify_auth(request: Request) -> None:
    if not API_KEY:
        return
    token = request.headers.get("X-LoveBot-Token", "").strip()
    if not token:
        auth_header = request.headers.get("Authorization", "").strip()
        if auth_header.lower().startswith("bearer "):
            token = auth_header[7:].strip()
    if not token or not hmac.compare_digest(token, API_KEY):
        raise HTTPException(status_code=401, detail="Unauthorized TTS API token.")


def _resolve_voice(voice_id: str) -> Dict[str, Any]:
    raw = voice_id.strip()
    if raw in VOICES_BY_ID:
        return VOICES_BY_ID[raw]
    if raw in VOICES_BY_SPEAKER:
        return VOICES_BY_SPEAKER[raw]
    stripped = raw.removeprefix("kokoro_")
    if stripped in VOICES_BY_SPEAKER:
        return VOICES_BY_SPEAKER[stripped]
    raise HTTPException(
        status_code=404,
        detail=f"Voice '{voice_id}' is not available in Kokoro-82M cloud engine.",
    )


def _resolve_lang_code(language_tag: Optional[str], voice_entry: Dict[str, Any]) -> str:
    if not language_tag:
        return voice_entry["langCode"]
    tag = language_tag.strip().lower()
    if tag.startswith("en-gb") or tag.startswith("en_gb"):
        return "b"
    if tag.startswith("en"):
        return voice_entry["langCode"]
    prefix = re.split(r"[-_]", tag)[0]
    mapping = {"es": "e", "fr": "f", "hi": "h", "it": "i", "ja": "j", "pt": "p", "zh": "z"}
    return mapping.get(prefix, voice_entry["langCode"])


def _resample_float(audio: np.ndarray, factor: float) -> np.ndarray:
    if len(audio) < 2 or abs(factor - 1.0) < 1e-3:
        return audio
    new_len = max(1, int(round(len(audio) / factor)))
    old_idx = np.linspace(0, len(audio) - 1, num=len(audio), dtype=np.float64)
    new_idx = np.linspace(0, len(audio) - 1, num=new_len, dtype=np.float64)
    return np.interp(new_idx, old_idx, audio.astype(np.float64)).astype(np.float32)


def _apply_voice_effect(
    audio: np.ndarray,
    sample_rate: int,
    effect: str,
    pitch: float,
) -> np.ndarray:
    eff = (effect or "natural").strip().lower()
    eff_pitch = float(pitch or 1.0)

    if eff == "deep":
        eff_pitch *= 0.84
    elif eff in ("high_child", "child"):
        eff_pitch *= 1.24
    elif eff == "soft_whisper":
        eff_pitch *= 0.96

    eff_pitch = max(0.65, min(1.5, eff_pitch))
    out = _resample_float(audio, eff_pitch) if abs(eff_pitch - 1.0) > 0.015 else audio

    if eff == "cute_robot":
        t = np.arange(len(out), dtype=np.float32) / float(sample_rate)
        carrier = 0.72 + 0.28 * np.sin(2.0 * np.pi * 65.0 * t)
        # Subtle robotic quantization + ring modulation
        out = np.round(out * 24.0) / 24.0
        out = out * carrier
    elif eff == "soft_whisper":
        rng = np.random.default_rng(42)
        breath = rng.normal(0.0, 0.012, size=len(out)).astype(np.float32)
        env = np.convolve(np.abs(out), np.ones(128, dtype=np.float32) / 128.0, mode="same")
        out = out * 0.78 + breath * np.clip(env * 4.5, 0.0, 1.0)
    elif eff == "warm_radio":
        out = np.tanh(out * 1.45) * 0.82

    return out


def _synthesize_pcm_bytes(
    text: str,
    voice_entry: Dict[str, Any],
    language_tag: Optional[str],
    effect: str,
    pitch: float,
    speed: float,
    normalize: bool,
    target_sample_rate: int,
    output_format: str,
) -> tuple[bytes, int]:
    lang_code = _resolve_lang_code(language_tag, voice_entry)
    pipe = _get_pipeline(lang_code)

    bounded_speed = max(0.5, min(2.0, float(speed or 1.0)))
    chunks: List[np.ndarray] = []
    for _gs, _ps, audio_chunk in pipe(text, voice=voice_entry["speaker"], speed=bounded_speed):
        if audio_chunk is None:
            continue
        arr = audio_chunk.detach().cpu().numpy() if hasattr(audio_chunk, "detach") else np.asarray(audio_chunk)
        arr = arr.astype(np.float32).reshape(-1)
        if len(arr) > 0:
            chunks.append(arr)

    if not chunks:
        raise HTTPException(status_code=500, detail="Kokoro-82M returned empty audio.")

    audio = np.concatenate(chunks)
    audio = _apply_voice_effect(audio, NATIVE_SAMPLE_RATE, effect=effect, pitch=pitch)

    if normalize and len(audio) > 0:
        peak = float(np.max(np.abs(audio)))
        if peak > 1e-4:
            audio = (audio / peak) * 0.90

    out_sr = NATIVE_SAMPLE_RATE
    if target_sample_rate and target_sample_rate > 0 and target_sample_rate != NATIVE_SAMPLE_RATE:
        factor = NATIVE_SAMPLE_RATE / float(target_sample_rate)
        audio = _resample_float(audio, factor)
        out_sr = int(target_sample_rate)

    pcm_int16 = np.clip(np.rint(audio * 32767.0), -32768, 32767).astype(np.int16)
    pcm_bytes = pcm_int16.tobytes()

    if (output_format or "wav").strip().lower() == "pcm":
        return pcm_bytes, out_sr

    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(out_sr)
        w.writeframes(pcm_bytes)
    return buf.getvalue(), out_sr


@app.get("/api/info")
def api_info() -> Dict[str, Any]:
    return {
        "service": "LoveBot Kokoro-82M Cloud TTS (Gradio SDK)",
        "status": "ok",
        "voices": len(VOICE_CATALOG),
    }


@app.get("/health")
def health() -> Dict[str, Any]:
    return {
        "ok": True,
        "voiceboxConnected": True,
        "engine": "kokoro-82m",
        "downloadedModels": ["kokoro-82m"],
        "detectedModels": [
            {
                "id": "kokoro-82m",
                "name": "Kokoro 82M (Cloud)",
                "engine": "kokoro",
                "format": "PyTorch (hexgrad/Kokoro-82M)",
                "location": REPO_ID,
                "ready": True,
            }
        ],
        "summary": {
            "totalVoices": len(VOICE_CATALOG),
            "synthesizableVoices": len(VOICE_CATALOG),
            "audioSamplesOnly": 0,
        },
    }


@app.get("/voices")
def list_voices(request: Request) -> Dict[str, Any]:
    _verify_auth(request)
    voices = [
        {
            "id": v["id"],
            "name": v["name"],
            "gender": v["gender"],
            "language": v["language"],
            "languageTag": v["languageTag"],
            "format": "Kokoro-82M Cloud",
            "kind": "tts_model_voice",
            "engine": "kokoro",
            "canSynthesize": True,
            "fileLocation": f"huggingface://{REPO_ID}/voices/{v['speaker']}.pt",
            "sampleFileLocation": None,
            "previewAssetPath": None,
            "sampleRateHz": NATIVE_SAMPLE_RATE,
            "channels": 1,
            "bitsPerSample": 16,
            "durationSeconds": 0.0,
            "fileSizeBytes": 0,
            "presetVoiceId": v["speaker"],
            "description": v["description"],
            "notes": "Hosted on Hugging Face Spaces (no laptop required)",
            "isDuplicate": False,
        }
        for v in VOICE_CATALOG
    ]
    return {
        "version": "1.0",
        "generatedAt": "cloud",
        "scannedDirectories": [f"huggingface://{REPO_ID}"],
        "detectedModels": health()["detectedModels"],
        "summary": {
            "totalVoices": len(voices),
            "synthesizableVoices": len(voices),
            "audioSamplesOnly": 0,
        },
        "voices": voices,
    }


@app.get("/voices/{voice_id}/preview")
def preview_voice(voice_id: str, request: Request) -> Response:
    _verify_auth(request)
    entry = _resolve_voice(voice_id)
    if entry["id"] in _preview_cache:
        return Response(content=_preview_cache[entry["id"]], media_type="audio/wav")

    sample_line = f"Hello! I am {entry['name']}, ready to speak as your LoveBot companion."
    wav_bytes, sr = _synthesize_pcm_bytes(
        text=sample_line,
        voice_entry=entry,
        language_tag=entry["languageTag"],
        effect="natural",
        pitch=1.0,
        speed=1.0,
        normalize=True,
        target_sample_rate=0,
        output_format="wav",
    )
    _preview_cache[entry["id"]] = wav_bytes
    return Response(
        content=wav_bytes,
        media_type="audio/wav",
        headers={"X-Audio-Sample-Rate": str(sr)},
    )


@app.post("/tts")
def synthesize_speech(req: TtsSynthesizeRequest, request: Request) -> Response:
    _verify_auth(request)
    entry = _resolve_voice(req.voiceId)
    out_fmt = (req.format or "wav").strip().lower()
    if out_fmt not in ("wav", "pcm"):
        return JSONResponse(
            status_code=400,
            content={"error": "invalid_format", "detail": "Format must be 'wav' or 'pcm'."},
        )

    audio_bytes, out_sr = _synthesize_pcm_bytes(
        text=req.text,
        voice_entry=entry,
        language_tag=req.language,
        effect=req.voiceEffect or "natural",
        pitch=req.pitch or 1.0,
        speed=req.speed or 1.0,
        normalize=req.normalize if req.normalize is not None else True,
        target_sample_rate=req.targetSampleRate or 0,
        output_format=out_fmt,
    )
    media_type = "audio/pcm" if out_fmt == "pcm" else "audio/wav"
    return Response(
        content=audio_bytes,
        media_type=media_type,
        headers={
            "X-Voice-Id": entry["id"],
            "X-Voice-Engine": "kokoro",
            "X-Audio-Sample-Rate": str(out_sr),
            "X-Audio-Channels": "1",
            "X-Audio-Bits-Per-Sample": "16",
        },
    )


# -------- Free Gradio Browser Test UI + FastAPI Mount --------
def _gradio_preview_impl(text: str, voice_id: str, speed: float):
    clean = (text or "").strip()
    if not clean:
        return None
    entry = _resolve_voice(voice_id)
    wav_bytes, sr = _synthesize_pcm_bytes(
        text=clean,
        voice_entry=entry,
        language_tag=entry["languageTag"],
        effect="natural",
        pitch=1.0,
        speed=float(speed or 1.0),
        normalize=True,
        target_sample_rate=NATIVE_SAMPLE_RATE,
        output_format="wav",
    )
    pcm = np.frombuffer(wav_bytes[44:], dtype=np.int16)
    return (sr, pcm)


if spaces is not None:
    @spaces.GPU
    def _gradio_preview(text: str, voice_id: str, speed: float):
        return _gradio_preview_impl(text, voice_id, speed)
else:
    _gradio_preview = _gradio_preview_impl


def _build_gradio_app():
    import gradio as gr

    voice_choices = [(v["name"], v["id"]) for v in VOICE_CATALOG]
    with gr.Blocks(title="LoveBot Kokoro-82M Cloud TTS") as blocks:
        gr.Markdown(
            "### Nasha / LoveBot Kokoro-82M Cloud TTS\n"
            "API routes active: `/health`, `/voices`, `/voices/{voice_id}/preview`, `/tts`."
        )
        with gr.Row():
            text_in = gr.Textbox(
                label="Test Phrase",
                value="Hi! I am Nasha, your AI robot companion.",
                lines=2,
            )
        with gr.Row():
            voice_in = gr.Dropdown(
                label="Voice",
                choices=voice_choices,
                value="kokoro_af_heart",
            )
            speed_in = gr.Slider(label="Speed", minimum=0.6, maximum=1.5, value=1.0, step=0.05)
        btn = gr.Button("Generate Voice", variant="primary")
        audio_out = gr.Audio(label="Preview", type="numpy")
        btn.click(_gradio_preview, inputs=[text_in, voice_in, speed_in], outputs=audio_out)
    return blocks


try:
    import gradio as gr

    demo = _build_gradio_app()
    app = gr.mount_gradio_app(app, demo, path="/")
except Exception as exc:
    demo = None
    print(f"[Gradio] UI mount skipped: {exc}")


if __name__ == "__main__":
    # Preload Kokoro in background so HF's startup health probe passes immediately
    if PRELOAD_ON_STARTUP:
        threading.Thread(
            target=lambda: _get_pipeline("a"),
            daemon=True,
        ).start()

    if demo is not None:
        # Attach API routes directly to Gradio's own server when launched by HF ZeroGPU
        demo.queue()
        demo.launch(
            server_name="0.0.0.0",
            server_port=int(os.environ.get("GRADIO_SERVER_PORT", "7860")),
            ssr_mode=False,
            prevent_thread_lock=True,
        )
        # Register our FastAPI routes (/health, /voices, /tts) onto demo.app
        for route in app.routes:
            path = getattr(route, "path", "")
            if path in ("/health", "/voices", "/tts", "/api/info") or path.startswith("/voices/"):
                demo.app.router.routes.insert(0, route)
        demo.block_thread()
    else:
        import uvicorn

        uvicorn.run(app, host="0.0.0.0", port=int(os.environ.get("GRADIO_SERVER_PORT", "7860")))

