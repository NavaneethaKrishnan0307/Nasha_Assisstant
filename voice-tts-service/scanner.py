"""Read-only scanner for D:\\VoiceboxModels\\voice_box, HuggingFace TTS caches, and LoveBotVoices.

Never renames, deletes, or modifies any original files.
Detects audio samples vs. actual neural TTS model weights and produces a unified voice registry.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import sqlite3
import wave
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional


DEFAULT_SAMPLES_DIR = Path(os.environ.get("VOICEBOX_SAMPLES_DIR", r"D:\VoiceboxModels\voice_box"))
DEFAULT_HF_HUB_DIR = Path(os.environ.get("HF_HUB_DIR", r"D:\VoiceboxModels\huggingface\hub"))
DEFAULT_LOVEBOT_VOICES_DIR = Path(os.environ.get("LOVEBOT_VOICES_DIR", r"D:\LoveBotVoices"))
DEFAULT_VOICEBOX_DB = Path(
    os.environ.get(
        "VOICEBOX_DB_PATH",
        os.path.join(os.environ.get("APPDATA", ""), "sh.voicebox.app", "voicebox.db"),
    )
)

TTS_MODEL_EXTENSIONS = {".onnx", ".pth", ".pt", ".safetensors", ".bin", ".ckpt"}
AUDIO_SAMPLE_EXTENSIONS = {".wav", ".mp3", ".flac", ".ogg", ".m4a"}
CONFIG_EXTENSIONS = {".json", ".yaml", ".yml", ".txt"}

# Known Kokoro-82M speaker metadata (from Kokoro v1.0 voice pack naming convention:
# first letter: a=American, b=British; second letter: f=female, m=male)
KOKORO_DISPLAY_OVERRIDES: Dict[str, Dict[str, str]] = {
    "af_heart": {"name": "Nasha Female (Heart)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "af_jessica": {"name": "Jessica (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "af_bella": {"name": "Bella (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "af_nicole": {"name": "Nicole (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "af_nova": {"name": "Nova (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "af_sarah": {"name": "Sarah (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "af_sky": {"name": "Sky (Kokoro)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "am_adam": {"name": "Adam (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "am_eric": {"name": "Eric (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "am_liam": {"name": "Liam (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "am_michael": {"name": "Michael (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "am_puck": {"name": "Puck (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "am_santa": {"name": "Santa (Kokoro)", "gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "bf_alice": {"name": "Alice (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB"},
    "bf_emma": {"name": "Emma (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB"},
    "bf_isabella": {"name": "Isabella (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB"},
    "bf_lily": {"name": "Lily (Kokoro UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB"},
    "bm_daniel": {"name": "Daniel (Kokoro UK)", "gender": "male", "language": "English (UK)", "languageTag": "en-GB"},
    "bm_george": {"name": "LoveBot - JARVIS AI", "gender": "male", "language": "English (UK)", "languageTag": "en-GB"},
    "bm_lewis": {"name": "Lewis (Kokoro UK)", "gender": "male", "language": "English (UK)", "languageTag": "en-GB"},
}

QWEN_SPEAKER_METADATA: Dict[str, Dict[str, str]] = {
    "aiden": {"gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "ryan": {"gender": "male", "language": "English (US)", "languageTag": "en-US"},
    "serena": {"gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "vivian": {"gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "ono_anna": {"gender": "female", "language": "Japanese / English", "languageTag": "en-US"},
    "sohee": {"gender": "female", "language": "Korean / English", "languageTag": "en-US"},
    "eric": {"gender": "male", "language": "Chinese / English", "languageTag": "zh-CN"},
    "dylan": {"gender": "male", "language": "Chinese / English", "languageTag": "zh-CN"},
    "uncle_fu": {"gender": "male", "language": "Chinese / English", "languageTag": "zh-CN"},
}

KNOWN_SAMPLE_METADATA: Dict[str, Dict[str, str]] = {
    "16speakers-english-en-medium-sp0.wav": {"name": "16 Speakers (Multi)", "gender": "multi", "language": "English", "languageTag": "en"},
    "alba-english-gb-medium.wav": {"name": "Alba (UK)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB"},
    "annonceur-counter-strike-source-english-en.wav": {"name": "Annonceur CS:S", "gender": "male", "language": "English", "languageTag": "en"},
    "cori-english-gb-high.wav": {"name": "Cori (UK High)", "gender": "female", "language": "English (UK)", "languageTag": "en-GB"},
    "elisa-english-us-medium.wav": {"name": "Elisa (US)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "hfc-female-english-us-medium.wav": {"name": "HFC Female (US)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "itsrealfortune-english-en-multi-high-sp0.wav": {"name": "ItsRealFortune (Multi)", "gender": "unknown", "language": "English", "languageTag": "en"},
    "jarvis.wav": {"name": "JARVIS Sample", "gender": "male", "language": "English (UK)", "languageTag": "en-GB"},
    "jessica.wav": {"name": "Jessica Sample", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "librivox-au-english-au-medium-10-voice-sp0.wav": {"name": "LibriVox AU (10-Voice)", "gender": "unknown", "language": "English (AU)", "languageTag": "en-AU"},
    "librivox-au-english-au-medium-10-voice-sp0 (1).wav": {"name": "LibriVox AU (Duplicate)", "gender": "unknown", "language": "English (AU)", "languageTag": "en-AU"},
    "ljspeech-english-us-high.wav": {"name": "LJSpeech (US High)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "mei-english-us-high.wav": {"name": "Mei (US High)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
    "oe-custom-english-au-medium.wav": {"name": "OE Custom (AU)", "gender": "unknown", "language": "English (AU)", "languageTag": "en-AU"},
    "yua-english-us-medium.wav": {"name": "Yua (US)", "gender": "female", "language": "English (US)", "languageTag": "en-US"},
}


@dataclass
class VoiceEntry:
    id: str
    name: str
    gender: str
    language: str
    languageTag: str
    format: str
    kind: str  # "tts_model_voice" | "audio_sample_only"
    engine: str  # "kokoro" | "qwen_custom_voice" | "sample_only"
    canSynthesize: bool
    fileLocation: str
    sampleFileLocation: Optional[str] = None
    previewAssetPath: Optional[str] = None
    sampleRateHz: int = 0
    channels: int = 0
    bitsPerSample: int = 0
    durationSeconds: float = 0.0
    fileSizeBytes: int = 0
    voiceboxProfileId: Optional[str] = None
    presetVoiceId: Optional[str] = None
    modelSize: Optional[str] = None
    description: str = ""
    notes: str = ""
    isDuplicate: bool = False
    pairedModelVoiceId: Optional[str] = None


@dataclass
class DiscoveredArtifact:
    path: str
    artifactType: str  # "audio_sample" | "tts_model" | "speaker_embedding" | "config"
    format: str
    sizeBytes: int


def _slugify(value: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", value.lower()).strip("_")


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _read_wav_info(path: Path) -> Dict[str, Any]:
    try:
        with wave.open(str(path), "rb") as w:
            params = w.getparams()
            sr = int(params.framerate)
            dur = round(params.nframes / float(sr), 2) if sr > 0 else 0.0
            return {
                "sampleRateHz": sr,
                "channels": int(params.nchannels),
                "bitsPerSample": int(params.sampwidth) * 8,
                "durationSeconds": dur,
            }
    except Exception:
        return {"sampleRateHz": 0, "channels": 0, "bitsPerSample": 0, "durationSeconds": 0.0}


def _infer_sample_metadata(filename: str) -> Dict[str, str]:
    key = filename.lower()
    if key in KNOWN_SAMPLE_METADATA:
        return KNOWN_SAMPLE_METADATA[key]

    stem = Path(filename).stem
    lower = stem.lower()
    gender = "unknown"
    if "female" in lower or "girl" in lower or "woman" in lower:
        gender = "female"
    elif "male" in lower or "man" in lower or "boy" in lower:
        gender = "male"
    elif "multi" in lower or "speakers" in lower:
        gender = "multi"

    if "english-gb" in lower or "-gb-" in lower:
        language, tag = "English (UK)", "en-GB"
    elif "english-au" in lower or "-au-" in lower:
        language, tag = "English (AU)", "en-AU"
    elif "english-us" in lower or "-us-" in lower:
        language, tag = "English (US)", "en-US"
    elif "english" in lower:
        language, tag = "English", "en"
    else:
        language, tag = "Unknown", "en-US"

    clean_name = re.sub(r"[-_]+", " ", stem).strip().title()
    return {"name": clean_name, "gender": gender, "language": language, "languageTag": tag}


def _load_voicebox_db_profiles(db_path: Path) -> List[Dict[str, Any]]:
    if not db_path.exists():
        return []
    try:
        conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
        rows = conn.execute(
            "SELECT id, name, description, language, voice_type, preset_engine, preset_voice_id, default_engine, effects_chain FROM profiles"
        ).fetchall()
        conn.close()
        results = []
        for r in rows:
            results.append(
                {
                    "id": r[0],
                    "name": r[1],
                    "description": r[2] or "",
                    "language": r[3] or "en",
                    "voice_type": r[4] or "preset",
                    "preset_engine": r[5] or r[7] or "",
                    "preset_voice_id": r[6] or "",
                    "effects_chain": r[8],
                }
            )
        return results
    except Exception:
        return []


def _find_latest_snapshot(model_dir: Path) -> Optional[Path]:
    snaps = model_dir / "snapshots"
    if not snaps.exists():
        return None
    dirs = [d for d in snaps.iterdir() if d.is_dir()]
    if not dirs:
        return None
    dirs.sort(key=lambda d: d.stat().st_mtime, reverse=True)
    return dirs[0]


def scan_voice_ecosystem(
    samples_dir: Path = DEFAULT_SAMPLES_DIR,
    hf_hub_dir: Path = DEFAULT_HF_HUB_DIR,
    lovebot_voices_dir: Path = DEFAULT_LOVEBOT_VOICES_DIR,
    voicebox_db_path: Path = DEFAULT_VOICEBOX_DB,
    copy_preview_assets_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    """Scans voice_box samples, HuggingFace TTS models, and LoveBotVoices read-only."""

    voices: List[VoiceEntry] = []
    artifacts: List[DiscoveredArtifact] = []
    detected_models: List[Dict[str, Any]] = []
    scanned_dirs: List[str] = []

    db_profiles = _load_voicebox_db_profiles(voicebox_db_path)

    # 1. Scan D:\VoiceboxModels\voice_box (and subfolders)
    sample_by_stem: Dict[str, Path] = {}
    sample_wav_info: Dict[str, Dict[str, Any]] = {}
    seen_hashes: Dict[str, str] = {}

    if samples_dir.exists():
        scanned_dirs.append(str(samples_dir))
        for p in sorted(samples_dir.rglob("*")):
            if not p.is_file():
                continue
            ext = p.suffix.lower()
            size = p.stat().st_size
            if ext in AUDIO_SAMPLE_EXTENSIONS:
                artifacts.append(
                    DiscoveredArtifact(
                        path=str(p),
                        artifactType="audio_sample",
                        format=f"Audio ({ext.lstrip('.').upper()})",
                        sizeBytes=size,
                    )
                )
                wav_meta = _read_wav_info(p) if ext == ".wav" else {}
                sample_wav_info[str(p)] = wav_meta
                sample_by_stem[p.stem.lower()] = p
            elif ext in TTS_MODEL_EXTENSIONS:
                artifacts.append(
                    DiscoveredArtifact(
                        path=str(p),
                        artifactType="tts_model",
                        format=ext.lstrip(".").upper(),
                        sizeBytes=size,
                    )
                )
            elif ext in CONFIG_EXTENSIONS:
                artifacts.append(
                    DiscoveredArtifact(
                        path=str(p),
                        artifactType="config",
                        format=ext.lstrip(".").upper(),
                        sizeBytes=size,
                    )
                )

    # 2. Scan HuggingFace hub for actual downloaded TTS models
    kokoro_snap = _find_latest_snapshot(hf_hub_dir / "models--hexgrad--Kokoro-82M")
    kokoro_weights = (kokoro_snap / "kokoro-v1_0.pth") if kokoro_snap else None
    kokoro_voices_dir = (kokoro_snap / "voices") if kokoro_snap else None
    kokoro_ready = bool(kokoro_weights and kokoro_weights.exists() and kokoro_voices_dir and kokoro_voices_dir.exists())

    if kokoro_ready and kokoro_snap is not None:
        scanned_dirs.append(str(kokoro_snap))
        detected_models.append(
            {
                "id": "kokoro-82m",
                "name": "Kokoro 82M",
                "engine": "kokoro",
                "format": "PyTorch (.pth + .pt)",
                "location": str(kokoro_weights),
                "ready": True,
            }
        )
        artifacts.append(
            DiscoveredArtifact(
                path=str(kokoro_weights),
                artifactType="tts_model",
                format="PyTorch (.pth)",
                sizeBytes=kokoro_weights.stat().st_size,
            )
        )

        # Map existing Voicebox DB Kokoro profiles by preset_voice_id
        kokoro_db_by_preset: Dict[str, Dict[str, Any]] = {}
        for prof in db_profiles:
            if prof["preset_engine"] == "kokoro" and prof["preset_voice_id"]:
                # Prefer LoveBot / Nasha named profiles over probe profiles
                pid = prof["preset_voice_id"]
                if pid not in kokoro_db_by_preset or "lovebot" in prof["name"].lower() or "nasha" in prof["name"].lower():
                    kokoro_db_by_preset[pid] = prof

        for pt_file in sorted(kokoro_voices_dir.glob("*.pt")):
            speaker_id = pt_file.stem
            artifacts.append(
                DiscoveredArtifact(
                    path=str(pt_file),
                    artifactType="speaker_embedding",
                    format="PyTorch Speaker Embedding (.pt)",
                    sizeBytes=pt_file.stat().st_size,
                )
            )
            meta = KOKORO_DISPLAY_OVERRIDES.get(speaker_id)
            if not meta:
                prefix = speaker_id[:2]
                gender = "female" if len(prefix) == 2 and prefix[1] == "f" else ("male" if len(prefix) == 2 and prefix[1] == "m" else "unknown")
                lang, tag = ("English (UK)", "en-GB") if prefix.startswith("b") else ("English (US)", "en-US")
                short_name = speaker_id.split("_", 1)[-1].replace("_", " ").title()
                meta = {"name": f"{short_name} (Kokoro)", "gender": gender, "language": lang, "languageTag": tag}

            db_prof = kokoro_db_by_preset.get(speaker_id)
            paired_sample: Optional[Path] = None
            preview_asset: Optional[str] = None
            if speaker_id == "bm_george" and "jarvis" in sample_by_stem:
                paired_sample = sample_by_stem["jarvis"]
                preview_asset = f"voice_samples/voice_box/{paired_sample.name}"
            elif speaker_id == "af_jessica" and "jessica" in sample_by_stem:
                paired_sample = sample_by_stem["jessica"]
                preview_asset = f"voice_samples/voice_box/{paired_sample.name}"
            elif speaker_id == "bm_george":
                lb_jarvis = lovebot_voices_dir / "10_JARVIS_AI_Assistant" / "10_JARVIS_AI_Assistant_sample.wav"
                if lb_jarvis.exists():
                    paired_sample = lb_jarvis
                    preview_asset = f"voice_samples/lovebot/{lb_jarvis.name}"

            wav_meta = _read_wav_info(paired_sample) if paired_sample else {"sampleRateHz": 24000, "channels": 1, "bitsPerSample": 16, "durationSeconds": 0.0}
            voice_id = "kokoro_bm_george_jarvis" if speaker_id == "bm_george" else f"kokoro_{speaker_id}"
            voices.append(
                VoiceEntry(
                    id=voice_id,
                    name=meta["name"],
                    gender=meta["gender"],
                    language=meta["language"],
                    languageTag=meta["languageTag"],
                    format="PyTorch (.pth + .pt)",
                    kind="tts_model_voice",
                    engine="kokoro",
                    canSynthesize=True,
                    fileLocation=str(pt_file),
                    sampleFileLocation=str(paired_sample) if paired_sample else None,
                    previewAssetPath=preview_asset,
                    sampleRateHz=wav_meta["sampleRateHz"],
                    channels=wav_meta["channels"],
                    bitsPerSample=wav_meta["bitsPerSample"],
                    durationSeconds=wav_meta["durationSeconds"],
                    fileSizeBytes=pt_file.stat().st_size,
                    voiceboxProfileId=db_prof["id"] if db_prof else None,
                    presetVoiceId=speaker_id,
                    modelSize=None,
                    description=db_prof["description"] if db_prof and db_prof["description"] else f"Kokoro 82M neural speaker ({speaker_id})",
                    notes="Fast offline neural TTS model ready",
                )
            )

    # 3. Scan Qwen3-TTS-12Hz-0.6B-CustomVoice
    qwen_snap = _find_latest_snapshot(hf_hub_dir / "models--Qwen--Qwen3-TTS-12Hz-0.6B-CustomVoice")
    qwen_weights = (qwen_snap / "model.safetensors") if qwen_snap else None
    qwen_config = (qwen_snap / "config.json") if qwen_snap else None
    qwen_ready = bool(qwen_weights and qwen_weights.exists() and qwen_config and qwen_config.exists())

    if qwen_ready and qwen_snap is not None:
        scanned_dirs.append(str(qwen_snap))
        detected_models.append(
            {
                "id": "qwen-custom-voice-0.6b",
                "name": "Qwen3-TTS 0.6B CustomVoice",
                "engine": "qwen_custom_voice",
                "format": "Safetensors (.safetensors)",
                "location": str(qwen_weights),
                "ready": True,
            }
        )
        artifacts.append(
            DiscoveredArtifact(
                path=str(qwen_weights),
                artifactType="tts_model",
                format="Safetensors (.safetensors)",
                sizeBytes=qwen_weights.stat().st_size,
            )
        )

        # Load LoveBotVoices manifest if present to enrich persona profiles + preview WAVs
        manifest_path = lovebot_voices_dir / "lovebot_voices_manifest.json"
        if manifest_path.exists():
            scanned_dirs.append(str(lovebot_voices_dir))
            try:
                manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
                for p in manifest.get("profiles", []):
                    if p.get("engine") != "qwen_custom_voice":
                        continue
                    vname = p.get("voice_name", "LoveBot Voice")
                    preset = p.get("preset_voice_id", "")
                    sp_meta = QWEN_SPEAKER_METADATA.get(preset.lower(), {"gender": "unknown", "language": "English (US)", "languageTag": "en-US"})
                    # Find sample wav in LoveBotVoices folder
                    sample_wav: Optional[Path] = None
                    preview_asset: Optional[str] = None
                    for candidate in lovebot_voices_dir.rglob("*_sample.wav"):
                        slug_dir = candidate.parent.name.lower()
                        if _slugify(vname).replace("lovebot_", "") in slug_dir:
                            sample_wav = candidate
                            preview_asset = f"voice_samples/lovebot/{candidate.name}"
                            break
                    wav_meta = _read_wav_info(sample_wav) if sample_wav else {"sampleRateHz": 24000, "channels": 1, "bitsPerSample": 16, "durationSeconds": 0.0}
                    voices.append(
                        VoiceEntry(
                            id=f"qwen_{_slugify(vname)}",
                            name=vname,
                            gender=sp_meta["gender"],
                            language="English (US)",
                            languageTag="en-US",
                            format="Safetensors (Qwen3-TTS 0.6B)",
                            kind="tts_model_voice",
                            engine="qwen_custom_voice",
                            canSynthesize=True,
                            fileLocation=str(qwen_weights),
                            sampleFileLocation=str(sample_wav) if sample_wav else None,
                            previewAssetPath=preview_asset,
                            sampleRateHz=wav_meta["sampleRateHz"],
                            channels=wav_meta["channels"],
                            bitsPerSample=wav_meta["bitsPerSample"],
                            durationSeconds=wav_meta["durationSeconds"],
                            fileSizeBytes=qwen_weights.stat().st_size,
                            voiceboxProfileId=p.get("voicebox_profile_id"),
                            presetVoiceId=preset,
                            modelSize=p.get("model_size", "0.6B"),
                            description=p.get("description", ""),
                            notes="Qwen3-TTS 0.6B CustomVoice neural speaker ready",
                        )
                    )
            except Exception:
                pass

    # 4. Add all scanned audio samples from D:\VoiceboxModels\voice_box explicitly
    paired_map = {
        "jarvis.wav": "kokoro_bm_george_jarvis",
        "jessica.wav": "kokoro_af_jessica",
    }

    if samples_dir.exists():
        for p in sorted(samples_dir.rglob("*")):
            if not p.is_file() or p.suffix.lower() not in AUDIO_SAMPLE_EXTENSIONS:
                continue
            digest = _sha256_file(p)
            is_dup = digest in seen_hashes
            if not is_dup:
                seen_hashes[digest] = p.name

            info = _infer_sample_metadata(p.name)
            wav_meta = sample_wav_info.get(str(p), {"sampleRateHz": 0, "channels": 0, "bitsPerSample": 0, "durationSeconds": 0.0})
            paired_voice_id = paired_map.get(p.name.lower())

            # Note: jarvis.wav and jessica.wav are also usable via their paired Kokoro model voices,
            # while we still catalog every file in D:\VoiceboxModels\voice_box honestly as audio_sample_only.
            preview_name = p.name
            if is_dup:
                # Point preview asset to the primary non-duplicate asset copy
                preview_name = seen_hashes[digest]

            voices.append(
                VoiceEntry(
                    id=f"sample_{_slugify(p.stem)}",
                    name=info["name"],
                    gender=info["gender"],
                    language=info["language"],
                    languageTag=info["languageTag"],
                    format=f"WAV ({wav_meta['bitsPerSample'] or 16}-bit PCM)",
                    kind="audio_sample_only",
                    engine="sample_only",
                    canSynthesize=False,
                    fileLocation=str(p),
                    sampleFileLocation=str(p),
                    previewAssetPath=f"voice_samples/voice_box/{preview_name}",
                    sampleRateHz=wav_meta["sampleRateHz"],
                    channels=wav_meta["channels"],
                    bitsPerSample=wav_meta["bitsPerSample"],
                    durationSeconds=wav_meta["durationSeconds"],
                    fileSizeBytes=p.stat().st_size,
                    description=f"Scanned WAV sample in voice_box ({wav_meta['durationSeconds']}s @ {wav_meta['sampleRateHz']}Hz)",
                    notes=(
                        f"Paired with synthesizable Kokoro model ({paired_voice_id})"
                        if paired_voice_id
                        else "Audio sample only (.wav) — preview supported; no local TTS model weights found in voice_box"
                    ),
                    isDuplicate=is_dup,
                    pairedModelVoiceId=paired_voice_id,
                )
            )

    # Optionally copy unmodified read-only preview assets into Android assets/voice_samples/
    if copy_preview_assets_dir is not None:
        vb_dest = copy_preview_assets_dir / "voice_box"
        lb_dest = copy_preview_assets_dir / "lovebot"
        vb_dest.mkdir(parents=True, exist_ok=True)
        lb_dest.mkdir(parents=True, exist_ok=True)
        copied_hashes: set[str] = set()
        if samples_dir.exists():
            for p in sorted(samples_dir.rglob("*.wav")):
                h = _sha256_file(p)
                if h in copied_hashes:
                    continue
                copied_hashes.add(h)
                target = vb_dest / p.name
                if not target.exists() or target.stat().st_size != p.stat().st_size:
                    target.write_bytes(p.read_bytes())
        if lovebot_voices_dir.exists():
            for p in sorted(lovebot_voices_dir.rglob("*_sample.wav")):
                target = lb_dest / p.name
                if not target.exists() or target.stat().st_size != p.stat().st_size:
                    target.write_bytes(p.read_bytes())

    synthesizable_count = sum(1 for v in voices if v.canSynthesize)
    sample_only_count = sum(1 for v in voices if not v.canSynthesize)

    return {
        "version": "1.0",
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "scannedDirectories": scanned_dirs,
        "detectedModels": detected_models,
        "summary": {
            "totalVoices": len(voices),
            "synthesizableVoices": synthesizable_count,
            "audioSamplesOnly": sample_only_count,
        },
        "voices": [asdict(v) for v in voices],
        "artifacts": [asdict(a) for a in artifacts],
    }


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="Scan D:\\VoiceboxModels and export voice_registry.json")
    parser.add_argument("--out", type=Path, default=Path(__file__).parent / "voice_registry.json")
    parser.add_argument("--assets-dir", type=Path, default=None, help="Optional Android assets/voice_samples directory")
    args = parser.parse_args()

    doc = scan_voice_ecosystem(copy_preview_assets_dir=args.assets_dir)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(doc, indent=2), encoding="utf-8")
    print(
        f"Scanned {doc['summary']['totalVoices']} entries "
        f"({doc['summary']['synthesizableVoices']} TTS model voices, "
        f"{doc['summary']['audioSamplesOnly']} audio-only samples) -> {args.out}"
    )
