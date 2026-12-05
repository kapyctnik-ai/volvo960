# /// script
# requires-python = ">=3.10"
# dependencies = ["numpy", "matplotlib"]
# ///
"""Turn a 960-Dash recording into pictures a person (or Claude) can read.

    uv run tools/analyze_recording.py rec-20261205-174000.zip [--tyre-m 1.993] [--out DIR]

The zip (or the unpacked folder) holds audio.wav and telemetry.csv on one
timeline. This writes:

  overview.png      spectrogram 0-4 kHz with speed, rpm and markers under it
  wheel_orders.png  the same sound re-scaled to multiples of wheel rotation:
                    anything that turns with a wheel (bearing, CV joint, brake
                    rub, tyre) becomes a horizontal line here, whatever the speed
  engine_orders.png the same against engine rotation: belt, pulleys, alternator,
                    anything driven by the crank lines up here instead
  markers/*.png     a close spectrogram of a few seconds around every marker
  summary.txt       which of the two the noise follows better, in numbers

The idea is the standard one from NVH work: a defect has a fixed number of
events per revolution of whatever it lives on, so its frequency divided by that
part's rotation rate stays constant. A worn wheel bearing at 60 and at 90 km/h
sits at the same wheel order; at the same speed in two different gears it
does not move, while an engine noise jumps.
"""

from __future__ import annotations

import argparse
import csv
import io
import json
import sys
import wave
import zipfile
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402

FMAX = 4000.0  # Hz; squeaks, hums and bearing roar all live below this
NFFT = 4096
HOP = 1024


def load(src: Path) -> tuple[np.ndarray, int, list[dict], dict]:
    if src.is_dir():
        files = {p.name: p.read_bytes() for p in src.iterdir() if p.is_file()}
    else:
        with zipfile.ZipFile(src) as z:
            files = {Path(n).name: z.read(n) for n in z.namelist() if not n.endswith("/")}
    raw = files["audio.wav"]
    # The header may be stale if the app was killed: trust the bytes, not it.
    with wave.open(io.BytesIO(raw[:44] + b"\0\0"), "rb") as w:
        rate = w.getframerate()
    pcm = np.frombuffer(raw[44:len(raw) - (len(raw) - 44) % 2], dtype="<i2").astype(np.float32) / 32768.0
    rows = list(csv.DictReader(io.StringIO(files["telemetry.csv"].decode())))
    meta = json.loads(files.get("meta.json", b"{}") or b"{}")
    return pcm, rate, rows, meta


def col(rows: list[dict], name: str) -> tuple[np.ndarray, np.ndarray]:
    t, v = [], []
    for r in rows:
        if r.get(name):
            t.append(float(r["t_s"]))
            v.append(float(r[name]))
    return np.array(t), np.array(v)


def stft(x: np.ndarray, rate: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    win = np.hanning(NFFT).astype(np.float32)
    n = max(0, 1 + (len(x) - NFFT) // HOP)
    frames = np.lib.stride_tricks.as_strided(x, (n, NFFT), (x.strides[0] * HOP, x.strides[0]))
    spec = np.abs(np.fft.rfft(frames * win, axis=1)) ** 2
    freqs = np.fft.rfftfreq(NFFT, 1 / rate)
    times = (np.arange(n) * HOP + NFFT / 2) / rate
    keep = freqs <= FMAX
    return times, freqs[keep], 10 * np.log10(spec[:, keep] + 1e-12)


def order_map(times, freqs, db, t_ref, hz_ref, max_order, bins=400):
    """Re-grid the spectrogram from Hz to multiples of a rotation rate."""
    rate = np.interp(times, t_ref, hz_ref, left=np.nan, right=np.nan) if len(t_ref) else np.full_like(times, np.nan)
    orders = np.linspace(0.5, max_order, bins)
    out = np.full((len(times), bins), np.nan)
    for i, r in enumerate(rate):
        if not np.isfinite(r) or r < 0.5:
            continue
        out[i] = np.interp(orders * r, freqs, db[i], left=np.nan, right=np.nan)
    return orders, out


def markers(rows):
    return [(float(r["t_s"]), int(r["marker"])) for r in rows if r.get("marker")]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("recording", type=Path)
    ap.add_argument("--tyre-m", type=float, default=None, help="rolling circumference, metres")
    ap.add_argument("--out", type=Path, default=None)
    a = ap.parse_args()

    pcm, rate, rows, meta = load(a.recording)
    out = a.out or a.recording.with_suffix("").with_name(a.recording.stem + "-analysis")
    out.mkdir(parents=True, exist_ok=True)
    circ = a.tyre_m or meta.get("wheel_circumference_m", 1.993)

    times, freqs, db = stft(pcm, rate)
    vmin, vmax = np.percentile(db, 5), np.percentile(db, 99.5)
    ts, speed = col(rows, "speed_kmh")
    tr, rpm = col(rows, "rpm")
    wheel_hz = speed / 3.6 / circ
    marks = markers(rows)

    # Overview
    fig, (ax, ax2) = plt.subplots(2, 1, figsize=(16, 9), sharex=True, gridspec_kw={"height_ratios": [3, 1]})
    ax.pcolormesh(times, freqs, db.T, shading="auto", cmap="magma", vmin=vmin, vmax=vmax)
    ax.set_ylabel("Hz")
    ax.set_title(f"{a.recording.name}: spectrogram, {rate} Hz, source {meta.get('audio_source', '?')}")
    ax2.plot(ts, speed, label="km/h")
    ax2b = ax2.twinx()
    ax2b.plot(tr, rpm, color="tab:orange", label="rpm")
    ax2.set_ylabel("km/h")
    ax2b.set_ylabel("rpm")
    ax2.set_xlabel("s")
    for t, n in marks:
        for x in (ax, ax2):
            x.axvline(t, color="cyan", lw=1)
        ax.text(t, FMAX * 0.97, f" M{n}", color="cyan", va="top")
    fig.tight_layout()
    fig.savefig(out / "overview.png", dpi=110)
    plt.close(fig)

    # Order maps
    summary = []
    for name, t_ref, hz, max_order in (
        ("wheel", ts, wheel_hz, 400.0),
        ("engine", tr, rpm / 60.0, 60.0),
    ):
        orders, om = order_map(times, freqs, db, t_ref, hz, max_order)
        if not np.isfinite(om).any():
            summary.append(f"{name}: no {name} rotation data, skipped")
            continue
        fig, ax = plt.subplots(figsize=(16, 7))
        ax.pcolormesh(times, orders, np.nan_to_num(om, nan=vmin).T, shading="auto", cmap="magma", vmin=vmin, vmax=vmax)
        ax.set_ylabel(f"order (× {name} rotation)")
        ax.set_xlabel("s")
        ax.set_title(f"{name} orders: a line that stays flat while speed changes rotates with the {name}")
        for t, n in marks:
            ax.axvline(t, color="cyan", lw=1)
        fig.tight_layout()
        fig.savefig(out / f"{name}_orders.png", dpi=110)
        plt.close(fig)
        # How "line-like" the strongest order is: peak prominence of the time-averaged order spectrum.
        valid = np.isfinite(om).sum(axis=0) > 0.3 * len(times)
        if valid.any():
            mean = np.nanmean(om[:, valid], axis=0)
            o = orders[valid]
            k = int(np.argmax(mean - np.median(mean)))
            summary.append(
                f"{name}: strongest steady order {o[k]:.1f}x, {mean[k] - np.median(mean):.1f} dB above the median"
            )

    # Close-ups around markers
    if marks:
        (out / "markers").mkdir(exist_ok=True)
    for t, n in marks:
        sel = (times > t - 4) & (times < t + 4)
        if not sel.any():
            continue
        fig, ax = plt.subplots(figsize=(10, 6))
        ax.pcolormesh(times[sel], freqs, db[sel].T, shading="auto", cmap="magma", vmin=vmin, vmax=vmax)
        sp = np.interp(t, ts, speed) if len(ts) else float("nan")
        rp = np.interp(t, tr, rpm) if len(tr) else float("nan")
        ax.set_title(f"Marker {n} at {t:.1f} s: {sp:.0f} km/h, {rp:.0f} rpm, wheel {sp / 3.6 / circ:.2f} Hz")
        ax.axvline(t, color="cyan")
        ax.set_ylabel("Hz")
        fig.tight_layout()
        fig.savefig(out / "markers" / f"M{n}.png", dpi=110)
        plt.close(fig)

    # Envelope spectrum on steady stretches: a worn bearing often shows as a
    # hum whose loudness pulses once per wheel turn, which a plain spectrogram
    # hides. Band-limit, take the envelope, look for that pulse rate.
    if len(ts) > 5:
        spec = np.fft.rfft(pcm)
        f = np.fft.rfftfreq(len(pcm), 1 / rate)
        spec[(f < 80) | (f > FMAX)] = 0
        analytic = np.fft.irfft(spec, len(pcm))
        env = np.abs(analytic)
        win = 8.0
        hits_w, hits_e, checked = [], [], 0
        for t0 in np.arange(0, len(pcm) / rate - win, win / 2):
            m = (ts >= t0) & (ts <= t0 + win)
            if m.sum() < 3 or speed[m].min() < 15 or np.ptp(speed[m]) > 2:
                continue
            seg = env[int(t0 * rate):int((t0 + win) * rate)]
            seg = seg[:: rate // 1000] - seg[:: rate // 1000].mean()
            es = np.abs(np.fft.rfft(seg * np.hanning(len(seg))))
            ef = np.fft.rfftfreq(len(seg), 1 / 1000)
            base = np.median(es[(ef > 1) & (ef < 60)]) + 1e-12
            def peak(hz):
                k = np.argmin(np.abs(ef - hz)); return es[max(k - 1, 0):k + 2].max() / base
            wh = speed[m].mean() / 3.6 / circ
            hits_w.append(max(peak(wh), peak(2 * wh)))
            if len(tr):
                eh = np.interp(t0 + win / 2, tr, rpm) / 60
                hits_e.append(max(peak(eh), peak(eh / 2)))
            checked += 1
        if checked:
            summary.append(
                f"envelope pulsing over {checked} steady stretches: at wheel rate {np.median(hits_w):.1f}x background"
                + (f", at engine rate {np.median(hits_e):.1f}x" if hits_e else "")
                + " (above ~3x is a real pulse)"
            )

    dur = len(pcm) / rate
    head = [
        f"recording: {a.recording.name}",
        f"duration: {dur:.0f} s, telemetry rows: {len(rows)}, markers: {len(marks)}",
        f"speed range: {speed.min():.0f}-{speed.max():.0f} km/h" if len(speed) else "speed: none",
        f"rpm range: {rpm.min():.0f}-{rpm.max():.0f}" if len(rpm) else "rpm: none",
        f"tyre circumference used: {circ} m",
    ]
    (out / "summary.txt").write_text("\n".join(head + summary) + "\n")
    print((out / "summary.txt").read_text())
    print(f"pictures in {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
