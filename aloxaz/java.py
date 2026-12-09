"""Java 运行时：检测、版本识别、自动下载 Mojang 官方运行时。"""
from __future__ import annotations

import json
import os
import platform
import re
import shutil
import stat
import subprocess

from . import net
from .paths import Config, system_name

RUNTIME_ALL_URL = ("https://launchermeta.mojang.com/v1/products/java-runtime/"
                   "2ec0cc96c44e5a76b9c8b7c39df7210883d12871/all.json")

# 版本需要的 Java 大版本 -> 官方运行时组件
COMPONENTS = {
    8: ["jre-legacy"],
    16: ["java-runtime-alpha"],
    17: ["java-runtime-beta", "java-runtime-gamma"],
    21: ["java-runtime-delta"],
    25: ["java-runtime-epsilon"],
}

EXE = "javaw.exe" if system_name() == "windows" else "java"


def platform_key() -> str:
    osname = system_name()
    arch = platform.machine().lower()
    mach = "x86_64" if arch in ("x86_64", "amd64") else ("arm64" if arch in ("arm64", "aarch64") else "x86")
    if osname == "windows":
        return {"x86_64": "windows-x64", "arm64": "windows-arm64", "x86": "windows-x86"}[mach]
    if osname == "osx":
        return "mac-os-arm64" if mach == "arm64" else "mac-os"
    return "linux-i386" if mach == "x86" else "linux"


def java_exe(home: str) -> str:
    name = "javaw.exe" if system_name() == "windows" else "java"
    return os.path.join(home, "bin", name)


def parse_major(version_text: str) -> int:
    m = re.search(r'version "([^"]+)"', version_text)
    if not m:
        m = re.search(r"(\d+)[.\d_]*", version_text)
        if not m:
            return 0
        ver = m.group(1)
    else:
        ver = m.group(1)
    parts = re.split(r"[._+-]", ver)
    try:
        first = int(parts[0])
    except (ValueError, IndexError):
        return 0
    if first == 1 and len(parts) > 1:
        try:
            return int(parts[1])
        except ValueError:
            return 1
    return first


_probe_cache: dict[str, tuple[int, str]] = {}


def probe(path: str) -> tuple[int, str]:
    """返回 (大版本号, 版本描述)，失败返回 (0, 错误)。"""
    if not path:
        return 0, "未设置"
    if path in _probe_cache:
        return _probe_cache[path]
    if os.path.isdir(path):
        path = java_exe(path)
    if not os.path.exists(path):
        return 0, "路径不存在"
    try:
        flags = 0x08000000 if system_name() == "windows" else 0  # CREATE_NO_WINDOW
        proc = subprocess.run([path, "-version"], capture_output=True, text=True,
                              timeout=20, creationflags=flags)
        text = (proc.stderr or "") + (proc.stdout or "")
        major = parse_major(text)
        first_line = text.strip().splitlines()[0] if text.strip() else ""
        if major:
            _probe_cache[path] = (major, first_line)
        return major, first_line
    except Exception as e:  # noqa: BLE001
        return 0, f"无法执行：{e}"


def _candidate_dirs(cfg: Config) -> list[str]:
    out: list[str] = []
    env_java_home = os.environ.get("JAVA_HOME")
    if env_java_home:
        out.append(env_java_home)

    found = shutil.which("java")
    if found:
        out.append(os.path.dirname(os.path.dirname(os.path.realpath(found))))

    osname = system_name()
    if osname == "windows":
        roots = [os.environ.get("ProgramFiles", r"C:\Program Files"),
                 os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"),
                 os.environ.get("LOCALAPPDATA", "")]
        subs = ["Java", r"Eclipse Adoptium", r"Microsoft", r"Amazon Corretto",
                r"Zulu", r"BellSoft", r"Semeru"]
        for root in roots:
            if not root:
                continue
            for sub in subs:
                base = os.path.join(root, sub)
                if not os.path.isdir(base):
                    continue
                for name in sorted(os.listdir(base), reverse=True):
                    d = os.path.join(base, name)
                    if os.path.isdir(d):
                        out.append(d)
                        out.append(os.path.join(d, "jre"))
    elif osname == "osx":
        for base in ("/Library/Java/JavaVirtualMachines",):
            if os.path.isdir(base):
                for name in sorted(os.listdir(base), reverse=True):
                    out.append(os.path.join(base, name, "Contents", "Home"))
        out.append("/opt/homebrew/opt/openjdk/bin")
    else:
        for base in ("/usr/lib/jvm", "/usr/java", "/opt/java"):
            if os.path.isdir(base):
                for name in sorted(os.listdir(base), reverse=True):
                    out.append(os.path.join(base, name))
    return out


def installed_runtimes(cfg: Config) -> list[dict]:
    """已下载的 Mojang 运行时。"""
    out = []
    base = cfg.java_dir
    if not os.path.isdir(base):
        return out
    for comp in os.listdir(base):
        home = os.path.join(base, comp)
        exe = java_exe(home)
        if os.path.exists(exe):
            major, desc = probe(exe)
            out.append({"component": comp, "home": home, "path": exe,
                        "major": major, "desc": desc})
    return out


def find_java(cfg: Config, required_major: int | None = None) -> dict:
    """寻找可用的 Java，返回 {path, major, desc, source}。找不到返回空 path。"""
    setting = (cfg["java_path"] or "").strip()
    if setting:
        major, desc = probe(setting)
        if major:
            return {"path": java_exe(setting) if os.path.isdir(setting) else setting,
                    "major": major, "desc": desc, "source": "手动设置"}

    candidates: list[dict] = []
    for rt in installed_runtimes(cfg):
        candidates.append({"path": rt["path"], "major": rt["major"],
                           "desc": rt["desc"], "source": f"官方运行时 {rt['component']}"})
    for d in _candidate_dirs(cfg):
        major, desc = probe(d)
        if major:
            candidates.append({"path": java_exe(d) if os.path.isdir(d) else d,
                               "major": major, "desc": desc, "source": "系统检测"})

    if not candidates:
        return {"path": "", "major": 0, "desc": "", "source": "未找到"}

    need = required_major or 0
    ok = [c for c in candidates if c["major"] >= max(need, 8)]
    if ok:
        ok.sort(key=lambda c: c["major"])
        return ok[0]
    # 没有满足要求的，退而求其次给最高版本，交由启动时的版本检查兜底
    candidates.sort(key=lambda c: c["major"], reverse=True)
    return candidates[0]


# ---------------------------------------------------------------- 下载官方运行时
def _runtime_manifest(component: str) -> tuple[str, str]:
    data = net.get_json(RUNTIME_ALL_URL)
    key = platform_key()
    entries = (data.get(key) or {}).get(component) or []
    if not entries:
        raise RuntimeError(f"官方没有为当前平台提供 {component}")
    entries.sort(key=lambda e: (e.get("version") or {}).get("released", ""))
    return entries[-1]["manifest"]["url"], entries[-1]["version"]["name"]


def install_runtime(cfg: Config, component: str, progress=None, threads: int = 12) -> str:
    manifest_url, ver = _runtime_manifest(component)
    manifest = net.get_json(manifest_url)
    home = os.path.join(cfg.java_dir, component)
    tasks = []
    for target, info in manifest.get("files", {}).items():
        rel = target.lstrip("./")
        dest = os.path.join(home, *rel.split("/"))
        if info.get("type") == "directory":
            os.makedirs(dest, exist_ok=True)
            continue
        if info.get("type") == "link":
            continue
        dl = (info.get("downloads") or {}).get("raw")
        if not dl:
            continue
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        tasks.append({
            "url": dl["url"], "dest": dest,
            "sha1": dl.get("sha1"), "size": dl.get("size"),
            "exec": bool(info.get("executable")),
        })

    errors = net.DownloadBatch(tasks, threads, progress, component).run()
    if errors:
        raise RuntimeError("Java 运行时下载失败：" + errors[0])

    for t in tasks:
        if t.get("exec") and system_name() != "windows":
            try:
                os.chmod(t["dest"], os.stat(t["dest"]).st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
            except OSError:
                pass
    with open(os.path.join(home, ".aloxaz-runtime.json"), "w", encoding="utf-8") as f:
        json.dump({"component": component, "version": ver, "installed_at": 0}, f)
    return home


def ensure_java(cfg: Config, required_major: int | None, progress=None,
                allow_download: bool = True) -> dict:
    """确保有满足要求的 Java；必要时下载官方运行时。"""
    need = required_major or 8
    found = find_java(cfg, need)
    if found["path"] and found["major"] >= need:
        return found
    if not allow_download:
        return found

    comps: list[str] = []
    for major, comp_list in COMPONENTS.items():
        if major >= need:
            comps.append(comp_list[-1])
    for comp in dict.fromkeys(comps):
        try:
            home = install_runtime(cfg, comp, progress)
            major, desc = probe(java_exe(home))
            if major >= need:
                return {"path": java_exe(home), "major": major, "desc": desc,
                        "source": f"自动下载 {comp}"}
        except Exception:  # noqa: BLE001
            continue
    return find_java(cfg, need)