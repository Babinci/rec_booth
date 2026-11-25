"""Generate a test "beat" with sharp, irregularly spaced noise bursts so alignment can be measured exactly.

usage: make_test_beat.py out.wav [seconds] [rate] [seed] [bed tone Hz]
Also writes out.wav.json with the burst positions in seconds.
"""
import json
import math
import random
import struct
import sys
import wave

out = sys.argv[1]
seconds = float(sys.argv[2]) if len(sys.argv) > 2 else 24.0
rate = int(sys.argv[3]) if len(sys.argv) > 3 else 44100

seed = int(sys.argv[4]) if len(sys.argv) > 4 else 42
tone = float(sys.argv[5]) if len(sys.argv) > 5 else 110.0
rnd = random.Random(seed)
n = int(seconds * rate)
x = [0.0] * n
# quiet bed so the file is never digital silence
for i in range(n):
    x[i] = 0.02 * math.sin(2 * math.pi * tone * i / rate)
bursts = []
t = 0.75
while t < seconds - 1.0:
    bursts.append(round(t, 6))
    start = int(round(t * rate))
    length = int(0.012 * rate)
    for i in range(length):
        w = 0.5 - 0.5 * math.cos(2 * math.pi * i / (length - 1))
        x[start + i] += 0.7 * w * (rnd.random() * 2 - 1)
    t += rnd.choice([0.41, 0.53, 0.67, 0.79])

with wave.open(out, "wb") as w:
    w.setnchannels(2)
    w.setsampwidth(2)
    w.setframerate(rate)
    frames = bytearray()
    for v in x:
        s = int(max(-1.0, min(1.0, v)) * 32767)
        frames += struct.pack("<hh", s, s)
    w.writeframes(bytes(frames))
json.dump({"rate": rate, "seconds": seconds, "bursts": bursts}, open(out + ".json", "w"))
print(f"{out}: {seconds}s @ {rate} Hz, {len(bursts)} bursts")
