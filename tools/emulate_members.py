#!/usr/bin/env python3
"""OBSOLETE main (circles removed in v2.0); the Mqtt / encrypt_json /
decrypt_json helpers below are still imported by emulate_one.py and
add_then_remove.py — keep those.

Emulate two Location Circle members joining a circle and moving.

Usage: emulate_members.py '<share link or invite JSON>' [minutes]

Members:
  Aung — Yangon -> Mandalay (Myanmar)
  Nok  — Bangkok -> Chiang Mai (Thailand)
They join via the circle key in the invite, publish encrypted roster /
presence / location exactly like the Android app, move along the route
(ping-pong), and clean up their retained messages on exit.
"""
import base64
import json
import math
import os
import socket
import ssl
import struct
import sys
import threading
import time

from cryptography.hazmat.primitives.ciphers.aead import AESGCM


def b64(b: bytes) -> str:
    return base64.b64encode(b).decode()


def decrypt_json(key: bytes, data: bytes) -> dict:
    env = json.loads(data)
    pt = AESGCM(key).decrypt(
        base64.b64decode(env["nonce"]), base64.b64decode(env["ct"]), None)
    return json.loads(pt)


def encrypt_json(key: bytes, obj: dict) -> bytes:
    nonce = os.urandom(12)
    ct = AESGCM(key).encrypt(nonce, json.dumps(obj).encode(), None)
    return json.dumps(
        {"v": 1, "alg": "AES-GCM", "nonce": b64(nonce), "ct": b64(ct)}
    ).encode()


class Mqtt:
    def __init__(self, host, port, client_id, will_topic, will_payload, on_message=None):
        self.sock = socket.create_connection((host, port), timeout=10)
        if port == 8883 or os.environ.get("LC_TLS") == "1":
            ctx = ssl.create_default_context()
            self.sock = ctx.wrap_socket(self.sock, server_hostname=host)
        self.pid = 0
        self._send_lock = threading.Lock()
        flags = 0x02 | 0x04 | (1 << 3) | 0x20  # clean, will, will qos1, will retain
        body = (
            self._s("MQTT")
            + bytes([4, flags, 0, 60])
            + self._s(client_id)
            + self._s(will_topic)
            + struct.pack(">H", len(will_payload))
            + will_payload
        )
        self._send(0x10, body)
        resp = self._recv_packet()
        assert resp[0] == 0x20 and resp[3] == 0, f"connack {resp.hex()}"
        self.on_message = on_message
        if on_message:
            threading.Thread(target=self._reader, daemon=True).start()

    def _reader(self):
        self.sock.settimeout(None)
        try:
            while True:
                pkt = self._recv_packet()
                if pkt[0] >> 4 != 3:  # only PUBLISH
                    continue
                qos = (pkt[0] >> 1) & 0x03
                # skip remaining-length bytes
                i = 1
                while pkt[i] & 0x80:
                    i += 1
                i += 1
                tlen = struct.unpack(">H", pkt[i:i + 2])[0]
                topic = pkt[i + 2:i + 2 + tlen].decode()
                pos = i + 2 + tlen
                if qos > 0:
                    pid = pkt[pos:pos + 2]
                    pos += 2
                    self._send(0x40, pid)  # PUBACK
                self.on_message(topic, pkt[pos:])
        except Exception as e:
            print(f"reader died: {e!r}", flush=True)

    def subscribe(self, topic: str):
        self.pid = (self.pid + 1) % 65535 or 1
        self._send(0x82, struct.pack(">H", self.pid) + self._s(topic) + bytes([1]))

    @staticmethod
    def _s(x: str) -> bytes:
        b = x.encode()
        return struct.pack(">H", len(b)) + b

    def _send(self, ptype: int, body: bytes):
        out = bytes([ptype])
        n = len(body)
        while True:
            b = n % 128
            n //= 128
            if n:
                out += bytes([b | 0x80])
            else:
                out += bytes([b])
                break
        with self._send_lock:
            self.sock.sendall(out + body)

    def _recv_packet(self) -> bytes:
        first = self.sock.recv(1)
        if not first:
            raise ConnectionError("closed")
        mult, length, len_bytes = 1, 0, b""
        while True:
            b = self.sock.recv(1)[0]
            len_bytes += bytes([b])
            length += (b & 0x7F) * mult
            mult *= 128
            if not b & 0x80:
                break
        data = b""
        while len(data) < length:
            chunk = self.sock.recv(length - len(data))
            if not chunk:
                raise ConnectionError("closed")
            data += chunk
        return first + len_bytes + data

    def publish(self, topic: str, payload: bytes, retain=True):
        self.pid = (self.pid + 1) % 65535 or 1
        flags = 0x30 | (1 << 1) | (1 if retain else 0)  # QoS 1
        self._send(flags, self._s(topic) + struct.pack(">H", self.pid) + payload)
        if getattr(self, "on_message", None):
            return  # reader thread handles PUBACK / incoming
        # Drain PUBACK (and anything else) briefly.
        self.sock.settimeout(0.3)
        try:
            while True:
                pkt = self._recv_packet()
                if pkt[0] == 0x40:
                    break
        except (socket.timeout, TimeoutError):
            pass
        self.sock.settimeout(10)

    def ping(self):
        self._send(0xC0, b"")

    def disconnect(self):
        try:
            self._send(0xE0, b"")
        except Exception:
            pass
        self.sock.close()


ROUTES = {
    "Aung": [  # Yangon -> Mandalay
        (16.8409, 96.1735), (17.3080, 96.4790), (17.9300, 96.1100),
        (18.8200, 95.2200), (19.7500, 96.1000), (20.4500, 96.6500),
        (21.1500, 96.0500), (21.9160, 96.0830), (21.9588, 96.0891),
    ],
    "Nok": [  # Bangkok -> Chiang Mai
        (13.7563, 100.5018), (14.3500, 100.5700), (15.2000, 100.1200),
        (16.0500, 99.8200), (16.4800, 99.5200), (17.0000, 99.3000),
        (17.6200, 98.9500), (18.3000, 98.9800), (18.7883, 98.9853),
    ],
}


def route_position(points, t_frac):
    """Interpolate along polyline by arc length; t_frac 0..1 ping-ponged."""
    segs = []
    total = 0.0
    for a, b in zip(points, points[1:]):
        d = math.dist(a, b)
        segs.append(d)
        total += d
    target = t_frac * total
    for i, d in enumerate(segs):
        if target <= d or i == len(segs) - 1:
            f = 0.0 if d == 0 else min(target / d, 1.0)
            a, b = points[i], points[i + 1]
            lat = a[0] + (b[0] - a[0]) * f
            lng = a[1] + (b[1] - a[1]) * f
            bearing = (math.degrees(math.atan2(b[1] - a[1], b[0] - a[0])) + 360) % 360
            return lat, lng, bearing
        target -= d
    return points[-1][0], points[-1][1], 0.0


class Member:
    def __init__(self, name, invite):
        self.name = name
        self.id = os.urandom(8).hex()
        self.device_key = os.urandom(32)
        self.circle_id = invite["circleId"]
        self.circle_key = base64.b64decode(invite["key"])
        host, port = invite.get("host", "broker.emqx.io"), int(invite.get("port", 8883))
        self.mqtt = Mqtt(
            host, port, f"lc-{self.id}",
            f"devices/{self.id}/presence", self.presence(False),
        )
        self.join()

    def presence(self, online):
        return encrypt_json(self.device_key, {
            "id": self.id, "name": self.name, "online": online,
            "sharing": online, "ts": int(time.time() * 1000),
        })

    def join(self):
        inner = {
            "id": self.id, "name": self.name,
            "deviceKey": b64(self.device_key),
            "joinedAt": int(time.time() * 1000),
        }
        roster = {"id": self.id, "enc": json.loads(
            encrypt_json(self.circle_key, inner))}
        self.mqtt.publish(
            f"circles/{self.circle_id}/roster/{self.id}",
            json.dumps(roster).encode())
        self.mqtt.publish(f"devices/{self.id}/presence", self.presence(True))
        print(f"{self.name} joined circle as {self.id}", flush=True)

    def move(self, t_frac, speed_ms):
        lat, lng, bearing = route_position(ROUTES[self.name], t_frac)
        payload = encrypt_json(self.device_key, {
            "id": self.id, "name": self.name, "lat": lat, "lng": lng,
            "acc": 15.0, "speed": speed_ms, "bearing": bearing,
            "ts": int(time.time() * 1000),
        })
        self.mqtt.publish(f"devices/{self.id}/location", payload)
        legacy = encrypt_json(self.circle_key, json.loads(
            AESGCM(self.device_key).decrypt(
                base64.b64decode(json.loads(payload)["nonce"]),
                base64.b64decode(json.loads(payload)["ct"]), None)))
        self.mqtt.publish(
            f"circles/{self.circle_id}/members/{self.id}/location", legacy)
        print(f"{self.name}: {lat:.4f},{lng:.4f}", flush=True)

    def leave(self):
        for topic in (
            f"circles/{self.circle_id}/roster/{self.id}",
            f"circles/{self.circle_id}/members/{self.id}/location",
            f"circles/{self.circle_id}/members/{self.id}/presence",
            f"devices/{self.id}/location",
            f"devices/{self.id}/presence",
        ):
            try:
                self.mqtt.publish(topic, b"")
            except Exception:
                pass
        self.mqtt.disconnect()
        print(f"{self.name} left and cleaned up", flush=True)


def parse_invite(text: str) -> dict:
    text = text.strip()
    if text.startswith("locationcircle://join"):
        encoded = text.split("d=", 1)[1]
        text = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)).decode()
    return json.loads(text)


def main():
    invite = parse_invite(sys.argv[1])
    minutes = float(sys.argv[2]) if len(sys.argv) > 2 else 10
    members = [Member(name, invite) for name in ROUTES]
    # One-way trip duration; ping-pong so they keep moving.
    trip_seconds = 240
    start = time.time()
    try:
        while time.time() - start < minutes * 60:
            elapsed = time.time() - start
            phase = (elapsed % (2 * trip_seconds)) / trip_seconds
            frac = phase if phase <= 1 else 2 - phase
            for m in members:
                m.move(frac, speed_ms=22.0)
                m.mqtt.ping()
            time.sleep(5)
    except KeyboardInterrupt:
        pass
    finally:
        for m in members:
            m.leave()


if __name__ == "__main__":
    main()
