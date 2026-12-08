import os
import subprocess
import time
from pathlib import Path
from typing import Tuple
import requests


MOBILE_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"
)


def download_clip(url: str, out_dir: Path, cookies_path: Path | None = None) -> Tuple[Path, str]:
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d_%H%M%S")
    base_name = f"clip_{stamp}"
    clean_url = url.strip()

    # Fast HD path for TikTok
    if "tiktok.com" in clean_url.lower():
        try:
            r = requests.get(
                "https://www.tikwm.com/api/",
                params={"url": clean_url, "hd": "1"},
                headers={"User-Agent": MOBILE_UA},
                timeout=15,
            )
            payload = r.json()
            if payload.get("code") == 0:
                data = payload.get("data") or {}
                hd_url = data.get("hdplay")
                if hd_url:
                    out_file = out_dir / f"{base_name}.mp4"
                    with requests.get(hd_url, stream=True, timeout=60, headers={"User-Agent": MOBILE_UA}) as resp:
                        resp.raise_for_status()
                        with open(out_file, "wb") as f:
                            for chunk in resp.iter_content(chunk_size=32768):
                                if chunk:
                                    f.write(chunk)
                    return out_file, (data.get("title") or "").strip()
        except Exception:
            pass

    # Standard Full HD 1080p path via yt-dlp + ffmpeg
    template = str(out_dir / f"{base_name}.%(ext)s")
    cmd = [
        "yt-dlp",
        "-f", "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/b[ext=mp4]/b",
        "-S", "res:1080,vcodec:h264,acodec:m4a",
        "--merge-output-format", "mp4",
        "--no-playlist",
        "--no-mtime",
        "--user-agent", MOBILE_UA,
        "-o", template,
    ]
    if cookies_path and cookies_path.exists() and cookies_path.stat().st_size > 20:
        cmd.extend(["--cookies", str(cookies_path)])
    cmd.append(clean_url)

    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=240)
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "yt-dlp failed").strip()
        raise RuntimeError(err[-280:])

    matches = sorted(
        [p for p in out_dir.glob(f"{base_name}.*") if p.is_file() and p.stat().st_size > 0],
        key=lambda p: p.stat().st_mtime,
        reverse=True,
    )
    if not matches:
        raise RuntimeError("لم يتم العثور على ملف الفيديو بعد التحميل")

    # Fetch title best-effort
    title = ""
    try:
        t_proc = subprocess.run(
            ["yt-dlp", "--get-title", "--no-playlist", clean_url],
            capture_output=True,
            text=True,
            timeout=20,
        )
        if t_proc.returncode == 0:
            title = t_proc.stdout.strip().splitlines()[0] if t_proc.stdout.strip() else ""
    except Exception:
        pass

    return matches[0], title
