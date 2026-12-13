"""Unit tests for the LBAU packet builder / helpers.

Packet format must match Android AudioStreamProtocol.buildAudioPacket:
28-byte little-endian header, CRC32 over header[0:24] + payload at offset 24.
Run: py -m unittest test_sender -v   (no audio hardware needed)
"""
import struct
import unittest
import zlib

import sender


class TestPacketBuilder(unittest.TestCase):
    def test_header_flags_and_crc(self):
        payload = bytes(range(256)) * 4  # 1024 bytes
        pkt = sender.build_packet(
            sequence=42, timestamp_ms=1234, sample_rate=48000, channels=1,
            payload=payload, silent=False, sync_marker=True,
        )
        self.assertEqual(len(pkt), sender.HEADER_SIZE + len(payload))
        self.assertEqual(pkt[0:4], b"LBAU")
        version, flags, codec, channels = pkt[4], pkt[5], pkt[6], pkt[7]
        self.assertEqual(version, 1)
        self.assertEqual(flags, sender.FLAG_NON_SILENT | sender.FLAG_SYNC_MARKER)
        self.assertEqual(codec, 0)
        self.assertEqual(channels, 1)
        sample_rate, seq, ts, plen = struct.unpack_from("<Iiih", pkt, 8)
        self.assertEqual((sample_rate, seq, ts, plen), (48000, 42, 1234, len(payload)))
        crc_stored = struct.unpack_from("<I", pkt, 24)[0]
        self.assertEqual(crc_stored, zlib.crc32(pkt[:24] + payload) & 0xFFFFFFFF)
        self.assertEqual(pkt[sender.HEADER_SIZE:], payload)

    def test_silent_packet_has_no_non_silent_flag(self):
        pkt = sender.build_packet(0, 0, 48000, 1, b"\x00\x00" * 960, silent=True)
        self.assertEqual(pkt[5] & sender.FLAG_NON_SILENT, 0)
        self.assertEqual(pkt[5] & sender.FLAG_SYNC_MARKER, 0)


class TestParseTargets(unittest.TestCase):
    def test_multiple_targets_and_dedupe(self):
        self.assertEqual(
            sender.parse_targets(["192.168.1.50, 192.168.1.42:8889", "192.168.1.50"]),
            [("192.168.1.50", 80), ("192.168.1.42", 8889)],
        )
        self.assertEqual(sender.parse_targets([" 10.0.0.2:8889 "]), [("10.0.0.2", 8889)])
        self.assertEqual(sender.parse_targets([""]), [])


class TestAudioHelpers(unittest.TestCase):
    def test_float_to_pcm16_clips_and_scales(self):
        pcm = sender.float_mono_to_pcm16([-1.0, -0.25, 0.0, 0.25, 1.0, 2.0, -2.0])
        values = struct.unpack("<7h", pcm)
        self.assertEqual(values, (-32767, -8192, 0, 8192, 32767, 32767, -32767))

    def test_silence_detection(self):
        self.assertTrue(sender.is_silent_pcm(b"\x00\x00" * 960))
        loud = b"".join(struct.pack("<h", int(12000 * ((i % 8) / 7.0 - 0.5) * 2)) for i in range(960))
        self.assertFalse(sender.is_silent_pcm(loud))
        self.assertTrue(sender.is_silent_pcm(b""))


class TestHostParsing(unittest.TestCase):
    def test_parse_host_port(self):
        self.assertEqual(sender.parse_host_port("192.168.1.50"), ("192.168.1.50", 80))
        self.assertEqual(sender.parse_host_port("192.168.1.42:8889"), ("192.168.1.42", 8889))
        self.assertEqual(sender.parse_host_port("http://10.0.0.2:8889/audio"), ("10.0.0.2", 8889))
        self.assertEqual(sender.parse_host_port("192.168.4.1"), ("192.168.4.1", 80))


if __name__ == "__main__":
    unittest.main()
