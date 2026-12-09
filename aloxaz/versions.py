"""版本清单、依赖解析与安装。"""
from __future__ import annotations

import json
import os
import platform
import re
import threading
import time
import zipfile

from . import net
from .paths import Config, system_name

MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
RESOURCES_URL = "https://resources.download.minecraft.net"

_manifest_cache = {"data": None, "time": 0}
_manifest_lock = threading.Lock()


# ---------------------------------------------------------------- 规则判断
def os_arch_string() -> str:
    mach = platform.machine().lower()
    if mach in ("x86", "i386", "i686"):
        return "x86"
    if mach in ("arm64", "aarch64"):
        return "arm64"
    return "x86_64"


def os_version_string() -> str:
    return platform.release()


def rule_allows(rules, features: dict | None = None, os_name: str | None = None,
                os_arch: str | None = None, os_version: str | None = None) -> bool:
    if not rules:
        return True
    features = features or {}
    os_name = os_name or system_name()
    os_arch = os_arch or os_arch_string()
    os_version = os_version or os_version_string()

    allowed = False
    for rule in rules:
        action = rule.get("action")
        ok = True
        os_rule = rule.get("os") or {}
        if "name" in os_rule and os_rule["name"] != os_name:
            ok = False
        if "arch" in os_rule and os_rule["arch"] != os_arch:
            ok = False
        if "version" in os_rule and not re.search(os_rule["version"], os_version):
            ok = False
        for key, want in (rule.get("features") or {}).items():
            if bool(features.get(key)) != bool(want):
                ok = False
        if ok:
            allowed = action == "allow"
    return allowed


def flatten_args(items, features: dict) -> list[str]:
    out: list[str] = []
    for item in items or []:
        if isinstance(item, str):
            out.append(item)
        elif isinstance(item, dict):
            if rule_allows(item.get("rules"), features):
                value = item.get("value")
                if isinstance(value, str):
                    out.append(value)
                elif isinstance(value, list):
                    out.extend(value)
    return out


# ---------------------------------------------------------------- 版本清单
def load_manifest(force: bool = False, ttl: int = 900) -> dict:
    with _manifest_lock:
        now = time.time()
        if not force and _manifest_cache["data"] and now - _manifest_cache["time"] < ttl:
            return _manifest_cache["data"]
        data = net.get_json(MANIFEST_URL)
        _manifest_cache["data"] = data
        _manifest_cache["time"] = now
        return data


def list_versions(kind: str = "all") -> list[dict]:
    data = load_manifest()
    versions = data.get("versions", [])
    if kind == "release":
        versions = [v for v in versions if v.get("type") == "release"]
    elif kind == "snapshot":
        versions = [v for v in versions if v.get("type") == "snapshot"]
    out = []
    for v in versions:
        out.append({
            "id": v["id"],
            "type": v.get("type"),
            "releaseTime": v.get("releaseTime"),
        })
    return out


def latest_ids() -> dict:
    return load_manifest().get("latest", {})


# ---------------------------------------------------------------- 版本 JSON
def version_json_path(cfg: Config, vid: str) -> str:
    return os.path.join(cfg.versions_dir, vid, f"{vid}.json")


def fetch_version_json(cfg: Config, vid: str, force: bool = False) -> dict:
    path = version_json_path(cfg, vid)
    if not force and os.path.exists(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
        except (OSError, ValueError):
            pass
    meta = None
    for v in load_manifest().get("versions", []):
        if v["id"] == vid:
            meta = v
            break
    if not meta:
        raise ValueError(f"未知版本：{vid}")
    data = net.get_json(meta["url"])
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    return data


def installed_marker(cfg: Config, vid: str) -> str:
    return os.path.join(cfg.versions_dir, vid, ".installed")


def is_installed(cfg: Config, vid: str) -> bool:
    marker = installed_marker(cfg, vid)
    jar = os.path.join(cfg.versions_dir, vid, f"{vid}.jar")
    return os.path.exists(marker) and os.path.exists(jar)


# ---------------------------------------------------------------- 依赖解析
def _is_native_lib(lib: dict) -> bool:
    if "natives" in lib:
        return True
    parts = lib.get("name", "").split(":")
    return len(parts) >= 4 and parts[3].startswith("natives-")


def native_classifier(lib: dict, os_name: str) -> str | None:
    if "natives" in lib:
        return (lib.get("natives") or {}).get(os_name)
    name = lib.get("name", "")
    parts = name.split(":")
    if len(parts) >= 4 and parts[3].startswith("natives-"):
        return parts[3]
    return None


def library_tasks(cfg: Config, vjson: dict) -> tuple[list[dict], list[dict]]:
    """返回 (普通库任务, 原生库任务)。"""
    from . import auth  # 避免循环依赖的占位（实际未使用）

    features = {"is_demo_user": False, "has_custom_resolution": False}
    normal, natives = [], []
    for lib in vjson.get("libraries", []):
        if not rule_allows(lib.get("rules"), features):
            continue
        downloads = lib.get("downloads") or {}
        if _is_native_lib(lib):
            classifier = native_classifier(lib, system_name())
            if not classifier:
                continue
            if "natives" in lib:
                art = (downloads.get("classifiers") or {}).get(classifier)
                if not art:
                    continue
                dest = os.path.join(cfg.libraries_dir, art["path"])
                natives.append({
                    "url": art["url"], "dest": dest,
                    "sha1": art.get("sha1"), "size": art.get("size"),
                    "exclude": (lib.get("extract") or {}).get("exclude", ["META-INF/"]),
                })
            else:
                art = downloads.get("artifact")
                if not art:
                    continue
                dest = os.path.join(cfg.libraries_dir, art["path"])
                natives.append({
                    "url": art["url"], "dest": dest,
                    "sha1": art.get("sha1"), "size": art.get("size"),
                    "exclude": ["META-INF/"],
                })
            continue
        art = downloads.get("artifact")
        if not art:
            continue  # 仅含 classifier 的库（未匹配当前平台）跳过
        dest = os.path.join(cfg.libraries_dir, art["path"])
        normal.append({
            "url": art["url"], "dest": dest,
            "sha1": art.get("sha1"), "size": art.get("size"),
        })
    return normal, natives


def classpath_entries(cfg: Config, vjson: dict) -> list[str]:
    normal, _ = library_tasks(cfg, vjson)
    return [t["dest"] for t in normal]


def client_jar_path(cfg: Config, vid: str) -> str:
    return os.path.join(cfg.versions_dir, vid, f"{vid}.jar")


def asset_index(cfg: Config, vjson: dict) -> dict:
    info = vjson.get("assetIndex") or {}
    idx_id = info.get("id") or vjson.get("assets") or "legacy"
    path = os.path.join(cfg.assets_dir, "indexes", f"{idx_id}.json")
    if os.path.exists(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
        except (OSError, ValueError):
            pass
    data = net.get_json(info["url"])
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f)
    return data


def asset_object_path(cfg: Config, hash_: str) -> str:
    return os.path.join(cfg.assets_dir, "objects", hash_[:2], hash_)


# ---------------------------------------------------------------- 安装
class Progress:
    """安装/下载进度聚合器（线程安全，可被 HTTP 接口读取）。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.stage = "准备中"
        self.done = 0
        self.total = 0
        self.files_done = 0
        self.files_total = 0
        self.error = ""
        self.finished = False
        self.started_at = time.time()

    def add_bytes(self, n: int):
        with self.lock:
            self.done += n

    def set_total(self, n: int):
        with self.lock:
            self.total = n

    def add_file(self):
        with self.lock:
            self.files_done += 1

    def set_stage(self, text: str):
        with self.lock:
            self.stage = text

    def fail(self, msg: str):
        with self.lock:
            self.error = msg
            self.finished = True
            self.stage = "失败"

    def finish(self):
        with self.lock:
            self.stage = "完成"
            self.finished = True

    def snapshot(self) -> dict:
        with self.lock:
            pct = (self.done / self.total * 100) if self.total else (100 if self.finished else 0)
            speed = 0.0
            elapsed = max(0.001, time.time() - self.started_at)
            speed = self.done / elapsed
            return {
                "stage": self.stage,
                "done": self.done,
                "total": self.total,
                "percent": round(min(100.0, pct), 1),
                "files_done": self.files_done,
                "files_total": self.files_total,
                "error": self.error,
                "finished": self.finished,
                "speed": round(speed / 1048576, 2),
            }


def _dedupe(tasks: list[dict]) -> list[dict]:
    seen, out = set(), []
    for t in tasks:
        key = t["dest"]
        if key in seen:
            continue
        seen.add(key)
        out.append(t)
    return out


def build_tasks(cfg: Config, vjson: dict, with_assets: bool = True) -> dict:
    vid = vjson["id"]
    normal, natives = library_tasks(cfg, vjson)

    jar = vjson.get("downloads", {}).get("client")
    jar_task = {
        "url": jar["url"], "dest": client_jar_path(cfg, vid),
        "sha1": jar.get("sha1"), "size": jar.get("size"),
    }

    logging_task = None
    log_cfg = (vjson.get("logging") or {}).get("client") or {}
    if log_cfg.get("file"):
        f = log_cfg["file"]
        logging_task = {
            "url": f["url"],
            "dest": os.path.join(cfg.assets_dir, "log_configs", f["id"]),
            "sha1": f.get("sha1"), "size": f.get("size"),
        }

    assets_task, asset_index_data = None, None
    info = vjson.get("assetIndex") or {}
    if info.get("url"):
        assets_task = {
            "url": info["url"],
            "dest": os.path.join(cfg.assets_dir, "indexes", f"{info.get('id')}.json"),
            "sha1": info.get("sha1"), "size": info.get("size"),
        }
        try:
            asset_index_data = asset_index(cfg, vjson)
        except Exception:  # noqa: BLE001
            asset_index_data = None

    asset_objs = []
    if with_assets and asset_index_data:
        for name, obj in asset_index_data.get("objects", {}).items():
            h = obj["hash"]
            asset_objs.append({
                "url": f"{RESOURCES_URL}/{h[:2]}/{h}",
                "dest": asset_object_path(cfg, h),
                "size": obj.get("size"), "sha1": None,
            })

    return {
        "jar": jar_task,
        "normal": _dedupe(normal),
        "natives": _dedupe(natives),
        "assets_index": assets_task,
        "assets": asset_objs,
        "logging": logging_task,
        "virtual": bool(asset_index_data and (asset_index_data.get("virtual") or asset_index_data.get("map_to_resources"))),
        "asset_index_data": asset_index_data,
    }


def plan_size(tasks: dict) -> tuple[int, int]:
    """估算待下载的总字节与文件数（跳过已存在的文件）。"""
    total, count = 0, 0
    groups = [[tasks["jar"]], tasks["normal"], tasks["natives"], tasks["assets"]]
    if tasks["logging"]:
        groups.append([tasks["logging"]])
    if tasks["assets_index"]:
        groups.append([tasks["assets_index"]])
    for group in groups:
        for t in group:
            if os.path.exists(t["dest"]):
                continue
            total += t.get("size") or 0
            count += 1
    return total, count


def extract_natives(cfg: Config, vid: str, native_tasks: list[dict],
                    into_subdir: bool = False) -> str:
    base = os.path.join(cfg.natives_dir, vid)
    target = os.path.join(base, "java") if into_subdir else base
    os.makedirs(target, exist_ok=True)
    for t in native_tasks:
        if not os.path.exists(t["dest"]):
            continue
        try:
            with zipfile.ZipFile(t["dest"]) as z:
                for info in z.infolist():
                    if info.is_dir():
                        continue
                    name = info.filename
                    if any(name.startswith(x) for x in t.get("exclude", [])):
                        continue
                    if "/" in name or "\\" in name:
                        # 只取根目录动态库，避免污染
                        name = os.path.basename(name)
                        if not name:
                            continue
                    out = os.path.join(target, name)
                    with z.open(info) as src, open(out, "wb") as dst:
                        dst.write(src.read())
        except (zipfile.BadZipFile, OSError):
            continue
    return target


def install(cfg: Config, vid: str, progress: Progress, with_assets: bool = True,
            threads: int = 16) -> dict:
    cfg.ensure_dirs()
    vjson = fetch_version_json(cfg, vid)
    tasks = build_tasks(cfg, vjson, with_assets=with_assets)
    total, count = plan_size(tasks)
    progress.set_total(total)
    with progress.lock:
        progress.files_total = count

    def tracker(delta: int):
        progress.add_bytes(delta)

    try:
        progress.set_stage("下载客户端")
        net.download(tasks["jar"]["url"], tasks["jar"]["dest"],
                     tasks["jar"].get("sha1"), tasks["jar"].get("size"), tracker)
        progress.add_file()

        progress.set_stage(f"下载依赖库（{len(tasks['normal'])} 个）")
        errors = net.DownloadBatch(tasks["normal"], threads, tracker,
                                   on_file=progress.add_file).run()
        if errors:
            raise RuntimeError("依赖库下载失败：" + errors[0])

        progress.set_stage(f"下载原生库（{len(tasks['natives'])} 个）")
        errors = net.DownloadBatch(tasks["natives"], min(threads, 8), tracker,
                                   on_file=progress.add_file).run()
        if errors:
            raise RuntimeError("原生库下载失败：" + errors[0])

        if tasks["logging"]:
            progress.set_stage("下载日志配置")
            net.download(tasks["logging"]["url"], tasks["logging"]["dest"],
                         tasks["logging"].get("sha1"), tasks["logging"].get("size"), tracker)

        if tasks["assets_index"]:
            progress.set_stage("下载资源索引")
            net.download(tasks["assets_index"]["url"], tasks["assets_index"]["dest"],
                         tasks["assets_index"].get("sha1"),
                         tasks["assets_index"].get("size"), tracker)

        if with_assets and tasks["assets"]:
            progress.set_stage(f"下载游戏资源（{len(tasks['assets'])} 个文件）")
            errors = net.DownloadBatch(tasks["assets"], threads, tracker,
                                       on_file=progress.add_file).run()
            if errors:
                raise RuntimeError(f"资源下载失败 {len(errors)} 个，例如 {errors[0]}")

        progress.set_stage("解压原生库")
        extract_natives(cfg, vid, tasks["natives"])

        if tasks["virtual"]:
            progress.set_stage("构建资源虚拟目录（旧版本）")
            build_virtual_assets(cfg, vjson, tasks["asset_index_data"])

        with open(installed_marker(cfg, vid), "w", encoding="utf-8") as f:
            json.dump({"installed_at": time.time(), "version": vid}, f)

        progress.finish()
        return {"ok": True}
    except Exception as e:  # noqa: BLE001
        progress.fail(str(e))
        raise


def build_virtual_assets(cfg: Config, vjson: dict, index: dict | None):
    if not index:
        return
    idx_id = vjson.get("assets") or (vjson.get("assetIndex") or {}).get("id") or "legacy"
    root = os.path.join(cfg.assets_dir, "virtual", idx_id)
    os.makedirs(root, exist_ok=True)
    for name, obj in index.get("objects", {}).items():
        src = asset_object_path(cfg, obj["hash"])
        dst = os.path.join(root, *name.split("/"))
        if os.path.exists(dst):
            continue
        if not os.path.exists(src):
            continue
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        try:
            with open(src, "rb") as s, open(dst, "wb") as d:
                d.write(s.read())
        except OSError:
            pass


def installed_versions(cfg: Config) -> list[str]:
    out = []
    if not os.path.isdir(cfg.versions_dir):
        return out
    for name in os.listdir(cfg.versions_dir):
        if is_installed(cfg, name):
            out.append(name)
    return out