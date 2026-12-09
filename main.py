#!/usr/bin/env python3
"""Aloxaz Launcher 入口。

用法：
    python main.py                  # 启动并打开界面
    python main.py --lan            # 允许手机（同局域网）访问
    python main.py --port 9000
    python main.py --dryrun 1.21.4  # 只打印启动命令，不真正启动
"""
from __future__ import annotations

import argparse
import os
import shlex
import socket
import sys
import threading
import webbrowser

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from aloxaz import __version__, auth, java as javamod, launch as launchmod, server, versions  # noqa: E402
from aloxaz.paths import Accounts, Config, system_name  # noqa: E402


def pick_port(host: str, port: int) -> int:
    for p in range(port, port + 20):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.bind((host, p))
                return p
            except OSError:
                continue
    raise SystemExit("找不到可用端口，请用 --port 指定")


def cmd_dryrun(cfg: Config, vid: str):
    cfg.ensure_dirs()
    vjson = versions.fetch_version_json(cfg, vid)
    accounts = Accounts(cfg)
    account = accounts.current or auth.offline_account(cfg["player_name"] or "Aloxaz")
    java_info = javamod.find_java(cfg, (vjson.get("javaVersion") or {}).get("majorVersion"))
    print(f"版本：{vid}  所需 Java：{(vjson.get('javaVersion') or {}).get('majorVersion')}")
    print(f"Java：{java_info['path'] or '未找到'}（{java_info['major']}，{java_info['source']}）")
    print(f"已安装：{versions.is_installed(cfg, vid)}")
    cmd = launchmod.build_command(cfg, vjson, account, java_info["path"] or "java")
    print("\n启动命令：")
    print(" ".join(shlex.quote(c) for c in cmd))


def main():
    parser = argparse.ArgumentParser(description="Aloxaz Launcher")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--host", default=None, help="默认仅本机 127.0.0.1")
    parser.add_argument("--lan", action="store_true", help="允许局域网访问（手机遥控）")
    parser.add_argument("--no-browser", action="store_true")
    parser.add_argument("--data-dir", default=None)
    parser.add_argument("--dryrun", default=None, help="打印指定版本的启动命令")
    parser.add_argument("--version", action="store_true")
    args = parser.parse_args()

    if args.version:
        print(__version__)
        return

    cfg = Config(args.data_dir)
    cfg.ensure_dirs()

    if args.dryrun:
        cmd_dryrun(cfg, args.dryrun)
        return

    host = args.host or ("0.0.0.0" if args.lan else "127.0.0.1")
    port = pick_port(host, args.port)
    server.current_port = port
    httpd = server.make_server(cfg, host, port)

    url = f"http://127.0.0.1:{port}"
    print("=" * 58)
    print(f"  Aloxaz Launcher v{__version__}  |  {system_name()}")
    print(f"  界面地址：{url}")
    if args.lan:
        print(f"  手机访问：{server.lan_url(port)}  （需与电脑同一 Wi-Fi）")
    print(f"  数据目录：{cfg.data_dir}")
    print("  按 Ctrl+C 退出")
    print("=" * 58)

    if not args.no_browser:
        threading.Timer(0.8, lambda: webbrowser.open(url)).start()

    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n再见！")
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()