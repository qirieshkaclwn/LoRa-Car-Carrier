#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10"
# dependencies = ["bleak", "cryptography"]
# ///
"""Join a LoRa Car voice channel over BLE as an echo test peer."""

import argparse
from contextlib import AsyncExitStack
import asyncio
import base64
from collections import OrderedDict
from getpass import getpass
import os
from pathlib import Path
import struct
import sys

from bleak import BleakClient, BleakScanner
from bleak.exc import BleakError
from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

SERVICE = "00000001-ba2a-46c9-ae49-01b0961f68bb"
WRITE = "00000002-ba2a-46c9-ae49-01b0961f68bb"
NOTIFY = "00000003-ba2a-46c9-ae49-01b0961f68bb"
CONTEXT = b"LoRa Car call v2"
HEADER = struct.Struct(">IQIB")
MAGIC = 0x4C524302
INVITE, ACCEPT, END, POLL, REPLY, CHALLENGE, PROOF = range(1, 8)
POLL_LOW, REPLY_LOW = 8, 9
MAX_VOICE = 52


def kiss(payload):
    escaped = (b"\x00" + payload).replace(b"\xdb", b"\xdb\xdd").replace(b"\xc0", b"\xdb\xdc")
    return b"\xc0" + escaped + b"\xc0"


class KissReader:
    def __init__(self):
        self.frame = bytearray()
        self.escaped = False
        self.started = False

    def feed(self, chunk):
        for byte in chunk:
            if byte == 0xC0:
                if self.started and self.frame and self.frame[0] == 0:
                    yield bytes(self.frame[1:])
                self.frame.clear()
                self.escaped = False
                self.started = True
            elif self.started and not self.escaped and byte == 0xDB:
                self.escaped = True
            elif self.started:
                if self.escaped and byte not in (0xDC, 0xDD):
                    self.started = False
                    continue
                self.frame.append((0xC0 if byte == 0xDC else 0xDB) if self.escaped else byte)
                self.escaped = False
                if len(self.frame) > 256:
                    self.started = False


def read_key(from_stdin):
    value = (sys.stdin.readline() if from_stdin else getpass("Ключ связи LoRa Car: ")).strip()
    try:
        key = base64.b64decode(value + "=", altchars=b"-_", validate=True)
    except ValueError:
        raise SystemExit("Нужен ключ связи из LoRa Car") from None
    if len(key) != 32 or base64.urlsafe_b64encode(key).decode("ascii").rstrip("=") != value:
        raise SystemExit("Нужен ключ связи из LoRa Car")
    return key


class EchoCall:
    def __init__(self, client, key, test_voice, test_voice_low, leave_after, drop_replies):
        self.client = client
        self.write_characteristic = client.services.get_characteristic(WRITE)
        self.test_voice = test_voice
        self.test_voice_low = test_voice_low
        self.drop_replies = drop_replies
        self.leave_after = leave_after
        self.leave_at = None
        self.cipher = AESGCM(key)
        self.seen = OrderedDict()
        self.session = None
        self.challenge = None
        self.accepted = False
        self.last_sequence = 0
        self.previous_voice = b""
        self.previous_mode = None
        self.received_voice = self.sent_voice = 0
        self.received_packets = self.received_invites = 0
        self.received_bytes = self.sent_bytes = self.polls = self.low_polls = 0
        self.started_at = self.last_poll_at = None

    def report_rates(self):
        if self.started_at is None or self.last_poll_at <= self.started_at:
            return
        elapsed = self.last_poll_at - self.started_at
        print(f"{elapsed:.1f} с, принято слотов: {self.polls}/{self.last_sequence}, "
              f"из них 450: {self.low_polls}. Голосовых данных принято "
              f"{self.received_bytes * 8 / elapsed:.0f} бит/с, "
              f"отправлено {self.sent_bytes * 8 / elapsed:.0f} бит/с.")

    def open(self, packet):
        if not 28 + HEADER.size <= len(packet) <= 28 + HEADER.size + MAX_VOICE:
            return None
        nonce, sealed = packet[:12], packet[12:]
        if nonce in self.seen:
            return None
        try:
            message = self.cipher.decrypt(nonce, sealed, CONTEXT)
        except InvalidTag:
            return None
        self.seen[nonce] = None
        if len(self.seen) > 2048:
            self.seen.popitem(last=False)
        magic, session, sequence, kind = HEADER.unpack_from(message)
        if magic != MAGIC or session == 0:
            return None
        return session, sequence, kind, message[HEADER.size:]

    async def send(self, kind, sequence=0, body=b""):
        data = HEADER.pack(MAGIC, self.session, sequence, kind) + body
        nonce = os.urandom(12)
        frame = kiss(nonce + self.cipher.encrypt(nonce, data, CONTEXT))
        if len(frame) <= min(182, self.write_characteristic.max_write_without_response_size):
            await self.client.write_gatt_char(self.write_characteristic, frame, response=False)
            return
        for index in range(0, len(frame), 20):
            await self.client.write_gatt_char(WRITE, frame[index:index + 20], response=True)

    async def receive(self, packet):
        self.received_packets += 1
        result = self.open(packet)
        if result is None:
            return False
        session, sequence, kind, body = result
        if kind == INVITE and not body:
            self.received_invites += 1
            if self.session != session:
                if self.accepted:
                    return False
                self.session = session
                self.challenge = os.urandom(16)
            if self.accepted:
                await self.send(ACCEPT, sequence=1)
            else:
                await self.send(CHALLENGE, body=self.challenge)
            return False
        if session != self.session:
            return False
        if kind == PROOF and not self.accepted and body == self.challenge:
            self.accepted = True
            if self.leave_after is not None:
                self.leave_at = asyncio.get_running_loop().time() + self.leave_after
            await self.send(ACCEPT, sequence=1)
            print("Собеседник подключился. Идёт проверка звука.", flush=True)
        elif kind in (POLL, POLL_LOW) and self.accepted and sequence > self.last_sequence:
            low = kind == POLL_LOW
            frames = len(body) * 8 // 18 if low else len(body) // 4
            if frames > 13 or len(body) != ((frames * 18 + 7) // 8 if low else frames * 4):
                return False
            self.last_sequence = sequence
            now = asyncio.get_running_loop().time()
            if self.started_at is None:
                self.started_at = now
            self.last_poll_at = now
            self.polls += 1
            self.low_polls += low
            self.received_bytes += len(body)
            self.received_voice += bool(body)
            if self.leave_at is not None and now >= self.leave_at:
                await self.send(END, sequence)
                print("ПК вышел из канала.", flush=True)
                await asyncio.sleep(0.52)
                return True
            if self.previous_mode != low:
                print(f"Кодек: {'450' if low else '700C'}.", flush=True)
            reply = (self.test_voice_low if low else self.test_voice) or (
                    self.previous_voice if self.previous_mode == low else b"")
            self.previous_mode = low
            self.previous_voice = body
            if self.drop_replies:
                self.drop_replies -= 1
                return False
            await self.send(REPLY_LOW if low else REPLY, sequence, reply)
            if reply:
                self.sent_voice += 1
                self.sent_bytes += len(reply)
        elif kind == END and not body:
            return True
        return False


async def main(args):
    test_voice = args.test_voice.read_bytes() if args.test_voice else b""
    if args.test_voice and (not test_voice or len(test_voice) % 4 or len(test_voice) > MAX_VOICE):
        raise SystemExit("Тестовый файл должен содержать от 1 до 13 кадров Codec2 700C по 4 байта")
    test_voice_low = b""
    if args.test_voice_low:
        raw_low = args.test_voice_low.read_bytes()
        if not raw_low or len(raw_low) % 3 or len(raw_low) > 39:
            raise SystemExit("Тестовый файл должен содержать от 1 до 13 кадров Codec2 450 по 3 байта")
        bits = "".join(f"{int.from_bytes(raw_low[i:i + 3], 'big') >> 6:018b}" for i in range(0, len(raw_low), 3))
        test_voice_low = int(bits.ljust((len(bits) + 7) // 8 * 8, "0"), 2).to_bytes((len(bits) + 7) // 8, "big")
    key = None if args.probe else read_key(args.key_stdin)
    target = args.device.casefold()

    def matches(device, advertisement):
        name = (advertisement.local_name or device.name or "").casefold()
        uuids = {value.casefold() for value in advertisement.service_uuids}
        return (name == target or device.address.casefold() == target) and SERVICE in uuids

    match = asyncio.get_running_loop().create_future()

    def detect(device, advertisement):
        if matches(device, advertisement) and not match.done():
            match.set_result(device)

    async with AsyncExitStack() as connections:
        scanner = await connections.enter_async_context(BleakScanner(detection_callback=detect))
        try:
            device = await asyncio.wait_for(match, timeout=10)
        except asyncio.TimeoutError:
            raise SystemExit(f"Плата {args.device} не найдена среди BLE-устройств LoRa Car") from None
        print(f"Плата найдена: {device.name or args.device}", flush=True)
        client = await connections.enter_async_context(BleakClient(device, timeout=15))
        await scanner.stop()
        reader = KissReader()
        incoming = asyncio.Queue(maxsize=128)

        def notify(characteristic, data):
            if not incoming.full():
                incoming.put_nowait(bytes(data))

        await client.start_notify(NOTIFY, notify)
        print(f"Подключено по BLE: {device.name or args.device}", flush=True)
        if args.probe:
            print("GATT готов. Радиопередача не запускалась.", flush=True)
            return

        call = EchoCall(client, key, test_voice, test_voice_low, args.leave_after, args.drop_replies)
        print("ПК в канале. Жду подключения телефона.", flush=True)
        loop = asyncio.get_running_loop()
        deadline = loop.time() + 45
        while loop.time() < deadline:
            try:
                data = await asyncio.wait_for(incoming.get(), timeout=min(1, deadline - loop.time()))
            except asyncio.TimeoutError:
                continue
            for packet in reader.feed(data):
                if await call.receive(packet):
                    deadline = 0
                    break
        print(f"Голосовых пакетов принято: {call.received_voice}. Отправлено обратно: {call.sent_voice}.")
        call.report_rates()
        if call.sent_voice == 0:
            print(f"Пакетов получено: {call.received_packets}. Запросов входа: {call.received_invites}.")
            raise SystemExit("Двусторонний обмен голосом не подтверждён")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("device", help="имя LoRaCar или BLE-адрес платы для ПК")
    parser.add_argument("--probe", action="store_true", help="проверить BLE без радиопередачи")
    parser.add_argument("--key-stdin", action="store_true", help="прочитать ключ из стандартного ввода")
    parser.add_argument("--test-voice", type=Path, help="передавать тестовые кадры Codec2 700C")
    parser.add_argument("--test-voice-low", type=Path, help="передавать тестовые кадры Codec2 450")
    parser.add_argument("--drop-replies", type=int, default=0, help="пропустить заданное число первых ответов для проверки понижения битрейта")
    parser.add_argument("--leave-after", type=float, help="выйти из канала через заданное число секунд")
    try:
        asyncio.run(main(parser.parse_args()))
    except asyncio.TimeoutError:
        raise SystemExit("Истекло время подключения или обнаружения GATT") from None
    except (BleakError, OSError) as error:
        raise SystemExit(f"Ошибка BLE: {str(error) or type(error).__name__}") from None
