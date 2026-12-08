import json
import os
import queue
import re
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Dict, List

from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import HTMLResponse
from pydantic import BaseModel

from downloader import download_clip
from music_remover import remove_music_keep_vocals
from publisher import publish_instagram, publish_tiktok, publish_youtube

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = Path(os.getenv("DATA_DIR", str(BASE_DIR / "data")))
CLIPS_DIR = DATA_DIR / "clips"
CONFIG_FILE = DATA_DIR / "config.json"
ACCESS_CODE = os.getenv("ACCESS_CODE", "Teletabez")

DATA_DIR.mkdir(parents=True, exist_ok=True)
CLIPS_DIR.mkdir(parents=True, exist_ok=True)

app = FastAPI(title="NashrSaree iOS Server")

URL_PATTERN = re.compile(r"""https?://[^\s"'<>]+""")

DEFAULT_CONFIG: Dict[str, Any] = {
    "remove_music": True,
    "target_youtube": True,
    "target_instagram": False,
    "target_tiktok": False,
    "default_hashtags": "#shorts #reels #fyp",
    "yt_client_id": "",
    "yt_client_secret": "",
    "yt_refresh_token": "",
    "yt_privacy": "public",
    "ig_account_id": "",
    "ig_access_token": "",
    "tt_access_token": "",
    "tt_direct_post": False,
}

jobs_lock = threading.Lock()
jobs_list: List[Dict[str, Any]] = []
work_queue: "queue.Queue[Dict[str, Any]]" = queue.Queue()


def load_config() -> Dict[str, Any]:
    cfg = dict(DEFAULT_CONFIG)
    if CONFIG_FILE.exists():
        try:
            cfg.update(json.loads(CONFIG_FILE.read_text(encoding="utf-8")))
        except Exception:
            pass
    # Also allow env var overrides (great for Render free tier persistence!)
    env_map = {
        "YT_CLIENT_ID": "yt_client_id",
        "YT_CLIENT_SECRET": "yt_client_secret",
        "YT_REFRESH_TOKEN": "yt_refresh_token",
        "IG_ACCOUNT_ID": "ig_account_id",
        "IG_ACCESS_TOKEN": "ig_access_token",
        "TT_ACCESS_TOKEN": "tt_access_token",
    }
    for env_k, cfg_k in env_map.items():
        val = os.getenv(env_k, "").strip()
        if val and not cfg.get(cfg_k):
            cfg[cfg_k] = val
    return cfg


def save_config(cfg: Dict[str, Any]) -> None:
    CONFIG_FILE.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")


def check_access(code: str | None) -> None:
    if (code or "").strip() != ACCESS_CODE:
        raise HTTPException(status_code=401, detail="رمز الدخول غير صحيح")


def update_job(job_id: str, **kwargs: Any) -> None:
    with jobs_lock:
        for job in jobs_list:
            if job["id"] == job_id:
                job.update(kwargs)
                break


def worker_loop() -> None:
    while True:
        task = work_queue.get()
        job_id = task["id"]
        url = task["url"]
        try:
            cfg = load_config()
            update_job(job_id, status="جاري تحميل المقطع بجودة 1080p HD...", state="running")
            video_path, title = download_clip(url, CLIPS_DIR)

            if cfg.get("remove_music", True):
                update_job(job_id, status="جاري إزالة الموسيقى وإبقاء الكلام فقط...")
                video_path = remove_music_keep_vocals(video_path)

            hashtags = cfg.get("default_hashtags", "").strip()
            caption = f"{title}\n\n{hashtags}".strip() if title else hashtags

            logs: List[str] = []
            if cfg.get("target_youtube"):
                try:
                    update_job(job_id, status="جاري النشر على يوتيوب شورتس...")
                    logs.append(publish_youtube(cfg, video_path, caption))
                except Exception as e:
                    logs.append(f"يوتيوب ✗: {e}")

            if cfg.get("target_instagram"):
                try:
                    update_job(job_id, status="جاري النشر على إنستغرام ريلز...")
                    logs.append(publish_instagram(cfg, video_path, caption))
                except Exception as e:
                    logs.append(f"إنستغرام ✗: {e}")

            if cfg.get("target_tiktok"):
                try:
                    update_job(job_id, status="جاري النشر على تيك توك...")
                    logs.append(publish_tiktok(cfg, video_path, caption))
                except Exception as e:
                    logs.append(f"تيك توك ✗: {e}")

            if not logs:
                logs.append("تم التحميل فقط (اختر منصة واحدة على الأقل من الإعدادات)")

            update_job(
                job_id,
                state="done",
                status="اكتملت العملية ✓",
                logs=logs,
                title=title or video_path.name,
            )
            # Clean up file after publishing to keep free-tier disk clean
            try:
                video_path.unlink(missing_ok=True)
            except Exception:
                pass
        except Exception as e:
            update_job(job_id, state="error", status=f"فشل: {e}", logs=[str(e)])
        finally:
            work_queue.task_done()


threading.Thread(target=worker_loop, daemon=True).start()


class SharePayload(BaseModel):
    url: str
    code: str | None = None


class VerifyPayload(BaseModel):
    code: str


@app.get("/", response_class=HTMLResponse)
def home() -> HTMLResponse:
    html_file = BASE_DIR / "index.html"
    return HTMLResponse(html_file.read_text(encoding="utf-8"))


@app.get("/health")
def health() -> Dict[str, str]:
    return {"status": "ok"}


@app.post("/api/verify")
def verify_code(body: VerifyPayload) -> Dict[str, bool]:
    check_access(body.code)
    return {"ok": True}


@app.get("/api/settings")
def get_settings(x_access_code: str | None = Header(default=None)) -> Dict[str, Any]:
    check_access(x_access_code)
    return load_config()


@app.post("/api/settings")
def post_settings(payload: Dict[str, Any], x_access_code: str | None = Header(default=None)) -> Dict[str, Any]:
    check_access(x_access_code)
    cfg = load_config()
    for k in DEFAULT_CONFIG.keys():
        if k in payload:
            cfg[k] = payload[k]
    save_config(cfg)
    return {"ok": True}


@app.post("/api/share")
def share_clip(payload: SharePayload, x_access_code: str | None = Header(default=None)) -> Dict[str, Any]:
    check_access(payload.code or x_access_code)
    match = URL_PATTERN.search(payload.url or "")
    if not match:
        raise HTTPException(status_code=400, detail="لم يتم العثور على رابط صالح")

    clean_url = match.group(0).rstrip(".,)]")
    job = {
        "id": uuid.uuid4().hex[:8],
        "url": clean_url,
        "title": "",
        "state": "queued",
        "status": "في الانتظار...",
        "logs": [],
        "created_at": time.strftime("%H:%M:%S"),
    }
    with jobs_lock:
        jobs_list.insert(0, job)
        del jobs_list[25:]
    work_queue.put({"id": job["id"], "url": clean_url})
    return {"ok": True, "job_id": job["id"], "message": "بدأ التحميل والنشر في الخلفية!"}


@app.get("/api/jobs")
def list_jobs(x_access_code: str | None = Header(default=None)) -> List[Dict[str, Any]]:
    check_access(x_access_code)
    with jobs_lock:
        return list(jobs_list)
