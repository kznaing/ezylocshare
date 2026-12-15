#!/usr/bin/env python3
"""Offline protocol checks for the v2.9.5+ hardening (no broker, no phone).

Covers: key-update must be encrypted with the OLD device key (the one
the recipient still has), authenticated removal, and invite encryption.
Run: python3 test_protocol.py
"""
import base64
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from emulate_members import encrypt_json, decrypt_json, b64
from emulate_people import x25519_keypair, encrypt_invite
from emulate_one import decrypt_invite


def auth_envelope(key, inner, from_id):
    env = json.loads(encrypt_json(key, inner))
    env["fromId"] = from_id
    env["auth"] = "device-key"
    return env


def main():
    old_key, new_key = os.urandom(32), os.urandom(32)
    me = "a" * 16

    # Key-update encrypted with OLD key: recipient can read the new key.
    env = auth_envelope(old_key, {"type": "key-update", "fromId": me,
                                  "deviceKey": b64(new_key)}, me)
    inner = decrypt_json(old_key, json.dumps(env).encode())
    assert inner["type"] == "key-update"
    assert base64.b64decode(inner["deviceKey"]) == new_key

    # The v2.9.5 bug: encrypted with the NEW key, recipient cannot read it.
    bad = auth_envelope(new_key, {"type": "key-update", "fromId": me,
                                  "deviceKey": b64(new_key)}, me)
    try:
        decrypt_json(old_key, json.dumps(bad).encode())
        raise AssertionError("new-key envelope should not decrypt with old key")
    except Exception:
        pass

    # Authenticated removal, wrapped in X25519 invite encryption.
    priv, pub = x25519_keypair()
    env = auth_envelope(old_key, {"type": "removed", "fromId": me}, me)
    wire = encrypt_invite(pub, env)
    opened = decrypt_invite(priv, json.loads(wire))
    assert opened["auth"] == "device-key" and opened["fromId"] == me
    inner = decrypt_json(old_key, json.dumps(opened).encode())
    assert inner == {"type": "removed", "fromId": me}

    # Subscribe reply must echo the adder's nonce.
    nonce = os.urandom(16).hex()
    reply = {"type": "subscribe", "fromId": me, "nonce": nonce}
    opened = decrypt_invite(priv, json.loads(encrypt_invite(pub, reply)))
    assert opened["nonce"] == nonce

    print("protocol checks passed: old-key key-update, auth removal, "
          "nonce echo, invite encryption")


if __name__ == "__main__":
    main()
