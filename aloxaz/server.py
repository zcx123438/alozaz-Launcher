"""本地 HTTP 服务：把启动器能力暴露成 JSON 接口 + 静态界面。"""
from __future__ import annotations

import json
import mimetypes
import os
import platform
import socket
import threading
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from . import __version__, auth, java as javamod, launch as launchmod, versions
from .paths import Accounts, Config, system_name

WEB_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "web")


class AppState:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.accounts = Accounts(cfg)
        self.launcher = launchmod.LaunchManager(cfg, self.accounts)
        self.install_progress: versions.Progress | None = None
        self.install_version = ""
        self.install_thread: threading.Thread | None = None
        self.lock = threading.Lock()

    # ---------- 安装 ----------
    def start_install(self, vid: str, with_assets: bool = True) -> dict:
        with self.lock:
            if self.install_thread and self.install_thread.is_alive():
                raise RuntimeError("已有任务在进行中，请稍等")
            self.install_progress = versions.Progress()
            self.install_version = vid
            prog = self.install_progress

            def run():
                try:
                    versions.install(self.cfg, vid, prog, with_assets=with_assets,
                                     threads=int(self.cfg["threads"] or 16))
                except Exception as e:  # noqa: BLE001
                    prog.fail(str(e))

            self.install_thread = threading.Thread(target=run, daemon=True)
            self.install_thread.start()
            return {"ok": True, "version": vid}

    def install_state(self) -> dict:
        if not self.install_progress:
            return {"active": False}
        snap = self.install_progress.snapshot()
        snap["active"] = bool(self.install_thread and self.install_thread.is_alive())
        snap["version"] = self.install_version
        return snap

    # ---------- 汇总 ----------
    def state(self) -> dict:
        cfg = self.cfg
        java_info = javamod.find_java(cfg, None)
        installed = versions.installed_versions(cfg)
        return {
            "app": {"name": "Aloxaz Launcher", "version": __version__,
                    "os": system_name(), "platform": platform.platform()},
            "config": {k: cfg[k] for k in cfg.data},
            "data_dir": cfg.data_dir,
            "game_dir": cfg.game_dir,
            "account": self.accounts.public_view(),
            "running": self.launcher.status(),
            "java": {"path": java_info["path"], "major": java_info["major"],
                     "desc": java_info["desc"]},
            "installed": installed,
            "install": self.install_state(),
            "lan_url": lan_url(),
        }


def lan_url(port: int | None = None) -> str:
    port = port or current_port
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
    except Exception:  # noqa: BLE001
        ip = "127.0.0.1"
    return f"http://{ip}:{port}"


current_port = 8765


class Handler(BaseHTTPRequestHandler):
    server_version = "AloxazLauncher/" + __version__
    state: AppState  # 由工厂注入

    # ---------------- 基础 ----------------
    def log_message(self, fmt, *args):  # 安静一点
        pass

    def _send(self, code: int, body: bytes, ctype: str, extra: dict | None = None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if extra:
            for k, v in extra.items():
                self.send_header(k, v)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _json(self, data, code: int = 200):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self._send(code, body, "application/json; charset=utf-8")

    def _error(self, message: str, code: int = 400):
        self._json({"ok": False, "error": message}, code)

    def _body(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        if not length:
            return {}
        raw = self.rfile.read(length)
        try:
            return json.loads(raw.decode("utf-8"))
        except ValueError:
            return {}

    # ---------------- 路由 ----------------
    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        try:
            if path.startswith("/api/"):
                return self.api_get(path, query)
            return self.static(path)
        except Exception as e:  # noqa: BLE001
            traceback.print_exc()
            return self._error(str(e), 500)

    def do_POST(self):
        parsed = urlparse(self.path)
        path = parsed.path
        try:
            return self.api_post(path)
        except Exception as e:  # noqa: BLE001
            traceback.print_exc()
            return self._error(str(e), 500)

    def static(self, path: str):
        if path in ("", "/"):
            path = "/index.html"
        rel = path.lstrip("/")
        target = os.path.normpath(os.path.join(WEB_DIR, rel))
        if not target.startswith(WEB_DIR) or not os.path.isfile(target):
            return self._send(404, b"Not Found", "text/plain; charset=utf-8")
        ctype = mimetypes.guess_type(target)[0] or "application/octet-stream"
        if ctype.startswith("text/") or ctype in ("application/javascript", "application/json"):
            ctype += "; charset=utf-8"
        with open(target, "rb") as f:
            body = f.read()
        return self._send(200, body, ctype, {"Cache-Control": "no-cache"})

    # ---------------- GET API ----------------
    def api_get(self, path: str, query: dict):
        st = self.state
        if path == "/api/state":
            return self._json(st.state())
        if path == "/api/versions":
            kind = (query.get("kind") or ["all"])[0]
            force = (query.get("force") or ["0"])[0] == "1"
            if force:
                versions.load_manifest(force=True)
            data = versions.list_versions(kind)
            installed = set(versions.installed_versions(st.cfg))
            for v in data:
                v["installed"] = v["id"] in installed
            return self._json({"ok": True, "latest": versions.latest_ids(), "versions": data})
        if path == "/api/install/status":
            return self._json({"ok": True, "install": st.install_state()})
        if path == "/api/logs":
            after = int((query.get("after") or ["0"])[0])
            return self._json({"ok": True, "status": st.launcher.status(),
                               **st.launcher.logs(after)})
        if path == "/api/status":
            return self._json({"ok": True, "running": st.launcher.status(),
                               "install": st.install_state()})
        if path == "/api/java":
            info = javamod.find_java(st.cfg, None)
            return self._json({"ok": True, "java": info,
                               "runtimes": javamod.installed_runtimes(st.cfg)})
        return self._error("未知接口", 404)

    # ---------------- POST API ----------------
    def api_post(self, path: str):
        st = self.state
        cfg = st.cfg
        body = self._body()

        if path == "/api/settings":
            cfg.update(body.get("config", body))
            return self._json({"ok": True, "config": cfg.data})

        if path == "/api/account/offline":
            acc = auth.offline_account(body.get("name", ""))
            st.accounts.upsert(acc)
            return self._json({"ok": True, "account": st.accounts.public_view()})

        if path == "/api/account/select":
            st.accounts.set_current(body.get("id"))
            return self._json({"ok": True, "account": st.accounts.public_view()})

        if path == "/api/account/remove":
            st.accounts.remove(body.get("id", ""))
            return self._json({"ok": True, "account": st.accounts.public_view()})

        if path == "/api/account/ms/start":
            info = auth.ms_start(cfg["ms_client_id"])
            return self._json({"ok": True, **info})

        if path == "/api/account/ms/poll":
            result = auth.ms_poll(cfg["ms_client_id"], body.get("device_code", ""))
            if result["status"] == "ok":
                st.accounts.upsert(result["account"])
                return self._json({"ok": True, "status": "ok",
                                   "account": st.accounts.public_view()})
            if result["status"] == "pending":
                return self._json({"ok": True, "status": "pending",
                                   "slow_down": result.get("slow_down", False)})
            return self._json({"ok": False, "status": "error",
                               "error": result.get("message", "登录失败")})

        if path == "/api/install":
            vid = body.get("version", "")
            with_assets = bool(body.get("with_assets", True))
            st.start_install(vid, with_assets)
            return self._json({"ok": True, "version": vid})

        if path == "/api/launch":
            vid = body.get("version") or cfg["last_version"]
            if not vid:
                return self._error("请选择要启动的版本")
            progress = versions.Progress()
            st.install_progress = progress
            st.install_version = vid
            result = st.launcher.launch_async(vid, progress)
            cfg.update({"last_version": vid})
            return self._json({"ok": True, **result})

        if path == "/api/stop":
            return self._json(st.launcher.stop())

        return self._error("未知接口", 404)


def make_server(cfg: Config, host: str, port: int) -> ThreadingHTTPServer:
    state = AppState(cfg)
    handler = type("BoundHandler", (Handler,), {"state": state})
    httpd = ThreadingHTTPServer((host, port), handler)
    httpd.daemon_threads = True
    return httpd