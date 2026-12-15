#!/usr/bin/env python3
"""Emulate 10 people on a broker and collect their EzyLocShare links.

Usage: emulate_ten.py [host] [port] [minutes]
Defaults: broker.emqx.io 8883 60  (TLS is used automatically on 8883)

Spawns one emulate_one.py per person (each auto-accepts whoever adds
them), waits for every one-time link file, then prints all 10 links
and also writes them to /tmp/emulate-ten-links.txt (chmod 600).
The people keep moving until the minutes run out or this is stopped.
"""
import os
import subprocess
import sys
import time

PEOPLE = [
    ("Aung", "Yangon", 16.8409, 96.1735),
    ("Su", "Mandalay", 21.9588, 96.0891),
    ("Min", "Naypyidaw", 19.7633, 96.0785),
    ("Nok", "Bangkok", 13.7563, 100.5018),
    ("Arthit", "Chiang Mai", 18.7883, 98.9853),
    ("Thiri", "Yangon (south)", 16.7700, 96.1700),
    ("Zaw", "Taunggyi", 20.7892, 97.0378),
    ("May", "Bago", 17.3357, 96.4814),
    ("Khin", "Monywa", 22.1066, 95.1337),
    ("Ei", "Mawlamyine", 16.4905, 97.6278),
]


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "broker.emqx.io"
    port = sys.argv[2] if len(sys.argv) > 2 else "8883"
    minutes = sys.argv[3] if len(sys.argv) > 3 else "60"
    here = os.path.dirname(os.path.abspath(__file__))
    procs = []
    for i, (name, city, lat, lng) in enumerate(PEOPLE, 1):
        link_file = f"/tmp/emulate-ten-{i}-{name.lower()}-link.txt"
        if os.path.exists(link_file):
            os.remove(link_file)
        env = dict(os.environ, LC_HOST=host, LC_CONNECT=host, LC_PORT=port,
                   LC_LAT=str(lat), LC_LNG=str(lng), LC_LINK_FILE=link_file)
        log = open(f"/tmp/emulate-ten-{i}-{name.lower()}.log", "w")
        procs.append((name, city, link_file, subprocess.Popen(
            [sys.executable, os.path.join(here, "emulate_one.py"),
             name, minutes], env=env, stdout=log, stderr=subprocess.STDOUT)))

    deadline = time.time() + 30
    links = []
    for i, (name, city, link_file, proc) in enumerate(procs, 1):
        while time.time() < deadline and not os.path.exists(link_file):
            if proc.poll() is not None:
                break
            time.sleep(0.2)
        link = ""
        if os.path.exists(link_file):
            link = open(link_file).read().strip()
        links.append(f"{i}. {name} — {city}\n{link or '(no link — check log)'}")

    out = "\n\n".join(links) + "\n"
    with open("/tmp/emulate-ten-links.txt", "w") as f:
        f.write(out)
    os.chmod("/tmp/emulate-ten-links.txt", 0o600)
    print(out, flush=True)
    print(f"10 people online on {host}:{port} for {minutes} minutes.",
          flush=True)
    try:
        for _, _, _, proc in procs:
            proc.wait()
    except KeyboardInterrupt:
        for _, _, _, proc in procs:
            proc.terminate()


if __name__ == "__main__":
    main()
