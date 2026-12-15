#!/usr/bin/env python3
"""Emulate ONE person and print their EzyLocShare share link.

Usage: emulate_one.py [name] [minutes]
Writes the link to /tmp/emulate-one-link.txt, publishes a moving
Yangon location, and auto-accepts whoever adds them (sends a
subscribe request back so both sides see each other).
"""
import base64
import hashlib
import json
import math
import os
import sys
import time

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from emulate_members import Mqtt, encrypt_json, decrypt_json, b64
from emulate_people import x25519_keypair, encrypt_invite

HOST_PUBLIC = os.environ.get("LC_HOST", "broker.emqx.io")
PORT = int(os.environ.get("LC_PORT", "8883"))


def decrypt_invite(priv, envelope: dict) -> dict:
    ephemeral_pub = serialization.load_der_public_key(
        base64.b64decode(envelope["pub"]))
    shared = priv.exchange(ephemeral_pub)
    aes_key = hashlib.sha256(shared).digest()
    return decrypt_json(aes_key, json.dumps(envelope).encode())


def main():
    name = sys.argv[1] if len(sys.argv) > 1 else "Aung"
    minutes = float(sys.argv[2]) if len(sys.argv) > 2 else 60
    member_id = os.urandom(8).hex()
    device_key = os.urandom(32)
    priv, pub = x25519_keypair()

    token = os.urandom(16).hex()
    payload = {
        "type": "ezylocshare-member", "v": 4, "memberId": member_id, "name": name,
        "token": token, "host": HOST_PUBLIC, "port": PORT,
        "pub": pub,
    }
    encoded = base64.urlsafe_b64encode(
        json.dumps(payload).encode()).decode().rstrip("=")
    link = f"ezylocshare://add?d={encoded}"
    with open(os.environ.get("LC_LINK_FILE", "/tmp/emulate-one-link.txt"), "w") as f:
        f.write(link)
    os.chmod(os.environ.get("LC_LINK_FILE", "/tmp/emulate-one-link.txt"), 0o600)
    print(f"{name} ({member_id}) link written", flush=True)

    def presence(online):
        return encrypt_json(device_key, {
            "id": member_id, "name": name, "online": online,
            "sharing": online, "ts": int(time.time() * 1000)})

    received = []

    def on_message(topic, payload_bytes):
        received.append((topic, payload_bytes))

    mqtt = Mqtt(os.environ.get("LC_CONNECT", "127.0.0.1"), PORT, f"lc-{member_id}",
                f"devices/{member_id}/presence", presence(False),
                on_message=on_message)
    mqtt.subscribe(f"invites/{member_id}/+")
    mqtt.publish(f"devices/{member_id}/presence", presence(True))

    accepted = {}  # fromId -> their device key bytes (for auth messages)
    start = time.time()
    try:
        while time.time() - start < minutes * 60:
            elapsed = time.time() - start
            angle = 2 * math.pi * (elapsed % 240) / 240
            lat = float(os.environ.get("LC_LAT", "16.8409")) + 0.08 * math.sin(angle)
            lng = float(os.environ.get("LC_LNG", "96.1735")) + 0.08 * math.cos(angle)
            mqtt.publish(f"devices/{member_id}/location", encrypt_json(
                device_key, {
                    "id": member_id, "name": name, "lat": lat, "lng": lng,
                    "acc": 15.0, "speed": 12.0,
                    "bearing": (math.degrees(angle) + 90) % 360,
                    "ts": int(time.time() * 1000)}))
            mqtt.publish(f"devices/{member_id}/presence", presence(True))
            mqtt.ping()
            # Handle subscribe requests: accept + request back.
            while received:
                topic, data = received.pop(0)
                if not data:
                    continue
                try:
                    env = json.loads(data)
                    req = (decrypt_invite(priv, env)
                           if env.get("type") == "kzn-invite-enc" else env)
                except Exception as e:
                    print(f"bad invite: {e}", flush=True)
                    continue
                if req.get("auth") == "device-key":
                    # v2.9.5+: removed / key-update are encrypted with the
                    # sender's (old) device key inside the invite envelope.
                    sender_key = accepted.get(req.get("fromId"))
                    if sender_key is None:
                        print("ignored auth message from unknown sender",
                              flush=True)
                        mqtt.publish(topic, b"")
                        continue
                    try:
                        req = decrypt_json(sender_key,
                                           json.dumps(req).encode())
                    except Exception as e:
                        print(f"bad auth message: {e}", flush=True)
                        mqtt.publish(topic, b"")
                        continue
                if req.get("type") == "removed":
                    print(f"removed by {req.get('fromId')} — name gone from my list",
                          flush=True)
                    accepted.pop(req.get("fromId"), None)
                    mqtt.publish(topic, b"")
                    continue
                if req.get("type") == "key-update":
                    if req.get("fromId") in accepted and req.get("deviceKey"):
                        accepted[req["fromId"]] = base64.b64decode(
                            req["deviceKey"])
                        print(f"key updated for {req.get('fromId')}",
                              flush=True)
                    mqtt.publish(topic, b"")
                    continue
                if req.get("type") != "subscribe":
                    continue
                if req.get("token") != token:
                    print("ignored request with bad/used token", flush=True)
                    mqtt.publish(topic, b"")
                    continue
                token = None  # one-time: burned
                from_id = req["fromId"]
                if from_id in accepted:
                    continue
                accepted[from_id] = base64.b64decode(req["deviceKey"])
                print(f"accepting {req.get('fromName')} ({from_id})",
                      flush=True)
                back = {
                    "type": "subscribe", "fromId": member_id,
                    "fromName": name, "deviceKey": b64(device_key),
                    "host": HOST_PUBLIC, "port": PORT, "pub": pub,
                }
                if req.get("nonce"):
                    # v2.9.5+: echo the adder's reply nonce, or the app
                    # rejects this approval reply.
                    back["nonce"] = req["nonce"]
                if not req.get("pub"):
                    print("ignored request without public key", flush=True)
                    mqtt.publish(topic, b"")
                    continue
                payload_back = encrypt_invite(req["pub"], back)
                mqtt.publish(f"invites/{from_id}/{member_id}", payload_back)
                mqtt.publish(topic, b"")  # clear their request
            time.sleep(5)
    except KeyboardInterrupt:
        pass
    finally:
        for topic in (f"devices/{member_id}/location",
                      f"devices/{member_id}/presence"):
            try:
                mqtt.publish(topic, b"")
            except Exception:
                pass
        mqtt.disconnect()
        print(f"{name} left and cleaned up", flush=True)


if __name__ == "__main__":
    main()
