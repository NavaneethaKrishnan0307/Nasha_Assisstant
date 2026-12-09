"""LoveBot Local Dynamic TTS Gateway Service.

Scans D:\\VoiceboxModels\\voice_box, HuggingFace downloaded TTS models (Kokoro-82M, Qwen3-TTS),
and D:\\LoveBotVoices read-only, then serves dynamic neural speech synthesis (WAV / 16-bit PCM)
for LoveBot Connect Android & ESP32-S3 hardware over LAN / USB ADB reverse.
"""

from __future__ import annotations

import io
import os
import re
import wave
from pathlib import Path
from typing import Any, Dict, Optional

import httpx
import numpy as np
import uvicorn
from fastapi import FastAPI, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, Response
from pydantic import BaseModel, Field

from scanner import scan_voice_ecosystem

VOICEBOX_URL = os.environ.get("VOICEBOX_URL", "http://127.0.0.1:17493").rstrip("/")
LISTEN_HOST = os.environ.get("LOVEBOT_TTS_HOST", "0.0.0.0")
LISTEN_PORT = int(os.environ.get("LOVEBOT_TTS_PORT", "17860"))
PREVIEW_CACHE_DIR = Path(__file__).parent / ".preview_cache"
PREVIEW_CACHE_DIR.mkdir(parents=True, exist_ok=True)

SUPPORTED_VOICEBOX_LANGS = {
    "zh", "en", "ja", "ko", "de", "fr", "ru", "pt", "es", "it",
    "he", "ar", "da", "el", "fi", "hi", "ms", "nl", "no", "pl",
    "sv", "sw", "tr",
}


class TtsSynthesizeRequest(BaseModel):
    text: str = Field(..., min_length=1, max_length=10000)
    voiceId: str = Field(..., min_length=1)
    language: Optional[str] = "en-US"
    format: Optional[str] = "wav"  # "wav" or "pcm"
    targetSampleRate: Optional[int] = 0  # 0 keeps model native (24000Hz); e.g. 16000 for ESP32-S3
    normalize: Optional[bool] = True


app = FastAPI(title="LoveBot Voice Studio TTS Gateway", version="1.0.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)

_registry_cache: Dict[str, Any] = {}
_voices_by_id: Dict[str, Dict[str, Any]] = {}
_profile_resolution_cache: Dict[str, str] = {}


def _refresh_registry() -> Dict[str, Any]:
    global _registry_cache, _voices_by_id
    doc = scan_voice_ecosystem()
    _registry_cache = doc
    _voices_by_id = {v["id"]: v for v in doc.get("voices", [])}
    return doc


def _normalize_lang_code(language_tag: Optional[str]) -> str:
    if not language_tag:
        return "en"
    base = re.split(r"[-_]", language_tag.strip().lower())[0]
    return base if base in SUPPORTED_VOICEBOX_LANGS else "en"


def _resample_wav_bytes(
    wav_bytes: bytes,
    target_sample_rate: int = 0,
    output_format: str = "wav",
) -> tuple[bytes, int, int, int]:
    """Reads RIFF WAV bytes, optionally resamples mono 16-bit PCM, returns (bytes, sr, ch, bits)."""
    with wave.open(io.BytesIO(wav_bytes), "rb") as w:
        channels = w.getnchannels()
        sampwidth = w.getsampwidth()
        sample_rate = w.getframerate()
        frames = w.readframes(w.getnframes())

    if sampwidth != 2:
        # Return original bytes if non-16-bit
        if output_format == "pcm":
            return frames, sample_rate, channels, sampwidth * 8
        return wav_bytes, sample_rate, channels, sampwidth * 8

    samples = np.frombuffer(frames, dtype=np.int16)
    if channels > 1:
        samples = samples.reshape(-1, channels).mean(axis=1).astype(np.int16)
        channels = 1

    if target_sample_rate and target_sample_rate > 0 and target_sample_rate != sample_rate and len(samples) > 1:
        duration = len(samples) / float(sample_rate)
        new_len = max(1, int(round(duration * target_sample_rate)))
        old_idx = np.linspace(0, len(samples) - 1, num=len(samples), dtype=np.float64)
        new_idx = np.linspace(0, len(samples) - 1, num=new_len, dtype=np.float64)
        resampled = np.interp(new_idx, old_idx, samples.astype(np.float64))
        samples = np.clip(np.rint(resampled), -32768, 32767).astype(np.int16)
        sample_rate = target_sample_rate

    pcm_bytes = samples.tobytes()
    if output_format == "pcm":
        return pcm_bytes, sample_rate, 1, 16

    out_buf = io.BytesIO()
    with wave.open(out_buf, "wb") as out_w:
        out_w.setnchannels(1)
        out_w.setsampwidth(2)
        out_w.setframerate(sample_rate)
        out_w.writeframes(pcm_bytes)
    return out_buf.getvalue(), sample_rate, 1, 16


async def _resolve_voicebox_profile_id(client: httpx.AsyncClient, entry: Dict[str, Any]) -> str:
    voice_id = entry["id"]
    if entry.get("voiceboxProfileId"):
        return str(entry["voiceboxProfileId"])
    if voice_id in _profile_resolution_cache:
        return _profile_resolution_cache[voice_id]

    engine = entry.get("engine", "")
    preset_id = entry.get("presetVoiceId", "")

    # Check live Voicebox profiles for matching engine + preset_voice_id
    resp = await client.get(f"{VOICEBOX_URL}/profiles", timeout=10.0)
    resp.raise_for_status()
    profiles = resp.json()
    for p in profiles:
        if p.get("preset_engine") == engine and p.get("preset_voice_id") == preset_id:
            _profile_resolution_cache[voice_id] = p["id"]
            return p["id"]

    # Create a clean preset profile in Voicebox for this downloaded model speaker
    create_payload = {
        "name": entry["name"][:95],
        "description": entry.get("description") or f"Auto-registered LoveBot voice ({engine}:{preset_id})",
        "language": _normalize_lang_code(entry.get("languageTag")),
        "voice_type": "preset",
        "preset_engine": engine,
        "preset_voice_id": preset_id,
        "default_engine": engine,
    }
    created_resp = await client.post(f"{VOICEBOX_URL}/profiles", json=create_payload, timeout=15.0)
    created_resp.raise_for_status()
    profile_id = created_resp.json()["id"]
    _profile_resolution_cache[voice_id] = profile_id
    entry["voiceboxProfileId"] = profile_id
    return profile_id


async def _synthesize_via_voicebox(
    entry: Dict[str, Any],
    text: str,
    language_tag: Optional[str],
    normalize: bool = True,
) -> bytes:
    async with httpx.AsyncClient(timeout=httpx.Timeout(120.0, connect=5.0)) as client:
        try:
            profile_id = await _resolve_voicebox_profile_id(client, entry)
        except httpx.RequestError as exc:
            raise HTTPException(
                status_code=503,
                detail=f"Voicebox local inference server ({VOICEBOX_URL}) is unreachable. Start Voicebox on your PC. ({exc})",
            ) from exc

        payload: Dict[str, Any] = {
            "profile_id": profile_id,
            "text": text,
            "language": _normalize_lang_code(language_tag),
            "engine": entry["engine"],
            "normalize": normalize,
            "require_downloaded": True,
        }
        if entry.get("modelSize"):
            payload["model_size"] = entry["modelSize"]

        try:
            resp = await client.post(f"{VOICEBOX_URL}/generate/stream", json=payload)
        except httpx.RequestError as exc:
            raise HTTPException(
                status_code=503,
                detail=f"Voicebox inference request failed ({exc}). Ensure Voicebox is running.",
            ) from exc

        if resp.status_code >= 400:
            raise HTTPException(
                status_code=resp.status_code,
                detail=f"TTS synthesis failed ({resp.status_code}): {resp.text[:300]}",
            )
        wav_bytes = resp.content
        if not wav_bytes.startswith(b"RIFF"):
            raise HTTPException(status_code=502, detail="Inference backend returned invalid WAV audio.")
        return wav_bytes


@app.on_event("startup")
def on_startup() -> None:
    _refresh_registry()


@app.get("/")
def root() -> Dict[str, Any]:
    if not _registry_cache:
        _refresh_registry()
    return {
        "service": "LoveBot Voice Studio TTS Gateway",
        "status": "ok",
        "summary": _registry_cache.get("summary", {}),
    }


@app.get("/health")
async def health() -> Dict[str, Any]:
    if not _registry_cache:
        _refresh_registry()
    vb_ok = False
    vb_models: list[str] = []
    vb_error: Optional[str] = None
    try:
        async with httpx.AsyncClient(timeout=3.0) as client:
            h = await client.get(f"{VOICEBOX_URL}/health")
            vb_ok = h.status_code == 200
            if vb_ok:
                m = await client.get(f"{VOICEBOX_URL}/models/status")
                if m.status_code == 200:
                    vb_models = [
                        item["model_name"]
                        for item in m.json().get("models", [])
                        if item.get("downloaded")
                    ]
    except Exception as exc:
        vb_error = str(exc)

    return {
        "ok": True,
        "voiceboxConnected": vb_ok,
        "voiceboxUrl": VOICEBOX_URL,
        "voiceboxError": vb_error,
        "downloadedModels": vb_models,
        "detectedModels": _registry_cache.get("detectedModels", []),
        "summary": _registry_cache.get("summary", {}),
    }


@app.get("/voices")
def list_voices(rescan: bool = Query(default=False)) -> Dict[str, Any]:
    if rescan or not _registry_cache:
        return _refresh_registry()
    return _registry_cache


@app.post("/voices/rescan")
def rescan_voices() -> Dict[str, Any]:
    return _refresh_registry()


@app.get("/voices/{voice_id}/preview")
async def preview_voice(voice_id: str) -> Response:
    if not _registry_cache:
        _refresh_registry()
    entry = _voices_by_id.get(voice_id)
    if not entry:
        raise HTTPException(status_code=404, detail=f"Voice '{voice_id}' not found in registry.")

    sample_path_str = entry.get("sampleFileLocation")
    if sample_path_str:
        sample_path = Path(sample_path_str)
        if sample_path.exists():
            return Response(content=sample_path.read_bytes(), media_type="audio/wav")

    if not entry.get("canSynthesize"):
        raise HTTPException(status_code=404, detail=f"No audio sample file found for '{voice_id}'.")

    cached_preview = PREVIEW_CACHE_DIR / f"{voice_id}.wav"
    if cached_preview.exists():
        return Response(content=cached_preview.read_bytes(), media_type="audio/wav")

    sample_text = f"Hello! I am {entry['name']}, ready to speak as your LoveBot companion."
    wav_bytes = await _synthesize_via_voicebox(
        entry=entry,
        text=sample_text,
        language_tag=entry.get("languageTag"),
        normalize=True,
    )
    cached_preview.write_bytes(wav_bytes)
    return Response(content=wav_bytes, media_type="audio/wav")


@app.post("/tts")
async def synthesize_speech(req: TtsSynthesizeRequest) -> Response:
    if not _registry_cache:
        _refresh_registry()

    entry = _voices_by_id.get(req.voiceId)
    if not entry:
        return JSONResponse(
            status_code=404,
            content={
                "error": "voice_not_found",
                "detail": f"Voice '{req.voiceId}' was not found in the scanned registry.",
            },
        )

    if not entry.get("canSynthesize"):
        paired = entry.get("pairedModelVoiceId")
        hint = f" Use paired model voice '{paired}' for live synthesis." if paired else ""
        return JSONResponse(
            status_code=422,
            content={
                "error": "audio_sample_only",
                "detail": (
                    f"'{entry['name']}' is an audio sample only ({entry['format']}) without a local TTS model."
                    f"{hint}"
                ),
            },
        )

    out_fmt = (req.format or "wav").strip().lower()
    if out_fmt not in ("wav", "pcm"):
        raise HTTPException(status_code=400, detail="Unsupported format. Use 'wav' or 'pcm'.")

    raw_wav = await _synthesize_via_voicebox(
        entry=entry,
        text=req.text.strip(),
        language_tag=req.language or entry.get("languageTag"),
        normalize=bool(req.normalize),
    )

    audio_bytes, sr, ch, bits = _resample_wav_bytes(
        raw_wav,
        target_sample_rate=int(req.targetSampleRate or 0),
        output_format=out_fmt,
    )
    media_type = "audio/pcm" if out_fmt == "pcm" else "audio/wav"
    return Response(
        content=audio_bytes,
        media_type=media_type,
        headers={
            "X-Voice-Id": entry["id"],
            "X-Voice-Name": entry["name"],
            "X-Engine": entry["engine"],
            "X-Audio-Sample-Rate": str(sr),
            "X-Audio-Channels": str(ch),
            "X-Audio-Bits-Per-Sample": str(bits),
        },
    )


if __name__ == "__main__":
    uvicorn.run(app, host=LISTEN_HOST, port=LISTEN_PORT)
