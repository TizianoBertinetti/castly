"""
capture_stream.py — graba unos segundos del stream que Castly le sirve al TV y lo analiza:
pistas, saltos de tiempo (PTS/DTS) y desfase entre audio y video. Sirve para entender por qué
un sitio "se reproduce con problemas" sin poder abrir el sitio desde la PC.

Uso: casteá el video (por ejemplo a Kodi), copiá la URL del stream (la muestra el log de Kodi o
el reporte de la TV virtual: http://<celular>:46000/stream.ts?id=...) y:
    python tools/capture_stream.py "http://192.168.0.233:46000/stream.ts?id=...&t=..." --seconds 60

Necesita ffprobe (viene con ffmpeg). Guarda la captura en tools/stream_captures/.
"""
from __future__ import annotations

import argparse
import http.client
import json
import shutil
import subprocess
import sys
import time
import urllib.request
from collections import defaultdict
from datetime import datetime
from pathlib import Path

OUT_DIR = Path(__file__).parent / "stream_captures"


def find_ffprobe() -> str | None:
    found = shutil.which("ffprobe")
    if found:
        return found
    winget = Path.home() / "AppData/Local/Microsoft/WinGet/Packages"
    return next((str(p) for p in winget.glob("Gyan.FFmpeg*/**/ffprobe.exe")), None)


def capture(url: str, seconds: int, dest: Path) -> int:
    req = urllib.request.Request(url, headers={"User-Agent": "Castly-capture/1.0", "getcontentFeatures.dlna.org": "1"})
    total, start, last_print = 0, time.time(), 0.0
    with urllib.request.urlopen(req, timeout=30) as resp, open(dest, "wb") as out:
        print(f"[captura] HTTP {resp.status} {resp.headers.get('Content-Type')}")
        while time.time() - start < seconds:
            try:
                chunk = resp.read1(65536)
            except (OSError, http.client.HTTPException) as e:
                # Ese corte es lo que se quiere diagnosticar: se analiza lo que se llegó a grabar
                print(f"[captura] el stream se cortó: {e!r}")
                break
            if not chunk:
                print("[captura] el servidor cerró el stream")
                break
            out.write(chunk)
            total += len(chunk)
            elapsed = time.time() - start
            if elapsed - last_print >= 5:
                print(f"[captura] {elapsed:4.0f}s  {total / 1e6:6.1f} MB  {total * 8 / 1000 / elapsed:6.0f} kbit/s")
                last_print = elapsed
    return total


def analyze(ffprobe: str, path: Path) -> dict:
    result = subprocess.run([ffprobe, "-v", "error", "-show_entries", "stream=index,codec_type,codec_name,sample_rate",
                             "-show_entries", "packet=stream_index,pts_time,dts_time", "-of", "json", str(path)],
                            capture_output=True, text=True)
    data = json.loads(result.stdout or "{}")
    kinds = {s["index"]: s.get("codec_type", "?") for s in data.get("streams", [])}
    times: dict[int, list[float]] = defaultdict(list)
    for p in data.get("packets", []):
        t = p.get("dts_time") or p.get("pts_time")
        if t is not None:
            times[p["stream_index"]].append(float(t))
    report = {"streams": data.get("streams", []), "tracks": {}}
    for idx, ts in times.items():
        jumps = [(round(a, 3), round(b, 3)) for a, b in zip(ts, ts[1:]) if b - a > 3 or b - a < -0.5]
        report["tracks"][f"{idx}:{kinds.get(idx)}"] = {
            "packets": len(ts), "first": round(ts[0], 3), "last": round(ts[-1], 3), "jumps": jumps[:20], "jump_count": len(jumps)}
    starts = {kinds.get(i): ts[0] for i, ts in times.items() if ts}
    if "video" in starts and "audio" in starts:
        report["audio_minus_video_start_s"] = round(starts["audio"] - starts["video"], 3)
    report["ffprobe_errors"] = result.stderr.strip().splitlines()[:20]
    return report


def main() -> None:
    ap = argparse.ArgumentParser(description="Graba y analiza el stream de Castly")
    ap.add_argument("url")
    ap.add_argument("--seconds", type=int, default=60)
    args = ap.parse_args()
    ffprobe = find_ffprobe()
    if not ffprobe:
        sys.exit("No encontré ffprobe (instalá ffmpeg: winget install Gyan.FFmpeg)")
    OUT_DIR.mkdir(exist_ok=True)
    dest = OUT_DIR / f"{datetime.now():%Y%m%d_%H%M%S}.ts"
    size = capture(args.url, args.seconds, dest)
    print(f"[captura] {size / 1e6:.1f} MB en {dest}")
    report = analyze(ffprobe, dest)
    dest.with_suffix(".json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    for track, info in report["tracks"].items():
        print(f"[análisis] {track}: {info['packets']} paquetes, {info['first']}s -> {info['last']}s, saltos={info['jump_count']} {info['jumps'][:5]}")
    if "audio_minus_video_start_s" in report:
        print(f"[análisis] el audio arranca {report['audio_minus_video_start_s']} s respecto del video")
    for line in report["ffprobe_errors"][:5]:
        print(f"[ffprobe] {line}")


if __name__ == "__main__":
    main()
