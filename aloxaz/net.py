"""HTTP 工具：JSON 获取与带进度、校验的并发下载。"""
from __future__ import annotations

import hashlib
import json
import os
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed

USER_AGENT = "AloxazLauncher/1.0 (contact: local)"
CHUNK = 1 << 16


class NetworkError(Exception):
    pass


def _open(url: str, timeout: int = 30):
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    return urllib.request.urlopen(req, timeout=timeout)


def get_json(url: str, timeout: int = 30, retries: int = 3):
    last = None
    for attempt in range(retries):
        try:
            with _open(url, timeout) as r:
                return json.loads(r.read().decode("utf-8"))
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(0.6 * (attempt + 1))
    raise NetworkError(f"请求失败 {url}: {last}")


def post_json(url: str, payload: dict, headers: dict | None = None, timeout: int = 30):
    body = json.dumps(payload).encode("utf-8")
    h = {"Content-Type": "application/json", "Accept": "application/json",
         "User-Agent": USER_AGENT}
    if headers:
        h.update(headers)
    req = urllib.request.Request(url, data=body, headers=h, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "ignore")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"error": "http_error", "error_description": raw}


def get_json_auth(url: str, token: str, timeout: int = 30):
    req = urllib.request.Request(url, headers={
        "Authorization": f"Bearer {token}",
        "Accept": "application/json",
        "User-Agent": USER_AGENT,
    })
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return e.code, {}


def post_form(url: str, data: dict, timeout: int = 30):
    body = urllib.parse.urlencode(data).encode()
    req = urllib.request.Request(url, data=body, headers={
        "Content-Type": "application/x-www-form-urlencoded",
        "Accept": "application/json",
        "User-Agent": USER_AGENT,
    })
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "ignore")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"error": "http_error", "error_description": raw}


def sha1_of(path: str) -> str:
    h = hashlib.sha1()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def download(url: str, dest: str, sha1: str | None = None, size: int | None = None,
             progress=None, retries: int = 3) -> str:
    """下载到 dest。已存在且大小/校验一致则跳过。返回 'skip' 或 'ok'。

    progress(delta_bytes) 会在下载过程中被调用。
    """
    if os.path.exists(dest) and (size is None or os.path.getsize(dest) == size):
        if progress and size:
            progress(size)
        return "skip"

    os.makedirs(os.path.dirname(dest) or ".", exist_ok=True)
    tmp = dest + ".part"
    last = None
    for attempt in range(retries):
        try:
            with _open(url, timeout=45) as r, open(tmp, "wb") as f:
                while True:
                    block = r.read(CHUNK)
                    if not block:
                        break
                    f.write(block)
                    if progress:
                        progress(len(block))
            if sha1:
                got = sha1_of(tmp)
                if got != sha1:
                    os.remove(tmp)
                    raise NetworkError(f"SHA1 不匹配: {os.path.basename(dest)}")
            os.replace(tmp, dest)
            return "ok"
        except Exception as e:  # noqa: BLE001
            last = e
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass
            time.sleep(0.8 * (attempt + 1))
    raise NetworkError(f"下载失败 {url}: {last}")


class DownloadBatch:
    """并发下载一批 {url, dest, sha1, size} 任务，聚合进度与失败项。"""

    def __init__(self, tasks, threads: int = 16, progress=None, label: str = "",
                 on_file=None):
        self.tasks = tasks
        self.threads = max(1, min(32, threads))
        self.progress = progress
        self.on_file = on_file
        self.label = label
        self.errors: list[str] = []
        self.lock = threading.Lock()

    def run(self):
        if not self.tasks:
            return self.errors
        with ThreadPoolExecutor(max_workers=self.threads) as pool:
            futures = {}
            for t in self.tasks:
                fut = pool.submit(download, t["url"], t["dest"], t.get("sha1"),
                                  t.get("size"), self.progress)
                futures[fut] = t
            for fut in as_completed(futures):
                t = futures[fut]
                try:
                    status = fut.result()
                except Exception as e:  # noqa: BLE001
                    with self.lock:
                        self.errors.append(f"{os.path.basename(t['dest'])}: {e}")
                else:
                    if self.on_file and status == "ok":
                        self.on_file()
        return self.errors