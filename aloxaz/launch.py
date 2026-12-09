"""启动参数拼装与游戏进程管理。"""
from __future__ import annotations

import os
import re
import shlex
import subprocess
import threading
import time
import traceback

from . import __version__, auth, java as javamod, versions
from .paths import Accounts, Config, system_name


def _sub_map(cfg: Config, vjson: dict, account: dict, natives_dir: str,
             classpath: str) -> dict:
    vid = vjson["id"]
    asset_idx = (vjson.get("assetIndex") or {}).get("id") or vjson.get("assets") or "legacy"
    return {
        "auth_player_name": account.get("name", "Player"),
        "version_name": vid,
        "game_directory": cfg.game_dir,
        "assets_root": cfg.assets_dir,
        "assets_index_name": asset_idx,
        "auth_uuid": account.get("uuid", ""),
        "auth_access_token": account.get("access_token", ""),
        "auth_session": f"token:{account.get('access_token','')}:{account.get('uuid','')}",
        "user_type": account.get("user_type", "legacy"),
        "version_type": vjson.get("type", "release"),
        "user_properties": "{}",
        "clientid": "",
        "auth_xuid": account.get("xuid", ""),
        "natives_directory": natives_dir,
        "launcher_name": "AloxazLauncher",
        "launcher_version": __version__,
        "classpath": classpath,
        "classpath_separator": os.pathsep,
        "library_directory": cfg.libraries_dir,
        "resolution_width": str(cfg["window_width"] or 854),
        "resolution_height": str(cfg["window_height"] or 480),
        "quickPlayPath": "",
        "quickPlaySingleplayer": "",
        "quickPlayMultiplayer": "",
        "quickPlayRealms": "",
    }


def _apply(template: str, mapping: dict) -> str:
    out = template
    for key, value in mapping.items():
        out = out.replace("${" + key + "}", str(value))
    return out


def build_command(cfg: Config, vjson: dict, account: dict, java_path: str) -> list[str]:
    vid = vjson["id"]
    features = {
        "is_demo_user": False,
        "has_custom_resolution": bool(cfg["window_width"] and cfg["window_height"]),
        "has_quick_plays_support": False,
        "is_quick_play_singleplayer": False,
        "is_quick_play_multiplayer": False,
        "is_quick_play_realms": False,
    }

    natives_dir = os.path.join(cfg.natives_dir, vid)
    os.makedirs(natives_dir, exist_ok=True)
    cp = versions.classpath_entries(cfg, vjson)
    cp.append(versions.client_jar_path(cfg, vid))
    classpath = os.pathsep.join(cp)

    mapping = _sub_map(cfg, vjson, account, natives_dir, classpath)

    arguments = vjson.get("arguments") or {}
    jvm_raw = versions.flatten_args(arguments.get("jvm"), features)
    if not jvm_raw:
        # 旧版本（1.12 及以前）没有 arguments 字段
        jvm_raw = ["-Djava.library.path=${natives_directory}", "-cp", "${classpath}"]

    game_raw = versions.flatten_args(arguments.get("game"), features)
    if not game_raw:
        legacy = vjson.get("minecraftArguments", "")
        game_raw = legacy.split() if legacy else []

    default_jvm = []
    if arguments.get("default-user-jvm"):
        default_jvm = [a for a in versions.flatten_args(arguments["default-user-jvm"], features)
                       if not a.startswith(("-Xms", "-Xmx"))]

    memory = int(cfg["memory_mb"] or 4096)
    extra = []
    if cfg["jvm_args"]:
        try:
            extra = shlex.split(cfg["jvm_args"], posix=(system_name() != "windows"))
        except ValueError:
            extra = cfg["jvm_args"].split()

    cmd: list[str] = [java_path]
    cmd += [_apply(a, mapping) for a in jvm_raw]
    cmd += default_jvm
    cmd += [f"-Xms{min(1024, memory)}M", f"-Xmx{memory}M"]
    cmd += extra

    log_cfg = (vjson.get("logging") or {}).get("client") or {}
    if log_cfg.get("argument") and log_cfg.get("file"):
        path = os.path.join(cfg.assets_dir, "log_configs", log_cfg["file"]["id"])
        if os.path.exists(path):
            cmd.append(_apply(log_cfg["argument"], {"path": path}))

    cmd += [vjson.get("mainClass", "net.minecraft.client.main.Main")]
    cmd += [_apply(a, mapping) for a in game_raw]

    # 去掉仍然残留的占位符参数（例如某些自定义 jvm 参数）
    cleaned: list[str] = []
    for i, part in enumerate(cmd):
        if "${" in part and "}" in part and i > 0:
            continue
        cleaned.append(part)
    return cleaned


def _clean_log(line: str) -> str:
    """把 log4j 的 XML 事件转成可读文本。"""
    if "<![CDATA[" in line:
        m = re.search(r"<!\[CDATA\[(.*?)\]\]>", line)
        if m:
            line = m.group(1)
    line = re.sub(r"</?log4j:[^>]*>", "", line)
    return line.rstrip()


def prepare_natives(cfg: Config, vjson: dict):
    vid = vjson["id"]
    tasks = versions.build_tasks(cfg, vjson, with_assets=False)
    natives = tasks["natives"]
    need_sub = "${natives_directory}/java" in str((vjson.get("arguments") or {}).get("jvm", ""))
    target = os.path.join(cfg.natives_dir, vid)
    if not os.path.isdir(target) or not os.listdir(target):
        versions.extract_natives(cfg, vid, natives)
    if need_sub:
        sub = os.path.join(target, "java")
        if not os.path.isdir(sub) or not os.listdir(sub):
            versions.extract_natives(cfg, vid, natives, into_subdir=True)


class LaunchManager:
    def __init__(self, cfg: Config, accounts: Accounts):
        self.cfg = cfg
        self.accounts = accounts
        self.proc: subprocess.Popen | None = None
        self.lock = threading.Lock()
        self.lines: list[str] = []
        self.seq = 0
        self.version = ""
        self.started_at = 0.0
        self.exit_code = None
        self.log_path = ""
        self.preparing = False
        self.error = ""

    # ---------------- 状态 ----------------
    def is_running(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def status(self) -> dict:
        running = self.is_running()
        return {
            "running": running,
            "preparing": self.preparing,
            "error": self.error,
            "version": self.version,
            "pid": self.proc.pid if running and self.proc else 0,
            "started_at": self.started_at,
            "exit_code": self.exit_code,
            "uptime": int(time.time() - self.started_at) if running else 0,
            "log_path": self.log_path,
        }

    def _append(self, text: str):
        with self.lock:
            self.seq += 1
            self.lines.append(text)
            if len(self.lines) > 6000:
                del self.lines[:2000]

    def logs(self, after: int = 0) -> dict:
        with self.lock:
            start = max(0, after)
            chunk = self.lines[start:]
            return {"next": len(self.lines), "lines": chunk}

    # ---------------- 启动 ----------------
    def launch(self, vid: str, progress=None) -> dict:
        if self.is_running():
            raise RuntimeError("游戏已经在运行了")
        cfg = self.cfg
        account = self.accounts.current
        if not account:
            raise RuntimeError("还没有登录账号，请先添加离线或微软账号")

        vjson = versions.fetch_version_json(cfg, vid)
        if not versions.is_installed(cfg, vid):
            raise RuntimeError(f"版本 {vid} 还没安装完整，请先点击安装")

        account = auth.ensure_valid(account, cfg["ms_client_id"])
        self.accounts.upsert(account)
        with self.lock:
            self.lines = []
            self.seq = 0

        required = (vjson.get("javaVersion") or {}).get("majorVersion") or 8
        self._append(f"[Aloxaz] 版本 {vid} 需要 Java {required}")
        found = javamod.ensure_java(cfg, required, progress,
                                   allow_download=bool(cfg["auto_java"]))
        if not found["path"]:
            raise RuntimeError(f"没有找到 Java {required}。请在设置里指定 Java 路径，或安装后重试。")
        if found["major"] < required:
            raise RuntimeError(
                f"当前 Java 版本过低（{found['major']}），{vid} 需要 Java {required} 或更高。")
        self._append(f"[Aloxaz] 使用 Java：{found['path']}（{found['major']}，{found['source']}）")

        prepare_natives(cfg, vjson)
        cmd = build_command(cfg, vjson, account, found["path"])

        os.makedirs(cfg.logs_dir, exist_ok=True)
        self.log_path = os.path.join(cfg.logs_dir,
                                     f"launch-{vid}-{time.strftime('%Y%m%d-%H%M%S')}.log")
        self._append(f"[Aloxaz] 启动参数：-cp <{len(cmd)} 个参数> {vjson.get('mainClass')}")

        creationflags = 0

        self.proc = subprocess.Popen(
            cmd, cwd=cfg.game_dir,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, encoding="utf-8", errors="replace", bufsize=1,
            creationflags=creationflags,
        )
        self.version = vid
        self.started_at = time.time()
        self.exit_code = None

        logf = open(self.log_path, "w", encoding="utf-8", errors="replace")
        logf.write("# 完整启动命令：\n# " + " ".join(shlex.quote(c) for c in cmd) + "\n")

        def pump():
            try:
                for line in self.proc.stdout:  # type: ignore[union-attr]
                    raw = line.rstrip("\n")
                    logf.write(raw + "\n")
                    logf.flush()
                    clean = _clean_log(raw)
                    if clean.strip():
                        self._append(clean)
            except Exception:  # noqa: BLE001
                self._append("[Aloxaz] 日志读取中断：" + traceback.format_exc(limit=1))
            finally:
                code = self.proc.wait() if self.proc else None
                self.exit_code = code
                self._append(f"[Aloxaz] 游戏进程已退出，返回码 {code}")
                logf.close()

        threading.Thread(target=pump, daemon=True).start()
        return {"ok": True, "pid": self.proc.pid, "log": self.log_path}

    def launch_async(self, vid: str, progress=None) -> dict:
        """后台准备（可能包含 Java 下载）并启动，立即返回。"""
        if self.is_running() or self.preparing:
            raise RuntimeError("游戏已经在运行或正在启动")
        self.preparing = True
        self.error = ""

        def run():
            try:
                self.launch(vid, progress)
            except Exception as e:  # noqa: BLE001
                self.error = str(e)
                self._append("[Aloxaz] 启动失败：" + str(e))
            finally:
                self.preparing = False

        threading.Thread(target=run, daemon=True).start()
        return {"ok": True, "started": True}

    def stop(self) -> dict:
        if not self.is_running():
            return {"ok": False, "message": "游戏没有在运行"}
        try:
            self.proc.terminate()  # type: ignore[union-attr]
            for _ in range(20):
                if self.proc.poll() is not None:
                    break
                time.sleep(0.25)
            else:
                self.proc.kill()  # type: ignore[union-attr]
        except Exception as e:  # noqa: BLE001
            return {"ok": False, "message": str(e)}
        return {"ok": True}