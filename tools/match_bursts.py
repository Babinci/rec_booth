"""Find the noise bursts of a make_test_beat.py signal inside a recording and report how they line up.

usage: match_bursts.py recording.wav reference.wav.json [--from SEC] [--to SEC]

Bursts are aligned by their gap pattern, then a line is fitted, so a constant clock-rate
difference is reported separately from jitter.
A dropout or inserted silence in the recording shows up as a gap that differs from the reference.
"""
import array
import json
import subprocess
import sys

path, ref_path = sys.argv[1], sys.argv[2]
t_from = float(sys.argv[sys.argv.index("--from") + 1]) if "--from" in sys.argv else 0.0
t_to = float(sys.argv[sys.argv.index("--to") + 1]) if "--to" in sys.argv else 1e9
RATE = 48000
raw = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", str(RATE), "-f", "s16le", "-"], capture_output=True, check=True).stdout
x = array.array("h")
x.frombytes(raw[: len(raw) // 2 * 2])
n = len(x)
BLOCK = 24  # 0.5 ms
env = [max(max(x[i:i + BLOCK]), -min(x[i:i + BLOCK])) for i in range(0, n - BLOCK, BLOCK)]
peak = max(env) or 1
thr = peak * 0.3
onsets = []
quiet = 10 ** 9
for i, e in enumerate(env):
    if e >= thr:
        if quiet >= 200:  # 100 ms of quiet before it
            onsets.append(i * BLOCK / RATE)
        quiet = 0
    else:
        quiet += 1
onsets = [t for t in onsets if t_from <= t <= t_to]
ref = json.load(open(ref_path))["bursts"]
print(f"{path}: {n / RATE:.2f}s, peak {peak / 32768:.2f}, {len(onsets)} bursts found")
if len(onsets) < 3:
    sys.exit("too few bursts to match")

# Align by the pattern of gaps between bursts, so a constant clock-rate difference does not matter.
rgap = [round(b - a, 2) for a, b in zip(ref, ref[1:])]
dgap = [b - a for a, b in zip(onsets, onsets[1:])]
best = (-1, 0)
for k in range(len(rgap) - len(dgap) + 1):
    hits = sum(1 for i, g in enumerate(dgap) if abs(g - rgap[k + i]) < 0.008)
    if hits > best[0]:
        best = (hits, k)
hits, k = best
if k + len(onsets) > len(ref) or hits < len(dgap) * 0.5:
    sys.exit(f"could not align: best {hits}/{len(dgap)} gaps")
pairs = [(ref[k + i], t) for i, t in enumerate(onsets)]
qm = sum(q for q, _ in pairs) / len(pairs)
tm = sum(t for _, t in pairs) / len(pairs)
b = sum((q - qm) * (t - tm) for q, t in pairs) / sum((q - qm) ** 2 for q, _ in pairs)
a = tm - b * qm
res = [t - (a + b * q) for q, t in pairs]
sd = (sum(d * d for d in res) / len(res)) ** 0.5
bad = [(round(onsets[i], 2), round((g - rgap[k + i]) * 1000, 1)) for i, g in enumerate(dgap) if abs(g - rgap[k + i]) >= 0.008]
print(f"aligned to reference bursts {ref[k]:.2f}..{ref[k + len(onsets) - 1]:.2f}s: {hits}/{len(dgap)} gaps equal to the reference within 8 ms")
print(f"reference t=0 lands at {a * 1000:.2f} ms in the recording; clock rate {(b - 1) * 1e6:+.0f} ppm")
print(f"residual after linear fit: sd {sd * 1000:.2f} ms, max {max(abs(d) for d in res) * 1000:.2f} ms")
print(f"gaps that differ (time in recording, ms error): {bad if bad else 'none'}")
