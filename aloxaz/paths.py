"""路径、配置与账号存储。"""
from __future__ import annotations

import json
import os
import platform
import threading

APP = "Aloxaz"

_lock = threading.RLock()

DEFAULT_CONFIG = {
    "player_name": "Aloxaz",
    "memory_mb": 4096,
    "java_path": "",
    "game_dir": "",          # 空 = <data>/game
    "auto_java": True,       # 允许自动下载 Mojang 官方 Java 运行时
    "threads": 16,
    "ms_client_id": "",      # 微软登录所需的 Azure 应用 Client ID
    "window_width": 0,       # 0 = 使用游戏默认分辨率
    "window_height": 0,
    "jvm_args": "",          # 追加的 JVM 参数
    "last_version": "",
    "close_launcher_on_game": False,
}


def system_name() -> str:
    """Mojang 口径的系统名：windows / osx / linux。"""
    s = platform.system()
    if s == "Windows":
        return "windows"
    if s == "Darwin":
        return "osx"
    return "linux"


def default_data_dir() -> str:
    sysname = platform.system()
    if sysname == "Windows":
        base = os.environ.get("APPDATA") or os.path.expanduser("~")
        return os.path.join(base, APP)
    if sysname == "Darwin":
        return os.path.join(os.path.expanduser("~"), "Library", "Application Support", APP)
    xdg = os.environ.get("XDG_DATA_HOME")
    if xdg:
        return os.path.join(xdg, APP)
    return os.path.join(os.path.expanduser("~"), ".aloxaz")


class Config:
    def __init__(self, data_dir: str | None = None):
        self.data_dir = os.path.abspath(data_dir or default_data_dir())
        os.makedirs(self.data_dir, exist_ok=True)
        self.path = os.path.join(self.data_dir, "config.json")
        self.data = dict(DEFAULT_CONFIG)
        self._load()

    # ---------- 读写 ----------
    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                stored = json.load(f)
            if isinstance(stored, dict):
                for k, v in stored.items():
                    self.data[k] = v
        except (OSError, ValueError):
            pass

    def save(self):
        with _lock:
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.data, f, ensure_ascii=False, indent=2)
            os.replace(tmp, self.path)

    def __getitem__(self, key):
        return self.data.get(key, DEFAULT_CONFIG.get(key))

    def update(self, patch: dict):
        with _lock:
            for k, v in patch.items():
                if k in DEFAULT_CONFIG:
                    self.data[k] = v
            self.save()

    # ---------- 目录 ----------
    @property
    def versions_dir(self):
        return os.path.join(self.data_dir, "versions")

    @property
    def libraries_dir(self):
        return os.path.join(self.data_dir, "libraries")

    @property
    def assets_dir(self):
        return os.path.join(self.data_dir, "assets")

    @property
    def natives_dir(self):
        return os.path.join(self.data_dir, "natives")

    @property
    def java_dir(self):
        return os.path.join(self.data_dir, "java")

    @property
    def logs_dir(self):
        return os.path.join(self.data_dir, "logs")

    @property
    def game_dir(self):
        g = self["game_dir"] or os.path.join(self.data_dir, "game")
        os.makedirs(g, exist_ok=True)
        return g

    def ensure_dirs(self):
        for d in (self.versions_dir, self.libraries_dir, self.assets_dir,
                  self.natives_dir, self.java_dir, self.logs_dir, self.game_dir):
            os.makedirs(d, exist_ok=True)


# ---------------- 账号 ----------------

class Accounts:
    """accounts.json：离线账号 + 微软账号（含 refresh token）。"""

    def __init__(self, config: Config):
        self.config = config
        self.path = os.path.join(config.data_dir, "accounts.json")
        self.data = {"current": None, "accounts": []}
        self._load()

    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                stored = json.load(f)
            if isinstance(stored, dict) and "accounts" in stored:
                self.data = stored
        except (OSError, ValueError):
            pass

    def save(self):
        with _lock:
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.data, f, ensure_ascii=False, indent=2)
            os.replace(tmp, self.path)

    @property
    def accounts(self):
        return self.data["accounts"]

    @property
    def current(self):
        cur = self.data.get("current")
        for a in self.accounts:
            if a.get("id") == cur:
                return a
        return None

    def set_current(self, account_id: str | None):
        self.data["current"] = account_id
        self.save()

    def upsert(self, account: dict):
        for i, a in enumerate(self.accounts):
            if a.get("id") == account.get("id"):
                self.accounts[i] = account
                break
        else:
            self.accounts.append(account)
        self.data["current"] = account.get("id")
        self.save()
        return account

    def remove(self, account_id: str):
        self.data["accounts"] = [a for a in self.accounts if a.get("id") != account_id]
        if self.data.get("current") == account_id:
            self.data["current"] = self.accounts[0]["id"] if self.accounts else None
        self.save()

    def public_view(self):
        out = []
        for a in self.accounts:
            out.append({
                "id": a.get("id"),
                "type": a.get("type"),
                "name": a.get("name"),
                "uuid": a.get("uuid"),
                "skin_head": a.get("skin_head", ""),
            })
        cur = self.data.get("current")
        return {"current": cur, "list": out}