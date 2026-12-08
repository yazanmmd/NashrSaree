import time
from pathlib import Path
from typing import Dict, Any
import requests


def publish_youtube(cfg: Dict[str, Any], video_path: Path, caption: str) -> str:
    cid = cfg.get("yt_client_id", "").strip()
    csec = cfg.get("yt_client_secret", "").strip()
    rtok = cfg.get("yt_refresh_token", "").strip()
    if not (cid and csec and rtok):
        raise RuntimeError("حساب يوتيوب غير مربوط")

    tok_resp = requests.post(
        "https://oauth2.googleapis.com/token",
        data={
            "client_id": cid,
            "client_secret": csec,
            "refresh_token": rtok,
            "grant_type": "refresh_token",
        },
        timeout=20,
    )
    if not tok_resp.ok:
        raise RuntimeError(f"فشل تجديد توكن يوتيوب: {tok_resp.text[:160]}")
    access_token = tok_resp.json()["access_token"]

    first_line = (caption.splitlines()[0] if caption.strip() else "فيديو قصير #Shorts").strip()
    title = (first_line if "#shorts" in first_line.lower() else f"{first_line} #Shorts")[:98]
    desc = f"{caption}\n\n#Shorts" if caption.strip() else "#Shorts"

    file_size = video_path.stat().st_size
    init_resp = requests.post(
        "https://www.googleapis.com/upload/youtube/v3/videos",
        params={"uploadType": "resumable", "part": "snippet,status"},
        headers={
            "Authorization": f"Bearer {access_token}",
            "Content-Type": "application/json; charset=UTF-8",
            "X-Upload-Content-Length": str(file_size),
            "X-Upload-Content-Type": "video/mp4",
        },
        json={
            "snippet": {"title": title, "description": desc, "categoryId": "22"},
            "status": {
                "privacyStatus": cfg.get("yt_privacy", "public") or "public",
                "selfDeclaredMadeForKids": False,
            },
        },
        timeout=30,
    )
    if not init_resp.ok or "Location" not in init_resp.headers:
        raise RuntimeError(f"فشل تهيئة رفع يوتيوب: {init_resp.text[:160]}")

    upload_url = init_resp.headers["Location"]
    with open(video_path, "rb") as f:
        put_resp = requests.put(
            upload_url,
            data=f,
            headers={
                "Authorization": f"Bearer {access_token}",
                "Content-Type": "video/mp4",
                "Content-Length": str(file_size),
            },
            timeout=180,
        )
    if not put_resp.ok:
        raise RuntimeError(f"فشل رفع يوتيوب: {put_resp.text[:160]}")
    vid_id = put_resp.json().get("id", "")
    return f"تم النشر على يوتيوب شورتس ✓ ({vid_id})"


def _upload_temp_video(video_path: Path) -> str:
    try:
        with open(video_path, "rb") as f:
            r = requests.post(
                "https://litterbox.catbox.moe/resources/internals/api.php",
                data={"reqtype": "fileupload", "time": "1h"},
                files={"fileToUpload": (video_path.name, f, "video/mp4")},
                timeout=120,
            )
        if r.ok and r.text.strip().startswith("http"):
            return r.text.strip()
    except Exception:
        pass

    with open(video_path, "rb") as f:
        r = requests.post(
            "https://tmpfiles.org/api/v1/upload",
            files={"file": (video_path.name, f, "video/mp4")},
            timeout=120,
        )
    r.raise_for_status()
    raw = r.json()["data"]["url"]
    return raw.replace("tmpfiles.org/", "tmpfiles.org/dl/")


def publish_instagram(cfg: Dict[str, Any], video_path: Path, caption: str) -> str:
    ig_id = cfg.get("ig_account_id", "").strip()
    ig_tok = cfg.get("ig_access_token", "").strip()
    if not (ig_id and ig_tok):
        raise RuntimeError("حساب إنستغرام غير مربوط")

    create_resp = requests.post(
        f"https://graph.facebook.com/v21.0/{ig_id}/media",
        data={
            "media_type": "REELS",
            "upload_type": "resumable",
            "caption": caption[:2100],
            "share_to_feed": "true",
            "access_token": ig_tok,
        },
        timeout=30,
    )
    if not create_resp.ok:
        raise RuntimeError(f"فشل إنشاء ريلز إنستغرام: {create_resp.text[:160]}")
    cj = create_resp.json()
    creation_id = cj.get("id")
    upload_uri = cj.get("uri")
    if not creation_id or not upload_uri:
        raise RuntimeError("لم يرجع إنستغرام رابط الرفع المباشر")

    file_size = video_path.stat().st_size
    with open(video_path, "rb") as f:
        up_resp = requests.post(
            upload_uri,
            data=f,
            headers={
                "Authorization": f"OAuth {ig_tok}",
                "offset": "0",
                "file_size": str(file_size),
                "Content-Type": "application/octet-stream",
            },
            timeout=180,
        )
    if not up_resp.ok:
        raise RuntimeError(f"فشل رفع الفيديو لإنستغرام: {up_resp.text[:160]}")

    for _ in range(60):
        time.sleep(4)
        st = requests.get(
            f"https://graph.facebook.com/v21.0/{creation_id}",
            params={"fields": "status_code,status", "access_token": ig_tok},
            timeout=20,
        ).json()
        code = st.get("status_code")
        if code in ("FINISHED", "PUBLISHED"):
            break
        if code in ("ERROR", "EXPIRED"):
            raise RuntimeError(f"فشلت معالجة إنستغرام: {st.get('status')}")
    else:
        raise RuntimeError("استغرقت معالجة إنستغرام وقتاً طويلاً")

    pub_resp = requests.post(
        f"https://graph.facebook.com/v21.0/{ig_id}/media_publish",
        data={"creation_id": creation_id, "access_token": ig_tok},
        timeout=30,
    )
    if not pub_resp.ok:
        raise RuntimeError(f"فشل نشر إنستغرام: {pub_resp.text[:160]}")
    media_id = pub_resp.json().get("id", "")
    return f"تم النشر على إنستغرام ريلز ✓ ({media_id})"


def publish_tiktok(cfg: Dict[str, Any], video_path: Path, caption: str) -> str:
    tok = cfg.get("tt_access_token", "").strip()
    if not tok:
        raise RuntimeError("حساب تيك توك غير مربوط")

    direct = bool(cfg.get("tt_direct_post", False))
    endpoint = (
        "https://open.tiktokapis.com/v2/post/publish/video/init/"
        if direct
        else "https://open.tiktokapis.com/v2/post/publish/inbox/video/init/"
    )
    size = video_path.stat().st_size
    payload: Dict[str, Any] = {
        "source_info": {
            "source": "FILE_UPLOAD",
            "video_size": size,
            "chunk_size": size,
            "total_chunk_count": 1,
        }
    }
    if direct:
        payload["post_info"] = {
            "title": (caption[:2000] or "فيديو جديد"),
            "privacy_level": "PUBLIC_TO_EVERYONE",
        }

    init_resp = requests.post(
        endpoint,
        headers={"Authorization": f"Bearer {tok}", "Content-Type": "application/json; charset=UTF-8"},
        json=payload,
        timeout=30,
    )
    if not init_resp.ok:
        raise RuntimeError(f"فشل تهيئة تيك توك: {init_resp.text[:160]}")
    data = init_resp.json()
    if (data.get("error") or {}).get("code", "ok") != "ok":
        raise RuntimeError(f"خطأ تيك توك: {data['error'].get('message')}")
    upload_url = data["data"]["upload_url"]

    with open(video_path, "rb") as f:
        put_resp = requests.put(
            upload_url,
            data=f,
            headers={
                "Content-Type": "video/mp4",
                "Content-Range": f"bytes 0-{size - 1}/{size}",
            },
            timeout=180,
        )
    if not put_resp.ok:
        raise RuntimeError(f"فشل رفع تيك توك: {put_resp.text[:160]}")
    return "تم النشر على تيك توك ✓" if direct else "تم الإرسال لصندوق تيك توك (مسودة) ✓"
