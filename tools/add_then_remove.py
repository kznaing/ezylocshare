#!/usr/bin/env python3
"""Add a user via their one-time link, share location briefly, then
remove them — to test two-way add + removal notice on their phone.

Usage: add_then_remove.py '<ezylocshare://add?d=... link>' [name]
"""
import base64
import json
import math
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from emulate_members import Mqtt, encrypt_json, decrypt_json, b64
from emulate_people import x25519_keypair, encrypt_invite
from emulate_one import decrypt_invite


def main():
    link = sys.argv[1].strip()
    name = sys.argv[2] if len(sys.argv) > 2 else "Aung"
    stay = len(sys.argv) > 3 and sys.argv[3] == "stay"
    encoded = link.split("d=", 1)[1]
    user = json.loads(base64.urlsafe_b64decode(
        encoded + "=" * (-len(encoded) % 4)))
    member_id = os.urandom(8).hex()
    device_key = os.urandom(32)
    priv, pub = x25519_keypair()
    received = []

    def presence(online):
        return encrypt_json(device_key, {
            "id": member_id, "name": name, "online": online,
            "sharing": online, "ts": int(time.time() * 1000)})

    mqtt = Mqtt("127.0.0.1", int(user.get("port", 18883)),
                f"lc-{member_id}", f"devices/{member_id}/presence",
                presence(False),
                on_message=lambda t, p: received.append((t, p)))
    mqtt.subscribe(f"invites/{member_id}/+")
    mqtt.publish(f"devices/{member_id}/presence", presence(True))

    reply_nonce = os.urandom(16).hex()
    request = {
        "type": "subscribe", "fromId": member_id, "fromName": name,
        "deviceKey": b64(device_key), "host": user.get("host", "broker.emqx.io"),
        "port": int(user.get("port", 18883)), "pub": pub,
        "token": user["token"], "nonce": reply_nonce,
    }
    if not user.get("pub"):
        raise SystemExit("link has no public key; app rejects plaintext")
    payload = encrypt_invite(user["pub"], request)
    mqtt.publish(f"invites/{user['memberId']}/{member_id}", payload)
    print(f"{name} sent add request with one-time token", flush=True)

    start = time.time()
    removed_at = None
    approved_at = None
    user_key = None
    try:
        while time.time() - start < (3600 if stay else 180):
            elapsed = time.time() - start
            angle = 2 * math.pi * (elapsed % 240) / 240
            lat = 16.8409 + 0.08 * math.sin(angle)
            lng = 96.1735 + 0.08 * math.cos(angle)
            mqtt.publish(f"devices/{member_id}/location", encrypt_json(
                device_key, {
                    "id": member_id, "name": name, "lat": lat, "lng": lng,
                    "acc": 15.0, "speed": 12.0,
                    "bearing": (math.degrees(angle) + 90) % 360,
                    "ts": int(time.time() * 1000)}))
            mqtt.publish(f"devices/{member_id}/presence", presence(True))
            mqtt.ping()
            while received:
                topic, data = received.pop(0)
                if not data:
                    continue
                try:
                    env = json.loads(data)
                    req = (decrypt_invite(priv, env)
                           if env.get("type") == "kzn-invite-enc" else env)
                    if req.get("auth") == "device-key":
                        # removed / key-update from the user, encrypted
                        # with the device key they sent on approval.
                        if user_key is None:
                            print("auth message before approval", flush=True)
                            mqtt.publish(topic, b"")
                            continue
                        req = decrypt_json(user_key,
                                           json.dumps(req).encode())
                    print(f"got {req.get('type')} from {req.get('fromId')}",
                          flush=True)
                    if req.get("type") == "subscribe":
                        if req.get("nonce") != reply_nonce:
                            print("ignored approval with wrong nonce",
                                  flush=True)
                            mqtt.publish(topic, b"")
                            continue
                        if req.get("deviceKey"):
                            user_key = base64.b64decode(req["deviceKey"])
                    if req.get("type") == "subscribe" and approved_at is None:
                        approved_at = time.time() - start
                        print("approved — removing in 30s", flush=True)
                    mqtt.publish(topic, b"")
                except Exception as e:
                    print(f"bad invite: {e}", flush=True)
            if not stay and removed_at is None and approved_at is not None and elapsed - approved_at >= 30:
                removed_at = elapsed
                # v2.9.5+: removal must be authenticated with our
                # device key inside the invite envelope.
                inner = {"type": "removed", "fromId": member_id}
                auth_env = json.loads(encrypt_json(device_key, inner))
                auth_env["fromId"] = member_id
                auth_env["auth"] = "device-key"
                payload = encrypt_invite(user["pub"], auth_env)
                mqtt.publish(f"invites/{user['memberId']}/{member_id}",
                             payload)
                print(f"{name} sent removal notice", flush=True)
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
        print(f"{name} done", flush=True)


if __name__ == "__main__":
    main()
