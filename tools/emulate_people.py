#!/usr/bin/env python3
"""OBSOLETE since one-time codes (v2.6): one link adds ONE person,
so 5 people need 5 separate one-time links. Use emulate_one.py /
add_then_remove.py per person instead. Kept for reference.

Emulate 5 people subscribing to a Location Circle user.

Usage: emulate_people.py '<ezylocshare://add?d=... link>' [minutes]

Each fake person sends a subscribe request (X25519-encrypted like the
app); the user accepts in the app, then sees them moving. Cleans up
retained messages on exit.
"""
import base64
import hashlib
import json
import math
import os
import sys
import time

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey, X25519PublicKey)
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from emulate_members import Mqtt, encrypt_json, b64

PEOPLE = [
    # name, center lat/lng, radius degrees, period seconds
    ("Aung", 16.8409, 96.1735, 0.08, 240),      # Yangon
    ("Su", 21.9588, 96.0891, 0.05, 200),        # Mandalay
    ("Min", 19.7633, 96.0785, 0.04, 180),       # Naypyidaw
    ("Nok", 13.7563, 100.5018, 0.07, 220),      # Bangkok
    ("Arthit", 18.7883, 98.9853, 0.04, 190),    # Chiang Mai
]


def x25519_keypair():
    priv = X25519PrivateKey.generate()
    pub_der = priv.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo)
    return priv, base64.b64encode(pub_der).decode()


def encrypt_invite(recipient_pub_b64: str, payload: dict) -> bytes:
    recipient_pub = serialization.load_der_public_key(
        base64.b64decode(recipient_pub_b64))
    ephemeral = X25519PrivateKey.generate()
    shared = ephemeral.exchange(recipient_pub)
    aes_key = hashlib.sha256(shared).digest()
    envelope = json.loads(encrypt_json(aes_key, payload))
    envelope["type"] = "kzn-invite-enc"
    envelope["pub"] = base64.b64encode(
        ephemeral.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo)).decode()
    return json.dumps(envelope).encode()


class Person:
    def __init__(self, name, lat, lng, radius, period, user, host, port):
        self.name, self.lat, self.lng = name, lat, lng
        self.radius, self.period = radius, period
        self.id = os.urandom(8).hex()
        self.device_key = os.urandom(32)
        self.priv, self.pub = x25519_keypair()
        self.mqtt = Mqtt(host, port, f"lc-{self.id}",
                         f"devices/{self.id}/presence", self.presence(False))
        # Subscribe request to the user, encrypted to their public key.
        request = {
            "type": "subscribe",
            "fromId": self.id,
            "fromName": self.name,
            "deviceKey": b64(self.device_key),
            "host": user.get("host", host),
            "port": int(user.get("port", port)),
            "pub": self.pub,
        }
        payload = (encrypt_invite(user["pub"], request)
                   if user.get("pub") else json.dumps(request).encode())
        self.mqtt.publish(f"invites/{user['memberId']}/{self.id}", payload)
        self.mqtt.publish(f"devices/{self.id}/presence", self.presence(True))
        print(f"{name} sent subscribe request ({self.id})", flush=True)

    def presence(self, online):
        return encrypt_json(self.device_key, {
            "id": self.id, "name": self.name, "online": online,
            "sharing": online, "ts": int(time.time() * 1000),
        })

    def move(self, elapsed):
        angle = 2 * math.pi * (elapsed % self.period) / self.period
        lat = self.lat + self.radius * math.sin(angle)
        lng = self.lng + self.radius * math.cos(angle)
        bearing = (math.degrees(angle) + 90) % 360
        payload = encrypt_json(self.device_key, {
            "id": self.id, "name": self.name, "lat": lat, "lng": lng,
            "acc": 15.0, "speed": 12.0, "bearing": bearing,
            "ts": int(time.time() * 1000),
        })
        self.mqtt.publish(f"devices/{self.id}/location", payload)
        self.mqtt.ping()
        print(f"{self.name}: {lat:.4f},{lng:.4f}", flush=True)

    def leave(self):
        for topic in (f"devices/{self.id}/location",
                      f"devices/{self.id}/presence"):
            try:
                self.mqtt.publish(topic, b"")
            except Exception:
                pass
        self.mqtt.disconnect()
        print(f"{self.name} left and cleaned up", flush=True)


def parse_link(text: str) -> dict:
    text = text.strip()
    if text.startswith("ezylocshare://"):
        encoded = text.split("d=", 1)[1]
        text = base64.urlsafe_b64decode(
            encoded + "=" * (-len(encoded) % 4)).decode()
    return json.loads(text)


def main():
    raise SystemExit('obsolete: one-time codes add one person per link; '
                     'use emulate_one.py / add_then_remove.py')
    user = parse_link(sys.argv[1])
    minutes = float(sys.argv[2]) if len(sys.argv) > 2 else 30
    host = "127.0.0.1"  # emulator runs on the broker host (gccs)
    port = int(user.get("port", 18883))
    people = [Person(name, lat, lng, r, p, user, host, port)
              for name, lat, lng, r, p in PEOPLE]
    start = time.time()
    try:
        while time.time() - start < minutes * 60:
            elapsed = time.time() - start
            for person in people:
                person.move(elapsed)
            time.sleep(5)
    except KeyboardInterrupt:
        pass
    finally:
        for person in people:
            person.leave()


if __name__ == "__main__":
    main()
