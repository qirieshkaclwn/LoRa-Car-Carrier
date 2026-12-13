"""Exercise the BLE echo peer without radio hardware."""

from pathlib import Path
from runpy import run_path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

pc = SimpleNamespace(**run_path(str(Path(__file__).with_name("pc-call-test.py"))))
KEY = bytes(range(32))


class BleLoopback:
    def __init__(self):
        self.services = self
        self.max_write_without_response_size = 182
        self.reader = pc.KissReader()
        self.packets = []

    def get_characteristic(self, uuid):
        return self if uuid == pc.WRITE else None

    async def write_gatt_char(self, characteristic, data, response):
        self.packets.extend(self.reader.feed(data))

    def peer(self, ptt=True):
        return pc.EchoCall(self, KEY, b"", b"", None, 0, ptt)


class EchoCallTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.echo = BleLoopback().peer()
        self.echo.session24 = 0x654321
        self.phone = BleLoopback().peer()
        self.phone.session24 = 0x123456

    async def transmit(self, kind, sequence, body=b""):
        await self.phone.send(kind, sequence, body)
        await self.echo.receive(self.phone.client.packets.pop())

    def replies(self):
        return [self.phone.open(pkt)[1:] for pkt in self.echo.client.packets]

    async def test_android_ping_vectors_and_replay(self):
        # Same key and packets as EncryptedCallPacketsTest on Android.
        await self.echo.receive(bytes.fromhex("1234560000018214b3c28c4619d83d"))  # v7
        ping = bytes.fromhex("12345600000195aaac33f4fd35e518")
        await self.echo.receive(ping)
        await self.echo.receive(ping)
        self.assertEqual(self.replies(), [(0x08000004, pc.PTT_PING, b"")])

    @patch("asyncio.sleep")
    async def test_consecutive_bursts_duplicate_end_and_restarted_phone(self, sleep):
        first = bytes(range(144))
        second = b"\xc0\xdb" * 4
        await self.transmit(pc.PTT_VOICE, 1, first)
        await self.transmit(pc.PTT_VOICE, 1, first)
        self.assertFalse(self.echo.client.packets)
        await self.transmit(pc.PTT_END, 2, second)
        await self.transmit(pc.PTT_END, 2)
        await self.transmit(pc.PTT_VOICE, 3, second)
        await self.transmit(pc.PTT_END, 4)
        self.phone.session24 += 1
        await self.transmit(pc.PTT_END_1300, 1, bytes(7))
        self.assertEqual(self.replies(), [
            (1, pc.PTT_VOICE, first), (2, pc.PTT_END, second),
            (3, pc.PTT_END, second), (4, pc.PTT_END_1300, bytes(7)),
        ])
        sleep.assert_awaited_once_with(0.36)

    async def test_ignores_other_modes_and_own_packets(self):
        for flags in (0x07000004, 0x08000003, 0x08000014, 0x08000024):
            await self.transmit(pc.PTT_PING, flags)
        await self.transmit(pc.POLL, 1, bytes(7))
        self.phone.session24 = self.echo.session24
        await self.transmit(pc.PTT_END, 1, bytes(8))
        self.assertFalse(self.echo.client.packets)

    async def test_duplex_still_requires_proof(self):
        self.echo = BleLoopback().peer(ptt=False)
        self.phone.session24 = pc.session_tag24(42)
        invite = bytes([pc.PROTO_VERSION]) + (42).to_bytes(8, "big")
        await self.transmit(pc.INVITE, 3, invite)
        _, _, kind, challenge = self.phone.open(self.echo.client.packets.pop())
        self.assertEqual(kind, pc.CHALLENGE)
        await self.transmit(pc.POLL, 1, bytes(7))
        self.assertFalse(self.echo.client.packets)
        await self.transmit(pc.PROOF, 0, challenge)
        await self.transmit(pc.POLL, 1, bytes(7))
        await self.transmit(pc.POLL, 2, bytes(7))
        self.assertEqual(self.replies(), [
            (3, pc.ACCEPT, invite), (1, pc.REPLY, b""), (2, pc.REPLY, bytes(7)),
        ])


if __name__ == "__main__":
    unittest.main()
