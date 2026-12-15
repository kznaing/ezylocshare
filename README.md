# EzyLocShare

Live location sharing for Android over MQTT — no account, no central
server required. People add each other by scanning a one-time QR code
(or pasting a share link), approve each other, and then see each
other's live location on a map. Sharing is always on until either
side removes the other.

- Package: `app.ezylocshare.android`
- Burmese by default, English toggle
- End-to-end encrypted: location/presence payloads are AES-256-GCM
  encrypted under a per-device key; invite/control messages are
  X25519-encrypted (native on Android 13+, pure-Kotlin fallback below).
  The broker only sees ciphertext and metadata.
- One-time dynamic QR/share links (`ezylocshare://add?d=…`): fresh
  token per code, burned on use, approval required, two-way sharing.
- Works with any MQTT 3.1.1 broker, plain or TLS (default port 8883).
  The server/port are configurable in the app; a fresh install adopts
  the server from the first person you add.
- Password-encrypted backup/restore of identity + people.

## Download

Signed release APK: [`releases/EzyLocShare-v2.9.12.apk`](releases/EzyLocShare-v2.9.12.apk)
(also attached to the GitHub release).

## Build the app

```
./gradlew assembleRelease
```

Release signing is read from `signing/keystore.properties` if present
(not in this repo). Without it the release build is unsigned; use
`assembleDebug` for a quick test build.

## Broker (server/)

A standalone MQTT 3.1.1 broker in pure Rust, zero crates, single
binary (~358 KB). Event-driven: single thread, epoll loop over
non-blocking sockets; tested with 3,000 idle connections at 3.2 MB
RSS. Supports CONNECT/Last Will, SUBSCRIBE/UNSUBSCRIBE, PUBLISH
QoS 0/1, retained messages, `+`/`#` wildcards, keep-alive.

```
cd server && cargo build --release
./target/release/location-mqtt-broker --bind 0.0.0.0 --port 18883
```

Note: the broker itself is plain TCP with no auth — put it behind TLS
(or use a public TLS broker such as `broker.emqx.io:8883`) if the
metadata matters. Payloads stay end-to-end encrypted either way.

## Tools (tools/)

Python emulators for testing without a second phone:
`emulate_one.py` (one moving person, prints a one-time add link),
`emulate_ten.py` (10 people in different cities),
`add_then_remove.py`, and `test_protocol.py` (offline protocol checks).
