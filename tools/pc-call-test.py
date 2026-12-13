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
import hashlib
import hmac
import os
from pathlib import Path
import struct
import sys

from bleak import BleakClient, BleakScanner
from bleak.exc import BleakError
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

SERVICE = "00000001-ba2a-46c9-ae49-01b0961f68bb"
WRITE = "00000002-ba2a-46c9-ae49-01b0961f68bb"
NOTIFY = "00000003-ba2a-46c9-ae49-01b0961f68bb"
CONTEXT = b"LoRa Car call v7"
PROTO_VERSION = 7
CLEAR_PREFIX = 6
TAG_SIZE = 4
TAIL_HEADER = struct.Struct(">Bi")
INVITE, ACCEPT, END, POLL, REPLY, CHALLENGE, PROOF = range(1, 8)
POLL_LOW, REPLY_LOW = 8, 9
POLL_MEDIUM, REPLY_MEDIUM = 10, 11
PTT_VOICE, PTT_END, PTT_PING, PTT_VOICE_1300, PTT_END_1300 = 14, 15, 16, 17, 18
PTT_OPUS, PTT_OPUS_END, BW_REQ, BW_ACK = 19, 20, 21, 22
PTT_OPUS_HQ, PTT_OPUS_HQ_END = 23, 24
PTT_MODE_FLAG = 4
BW_250_FLAG = 16
BW_500_FLAG = 32
MAX_VOICE = 240


def session_tag24(token):
    tag = (token ^ (token >> 24) ^ (token >> 48)) & 0xFFFFFF
    return 1 if tag in (0, 0xFFFFFF) else tag


def u24_bytes(value):
    return int(value & 0xFFFFFF).to_bytes(3, "big")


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
                if len(self.frame) > 512:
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
    def __init__(self, client, key, test_voice, test_voice_low, leave_after, drop_replies, ptt):
        self.client = client
        self.write_characteristic = client.services.get_characteristic(WRITE)
        self.test_voice = test_voice
        self.test_voice_low = test_voice_low
        self.drop_replies = drop_replies
        self.ptt = ptt
        self.leave_after = leave_after
        self.leave_at = None
        self.enc_key = hmac.new(key, CONTEXT + b"enc", hashlib.sha256).digest()
        self.mac_key = hmac.new(key, CONTEXT + b"mac", hashlib.sha256).digest()
        self.seen = OrderedDict()
        self.session = None
        self.session24 = 0
        self.tx_counter = 0
        self.challenge = None
        self.accepted = False
        self.last_sequence = 0
        self.previous_voice = b""
        self.previous_mode = None
        self.ptt_buffer = []
        self.ptt_codec = "3200"
        self.accept_flags = PTT_MODE_FLAG if ptt else (1 if (test_voice or test_voice_low) else 3)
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

    def ctr_crypt(self, prefix, data):
        if not data:
            return data
        iv = hmac.new(self.enc_key, CONTEXT + b"iv" + prefix, hashlib.sha256).digest()[:16]
        cipher = Cipher(algorithms.AES(self.enc_key), modes.CTR(iv)).encryptor()
        return cipher.update(data) + cipher.finalize()

    def open(self, packet):
        body_len = len(packet) - TAG_SIZE
        if not CLEAR_PREFIX + TAIL_HEADER.size <= body_len <= CLEAR_PREFIX + TAIL_HEADER.size + MAX_VOICE:
            return None
        prefix, cipher_tail, tag = packet[:CLEAR_PREFIX], packet[CLEAR_PREFIX:body_len], packet[body_len:]
        expected = hmac.new(self.mac_key, CONTEXT + prefix + cipher_tail, hashlib.sha256).digest()[:TAG_SIZE]
        if not hmac.compare_digest(expected, tag):
            return None
        if prefix in self.seen:
            return None
        self.seen[prefix] = None
        if len(self.seen) > 2048:
            self.seen.popitem(last=False)
        plain_tail = self.ctr_crypt(prefix, cipher_tail)
        kind, sequence = TAIL_HEADER.unpack_from(plain_tail)
        return prefix[:3], sequence, kind, plain_tail[TAIL_HEADER.size:]

    async def send(self, kind, sequence=0, body=b""):
        if kind == INVITE:
            pkt_s24 = b"\x00\x00\x00"
            ctr24 = os.urandom(3)
        else:
            self.tx_counter = (self.tx_counter + 1) & 0x7FFFFF
            pkt_s24 = u24_bytes(self.session24)
            ctr24 = u24_bytes(self.tx_counter)
        prefix = pkt_s24 + ctr24
        plain_tail = TAIL_HEADER.pack(kind, sequence) + body
        cipher_tail = self.ctr_crypt(prefix, plain_tail)
        tag = hmac.new(self.mac_key, CONTEXT + prefix + cipher_tail, hashlib.sha256).digest()[:TAG_SIZE]
        frame = kiss(prefix + cipher_tail + tag)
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
        pkt_s24, sequence, kind, body = result
        if kind == INVITE:
            if len(body) != 9 or body[0] != PROTO_VERSION or pkt_s24 != b"\x00\x00\x00":
                return False
            session = struct.unpack_from(">Q", body, 1)[0]
            if (session == 0 or bool(sequence & PTT_MODE_FLAG) != self.ptt
                    or (sequence & (BW_250_FLAG | BW_500_FLAG))):
                return False
            self.received_invites += 1
            if self.session != session:
                if self.accepted:
                    return False
                self.session = session
                self.session24 = session_tag24(session)
                self.tx_counter = 0
                self.challenge = os.urandom(16)
            if self.accepted:
                await self.send(ACCEPT, sequence=self.accept_flags,
                                body=struct.pack(">BQ", PROTO_VERSION, self.session))
            else:
                await self.send(CHALLENGE, body=struct.pack(">BQ", PROTO_VERSION, self.session) + self.challenge)
            return False
        if self.session is None or pkt_s24 != u24_bytes(self.session24):
            return False
        if (kind == PROOF and not self.accepted
                and len(body) == 25 and body[0] == PROTO_VERSION
                and struct.unpack_from(">Q", body, 1)[0] == self.session
                and body[9:] == self.challenge):
            self.accepted = True
            if self.leave_after is not None:
                self.leave_at = asyncio.get_running_loop().time() + self.leave_after
            await self.send(ACCEPT, sequence=self.accept_flags,
                            body=struct.pack(">BQ", PROTO_VERSION, self.session))
            print("Собеседник подключился. Идёт проверка звука.", flush=True)
        elif kind in (POLL, POLL_LOW, POLL_MEDIUM) and self.accepted and sequence > self.last_sequence:
            if kind == POLL_LOW:
                mode, bits, reply_kind = "450", 18, REPLY_LOW
            elif kind == POLL_MEDIUM:
                mode, bits, reply_kind = "700", 28, REPLY_MEDIUM
            else:
                mode, bits, reply_kind = "1300", 56, REPLY
            frames = len(body) * 8 // bits if kind != POLL else len(body) // 7
            expected_len = (frames * bits + 7) // 8 if kind != POLL else frames * 7
            if frames > 18 or len(body) != expected_len:
                return False
            self.last_sequence = sequence
            now = asyncio.get_running_loop().time()
            if self.started_at is None:
                self.started_at = now
            self.last_poll_at = now
            self.polls += 1
            self.low_polls += kind == POLL_LOW
            self.received_bytes += len(body)
            self.received_voice += bool(body)
            if self.leave_at is not None and now >= self.leave_at:
                await self.send(END, sequence)
                print("ПК вышел из канала.", flush=True)
                await asyncio.sleep(0.52)
                return True
            if self.previous_mode != mode:
                print(f"Кодек: {mode}.", flush=True)
            reply = (
                self.test_voice_low if kind == POLL_LOW
                else (self.test_voice if kind == POLL else b"")
            ) or (self.previous_voice if self.previous_mode == mode else b"")
            self.previous_mode = mode
            self.previous_voice = body
            if self.drop_replies:
                self.drop_replies -= 1
                return False
            await self.send(reply_kind, sequence, reply)
            if reply:
                self.sent_voice += 1
                self.sent_bytes += len(reply)
        elif kind == PTT_PING and self.ptt and self.accepted and not body:
            return False
        elif kind in (PTT_VOICE, PTT_END, PTT_VOICE_1300, PTT_END_1300,
                      PTT_OPUS, PTT_OPUS_END, PTT_OPUS_HQ, PTT_OPUS_HQ_END) and self.ptt and self.accepted:
            is_end = kind in (PTT_END, PTT_END_1300, PTT_OPUS_END, PTT_OPUS_HQ_END)
            if sequence < self.last_sequence or (not is_end and sequence == self.last_sequence):
                return False
            if sequence > self.last_sequence:
                self.last_sequence = sequence
                if body:
                    if kind in (PTT_OPUS_HQ, PTT_OPUS_HQ_END):
                        self.ptt_codec = "opus_hq"
                    elif kind in (PTT_OPUS, PTT_OPUS_END):
                        self.ptt_codec = "opus"
                    elif kind in (PTT_VOICE_1300, PTT_END_1300):
                        self.ptt_codec = "1300"
                    else:
                        self.ptt_codec = "3200"
                    self.ptt_buffer.append(body)
                    self.received_bytes += len(body)
                    self.received_voice += 1
            if is_end and self.ptt_buffer:
                if self.ptt_codec == "opus_hq":
                    out_kind, end_kind, slot_s = PTT_OPUS_HQ, PTT_OPUS_HQ_END, 0.12
                elif self.ptt_codec == "opus":
                    out_kind, end_kind, slot_s = PTT_OPUS, PTT_OPUS_END, 0.24
                elif self.ptt_codec == "1300":
                    out_kind, end_kind, slot_s = PTT_VOICE_1300, PTT_END_1300, 0.56
                else:
                    out_kind, end_kind, slot_s = PTT_VOICE, PTT_END, 0.36
                tx_seq = self.last_sequence
                for index, chunk in enumerate(self.ptt_buffer):
                    tx_seq += 1
                    is_last = index == len(self.ptt_buffer) - 1
                    await self.send(end_kind if is_last else out_kind, tx_seq, chunk)
                    self.sent_voice += 1
                    self.sent_bytes += len(chunk)
                    await asyncio.sleep(slot_s)
                self.last_sequence = tx_seq
                self.ptt_buffer.clear()
            return False
        elif kind == END and not body:
            return True
        return False


async def main(args):
    test_voice = args.test_voice.read_bytes() if args.test_voice else b""
    if args.test_voice and (not test_voice or len(test_voice) % 7 or len(test_voice) > MAX_VOICE):
        raise SystemExit("Тестовый файл должен содержать от 1 до 18 кадров Codec2 1300 по 7 байт")
    test_voice_low = b""
    if args.test_voice_low:
        raw_low = args.test_voice_low.read_bytes()
        if not raw_low or len(raw_low) % 3 or len(raw_low) > 54:
            raise SystemExit("Тестовый файл должен содержать от 1 до 18 кадров Codec2 450 по 3 байта")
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

        call = EchoCall(client, key, test_voice, test_voice_low, args.leave_after, args.drop_replies, args.ptt)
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
    parser.add_argument("--test-voice", type=Path, help="передавать тестовые кадры Codec2 1300")
    parser.add_argument("--test-voice-low", type=Path, help="передавать тестовые кадры Codec2 450")
    parser.add_argument("--drop-replies", type=int, default=0, help="пропустить заданное число первых ответов для проверки понижения битрейта")
    parser.add_argument("--ptt", action="store_true", help="работать в режиме рации PTT (v7)")
    parser.add_argument("--leave-after", type=float, help="выйти из канала через заданное число секунд")
    try:
        asyncio.run(main(parser.parse_args()))
    except asyncio.TimeoutError:
        raise SystemExit("Истекло время подключения или обнаружения GATT") from None
    except (BleakError, OSError) as error:
        raise SystemExit(f"Ошибка BLE: {str(error) or type(error).__name__}") from None
