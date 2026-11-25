"""Null test: how closely does file B match file A after the best single gain?

usage: null_test.py a.wav b.wav
Compares the overlapping part sample by sample (48 kHz stereo float), ignoring samples where either
file sits at full scale (a clipped render cannot null). Also reports the lag with the best match
within +-50 samples, so a position error shows up as a non-zero lag.
"""
import array
import math
import subprocess
import sys


def load(p):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", p, "-ac", "2", "-ar", "48000", "-f", "f32le", "-"], capture_output=True, check=True).stdout
    a = array.array("f")
    a.frombytes(raw[: len(raw) // 4 * 4])
    return a


a, b = load(sys.argv[1]), load(sys.argv[2])
n = min(len(a), len(b))
print(f"A {len(a) / 96000:.3f}s  B {len(b) / 96000:.3f}s  comparing {n / 96000:.3f}s")


def fit(lag):
    saa = sab = sbb = 0.0
    cnt = 0
    lo, hi = max(0, -lag * 2), min(n, n - lag * 2)
    for i in range(lo, hi):
        x, y = a[i], b[i + lag * 2]
        if abs(x) > 0.985 or abs(y) > 0.985:
            continue
        saa += x * x; sab += x * y; sbb += y * y; cnt += 1
    g = sab / saa if saa else 0.0
    err = sbb - 2 * g * sab + g * g * saa
    return g, err, sbb, cnt


step = 7
best = None
for lag in range(-50, 51):  # coarse search on a decimated set would be faster; this is fine for a minute of audio
    saa = sab = sbb = 0.0
    lo, hi = max(0, -lag * 2), min(n, n - lag * 2)
    for i in range(lo, hi, step * 2):
        x, y = a[i], b[i + lag * 2]
        saa += x * x; sab += x * y; sbb += y * y
    c = sab / math.sqrt(saa * sbb) if saa and sbb else 0.0
    if best is None or c > best[0]:
        best = (c, lag)
print(f"best lag {best[1]} samples (correlation {best[0]:.6f})")
g, err, sbb, cnt = fit(best[1])
print(f"gain B/A {20 * math.log10(abs(g)):+.3f} dB; residual {10 * math.log10(max(err, 1e-30) / sbb):.1f} dB relative to B "
      f"({cnt / 2 / 48000:.2f}s of unclipped samples)")
