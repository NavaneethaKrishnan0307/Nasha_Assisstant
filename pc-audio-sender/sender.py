"""LoveBot PC Audio Sender (Windows).

Captures the PC's own output audio (WASAPI loopback) and streams it over the
LAN to a LoveBot receiver using the exact protocol the Android transmitter
uses (see app/.../audio/AudioStreamProtocol.kt and WifiAudioStreamer.kt):

  HTTP control : POST /audio/stream/start | /stop , GET /audio/stream/status
  UDP audio    : 8888, "LBAU" packets, 28-byte header + PCM16 mono payload

Receivers:
  Mobile 2 test phone : http://<phone-ip>:8889  (UDP 8888)
  LoveBot ESP32-S3    : http://<esp32-ip>:80    (UDP 8888)

Because the PC plays Spotify/YouTube itself (desktop app or browser), the
Android per-app capture block does not apply.

Usage:
  py sender.py --host 192.168.1.42:8889     # Mobile 2 receiver
  py sender.py --host 192.168.1.50          # ESP32 (port 80)
  py sender.py --list-devices
"""
from __future__ import annotations

import argparse
import json
import math
import socket
import struct
import sys
import time
import urllib.error
import urllib.request
import zlib

MAGIC = b"LBAU"
VERSION = 1
CODEC_PCM_S16LE = 0
HEADER_SIZE = 28
FLAG_NON_SILENT = 0x01
FLAG_SYNC_MARKER = 0x02

DEFAULT_HTTP_PORT = 80
DEFAULT_UDP_PORT = 8888
DEFAULT_SAMPLE_RATE = 48000
CHUNK_MS = 20

SILENCE_THRESHOLD_DBFS = -78.0


def parse_host_port(host: str, default_port: int = DEFAULT_HTTP_PORT) -> tuple[str, int]:
    """Same rules as WifiAudioStreamer.parseHostAndPort (Kotlin)."""
    cleaned = host.strip().removeprefix("http://").removeprefix("https://").split("/")[0].strip()
    head, sep, tail = cleaned.rpartition(":")
    if sep and head and tail:
        try:
            port = int(tail)
        except ValueError:
            port = None
        if port is not None and 1 <= port <= 65535:
            return head.strip(), port
    return cleaned, default_port


def build_packet(
    sequence: int,
    timestamp_ms: int,
    sample_rate: int,
    channels: int,
    payload: bytes,
    silent: bool,
    sync_marker: bool = False,
) -> bytes:
    """Build one LBAU packet identical to AudioStreamProtocol.buildAudioPacket."""
    flags = 0
    if not silent:
        flags |= FLAG_NON_SILENT
    if sync_marker:
        flags |= FLAG_SYNC_MARKER
    header24 = struct.pack(
        "<4sBBBBIiihh",
        MAGIC,
        VERSION,
        flags,
        CODEC_PCM_S16LE,
        channels,
        sample_rate,
        sequence & 0xFFFFFFFF,
        timestamp_ms & 0xFFFFFFFF,
        len(payload),
        0,
    )
    assert len(header24) == 24
    crc = zlib.crc32(payload, zlib.crc32(header24)) & 0xFFFFFFFF
    return header24 + struct.pack("<I", crc) + payload


def is_silent_pcm(pcm: bytes) -> bool:
    """RMS silence test matching AudioStreamProtocol.analyzePcm16."""
    count = len(pcm) // 2
    if count <= 0:
        return True
    samples = struct.unpack(f"<{count}h", pcm[: count * 2])
    mean_sq = sum((s / 32768.0) ** 2 for s in samples) / count
    rms = math.sqrt(mean_sq)
    db = -120.0 if rms <= 1e-6 else 20.0 * math.log10(rms)
    return db <= SILENCE_THRESHOLD_DBFS


def float_mono_to_pcm16(samples) -> bytes:
    """Float samples in [-1, 1] (clipped) -> little-endian PCM16 bytes."""
    out = bytearray()
    for s in samples:
        v = float(s)
        if v > 1.0:
            v = 1.0
        elif v < -1.0:
            v = -1.0
        out += struct.pack("<h", int(round(v * 32767)))
    return bytes(out)


def http_json(method: str, url: str, payload: dict | None = None, timeout: float = 3.0) -> dict:
    data = None
    headers = {}
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        body = resp.read().decode("utf-8", errors="ignore").strip()
        return json.loads(body) if body.startswith("{") else {}


def send_start(host: str, http_port: int, udp_port: int, sample_rate: int, attempts: int = 15) -> int:
    """POST /audio/stream/start with retries; returns negotiated UDP port."""
    url = f"http://{host}:{http_port}/audio/stream/start"
    last_err: Exception | None = None
    for attempt in range(1, attempts + 1):
        try:
            resp = http_json(
                "POST",
                url,
                {
                    "sampleRate": sample_rate,
                    "channels": 1,
                    "bitsPerSample": 16,
                    "udpPort": udp_port,
                    "chunkMs": CHUNK_MS,
                },
            )
            negotiated = int(resp.get("udpPort", udp_port) or udp_port)
            print(f"Receiver ready: {url} -> UDP port {negotiated}")
            return negotiated
        except Exception as e:  # noqa: BLE001 - report and retry like the Android streamer
            last_err = e
            print(f"Waiting for receiver at {host}:{http_port} (attempt {attempt}/{attempts}): {e}")
            time.sleep(1.0)
    raise RuntimeError(f"Receiver unreachable at {url} after {attempts} attempts: {last_err}")


def parse_targets(hosts: list[str]) -> list[tuple[str, int]]:
    """Flatten repeated/comma-separated --host values into (host, port) pairs."""
    seen: set[tuple[str, int]] = set()
    targets: list[tuple[str, int]] = []
    for item in hosts:
        for part in str(item).split(","):
            part = part.strip()
            if not part:
                continue
            target = parse_host_port(part)
            if target[0] and target not in seen:
                seen.add(target)
                targets.append(target)
    return targets


def fetch_status(host: str, http_port: int) -> dict | None:
    try:
        return http_json("GET", f"http://{host}:{http_port}/audio/stream/status")
    except Exception:
        return None


def send_stop(host: str, http_port: int) -> None:
    try:
        http_json("POST", f"http://{host}:{http_port}/audio/stream/stop", {}, timeout=2.0)
    except Exception:
        pass


def list_devices() -> None:
    import soundcard as sc

    speakers = sc.all_speakers()
    default = sc.default_speaker()
    print("Playback devices (loopback capture source):")
    for spk in speakers:
        mark = "  <- DEFAULT" if default is not None and spk.name == default.name else ""
        print(f"  {spk.name}{mark}")
    if not speakers:
        print("  (none found)")


def capture_and_send(host_args: list[str] | str, sample_rate: int, device_substr: str | None, status_seconds: float) -> int:
    import soundcard as sc  # lazy: package tests import this module without audio deps

    if isinstance(host_args, str):
        host_args = [host_args]
    parsed_targets = parse_targets(host_args)
    if not parsed_targets:
        print("No valid --host target given.")
        return 2
    # (ip, http_port, udp_port, resolved_ip) per receiver; negotiated below.
    targets: list[list] = []
    for host, http_port in parsed_targets:
        udp_port = send_start(host, http_port, DEFAULT_UDP_PORT, sample_rate)
        targets.append([host, http_port, udp_port, socket.gethostbyname(host)])
    host, http_port = targets[0][0], targets[0][1]

    speaker = None
    if device_substr:
        for spk in sc.all_speakers():
            if device_substr.lower() in spk.name.lower():
                speaker = spk
                break
        if speaker is None:
            print(f"No playback device matching '{device_substr}'. Run --list-devices.")
            return 2
    else:
        speaker = sc.default_speaker()
    if speaker is None:
        print("No default playback device. Run --list-devices and pick one with --device.")
        return 2
    print(f"Capture source (loopback of): {speaker.name}")
    print("Receivers: " + ", ".join(f"{t[0]}:{t[1]}->UDP{t[2]}" for t in targets))

    loopback_mic = sc.get_microphone(id=str(speaker.name), include_loopback=True)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    packet_bytes = (sample_rate * 2 * CHUNK_MS) // 1000
    buffer = bytearray()
    sequence = 0
    packets_sent = 0
    start_mono = time.monotonic()
    last_status_print = 0.0

    print("Streaming PC audio -> receiver. Play Spotify/YouTube/local audio on this PC now.")
    print("Press Ctrl+C to stop.")
    try:
        with loopback_mic.recorder(samplerate=sample_rate) as rec:
            while True:
                frames = rec.record(numframes=max(1, sample_rate // 100))  # 10 ms blocks
                mono = frames.mean(axis=1) if getattr(frames, "ndim", 1) > 1 else frames
                buffer.extend(float_mono_to_pcm16(mono))
                while len(buffer) >= packet_bytes:
                    payload = bytes(buffer[:packet_bytes])
                    del buffer[:packet_bytes]
                    pkt = build_packet(
                        sequence=sequence,
                        timestamp_ms=int((time.monotonic() - start_mono) * 1000),
                        sample_rate=sample_rate,
                        channels=1,
                        payload=payload,
                        silent=is_silent_pcm(payload),
                        sync_marker=(sequence == 0),
                    )
                    for _t_host, _t_http, t_udp_port, t_ip in targets:
                        sock.sendto(pkt, (t_ip, t_udp_port))
                    sequence += 1
                    packets_sent += 1
                now = time.monotonic()
                if status_seconds > 0 and now - last_status_print >= status_seconds:
                    last_status_print = now
                    st = fetch_status(host, http_port)
                    if st:
                        print(
                            f"  sent={packets_sent} pkt | receiver: playing={st.get('playing')} "
                            f"receiving={st.get('receiving')} rx={st.get('packetsRx')} "
                            f"silent={st.get('packetsSilent', st.get('silentPackets', '?'))} "
                            f"buffer={st.get('bufferFillPct')}% underruns={st.get('underruns')}"
                        )
                    else:
                        print(f"  sent={packets_sent} pkt | receiver status: no response")
    except KeyboardInterrupt:
        print("\nStopping...")
    finally:
        for t_host, t_http_port, _t_udp, _t_ip in targets:
            send_stop(t_host, t_http_port)
        sock.close()
    print(f"Done. Sent {packets_sent} packets to {len(targets)} receiver(s).")
    return 0


def main(argv: list[str] | None = None) -> int:
    try:
        sys.stdout.reconfigure(line_buffering=True)
    except Exception:
        pass
    parser = argparse.ArgumentParser(description="Stream PC audio to LoveBot (Mobile 2 / ESP32) over LAN.")
    parser.add_argument("--host", action="append", help="Receiver host, e.g. 192.168.1.42:8889 (Mobile 2) or 192.168.1.50 (ESP32). Repeat the flag and/or comma-separate for multiple receivers.")
    parser.add_argument("--sample-rate", type=int, default=DEFAULT_SAMPLE_RATE, help="Capture/sample rate Hz (default 48000)")
    parser.add_argument("--device", help="Substring of the playback device name to capture (default: system default output)")
    parser.add_argument("--status-seconds", type=float, default=2.0, help="Receiver status print interval; 0 disables")
    parser.add_argument("--list-devices", action="store_true", help="List playback devices and exit")
    args = parser.parse_args(argv)

    if args.list_devices:
        list_devices()
        return 0
    if not args.host:
        parser.error("--host is required (or use --list-devices)")
    if not (8000 <= args.sample_rate <= 48000):
        parser.error("--sample-rate must be between 8000 and 48000")
    return capture_and_send(args.host, args.sample_rate, args.device, args.status_seconds)


if __name__ == "__main__":
    sys.exit(main())
