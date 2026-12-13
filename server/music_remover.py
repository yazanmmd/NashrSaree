import json
import subprocess
from pathlib import Path
import requests

HF_SPACE_BASE = "https://r3gm-audio-separator.hf.space"


def remove_music_keep_vocals(video_path: Path) -> Path:
    work_dir = video_path.parent
    extracted_wav = work_dir / f"{video_path.stem}_src.wav"
    vocals_mp3 = work_dir / f"{video_path.stem}_vocals.mp3"
    clean_video = work_dir / f"{video_path.stem}_nomusic.mp4"

    try:
        # 1. Extract audio to standard stereo PCM WAV
        proc = subprocess.run(
            [
                "ffmpeg", "-y", "-i", str(video_path),
                "-vn", "-ac", "2", "-ar", "44100", "-c:a", "pcm_s16le",
                str(extracted_wav),
            ],
            capture_output=True,
            text=True,
            timeout=120,
        )
        if proc.returncode != 0 or not extracted_wav.exists():
            raise RuntimeError(f"فشل استخراج الصوت: {proc.stderr[-160:]}")

        # 2. Upload WAV to Gradio AI Vocal Separator
        with open(extracted_wav, "rb") as f:
            up_resp = requests.post(
                f"{HF_SPACE_BASE}/gradio_api/upload",
                files={"files": (extracted_wav.name, f, "audio/wav")},
                headers={"User-Agent": "Mozilla/5.0"},
                timeout=120,
            )
        up_resp.raise_for_status()
        remote_path = up_resp.json()[0]

        # 3. Trigger /sound_separate for vocals only
        payload = {
            "data": [
                {"path": remote_path, "meta": {"_type": "gradio.FileData"}},
                ["vocal"],
                False, False, False, False,
                0.15, 0.7, 0.8, 0.2,
                0.0, 0.0,
                -15, 4.0, 1.0, 100, 0,
                120, 11000,
                0.1, 0.5, 0.25,
                -15, 4.0, 15, 60, 0,
                "MP3",
            ]
        }
        call_resp = requests.post(
            f"{HF_SPACE_BASE}/gradio_api/call/sound_separate",
            json=payload,
            headers={"User-Agent": "Mozilla/5.0"},
            timeout=30,
        )
        call_resp.raise_for_status()
        event_id = call_resp.json()["event_id"]

        # 4. Read SSE stream until complete
        vocals_url = None
        last_event = ""
        with requests.get(
            f"{HF_SPACE_BASE}/gradio_api/call/sound_separate/{event_id}",
            stream=True,
            headers={"User-Agent": "Mozilla/5.0"},
            timeout=240,
        ) as sse:
            sse.raise_for_status()
            for raw_line in sse.iter_lines(decode_unicode=True):
                if not raw_line:
                    continue
                if raw_line.startswith("event:"):
                    last_event = raw_line.split(":", 1)[1].strip()
                elif raw_line.startswith("data:"):
                    data_str = raw_line.split(":", 1)[1].strip()
                    if last_event == "complete":
                        files = json.loads(data_str)[0]
                        for item in files:
                            u = item.get("url", "")
                            p = item.get("path", "")
                            if u.startswith("http"):
                                vocals_url = u
                                break
                            if p:
                                vocals_url = f"{HF_SPACE_BASE}/gradio_api/file={p}"
                                break
                        break
                    elif last_event == "error":
                        raise RuntimeError("فشلت خدمة عزل الموسيقى في معالجة الصوت")

        if not vocals_url:
            raise RuntimeError("لم تصل نتيجة الصوت المعزول")

        # 5. Download clean vocals MP3
        with requests.get(vocals_url, stream=True, timeout=120, headers={"User-Agent": "Mozilla/5.0"}) as r:
            r.raise_for_status()
            with open(vocals_mp3, "wb") as f:
                for chunk in r.iter_content(chunk_size=32768):
                    if chunk:
                        f.write(chunk)

        # 6. Remux original 1080p video + clean vocals (lossless video copy)
        remux = subprocess.run(
            [
                "ffmpeg", "-y",
                "-i", str(video_path),
                "-i", str(vocals_mp3),
                "-c:v", "copy",
                "-c:a", "aac", "-b:a", "192k",
                "-map", "0:v:0", "-map", "1:a:0",
                "-shortest",
                str(clean_video),
            ],
            capture_output=True,
            text=True,
            timeout=120,
        )
        if remux.returncode != 0 or not clean_video.exists():
            raise RuntimeError(f"فشل دمج الفيديو مع الصوت النظيف: {remux.stderr[-160:]}")

        video_path.unlink(missing_ok=True)
        clean_video.rename(video_path)
        return video_path
    finally:
        extracted_wav.unlink(missing_ok=True)
        vocals_mp3.unlink(missing_ok=True)
