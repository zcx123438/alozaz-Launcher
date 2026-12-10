# Aloxaz Launcher

一个全新风格的 Minecraft 启动器。**纯 Python 标准库实现，零第三方依赖**（从源码运行需 Python 3.9+；Windows 便携版已内置运行时），下载、登录、启动全部自己完成，不依赖官方启动器。

界面是本地 Web UI：启动后自动打开浏览器，同时也适配手机浏览器，可以在同一个 Wi-Fi 下用手机遥控电脑上的游戏。

## 下载

前往 [Releases 页面](https://github.com/zcx123438/alozaz-Launcher/releases) 按平台下载，双击即可使用：

| 平台 | 附件 | 说明 |
| --- | --- | --- |
| Windows | `AloxazLauncher-Windows.zip` | 便携版，已内置 Python 运行时。解压到任意目录后双击 `AloxazLauncher.exe`，**无需另外安装 Python** |
| macOS | `AloxazLauncher-macOS.zip` | 解压出 `Aloxaz Launcher.app`，拖进「应用程序」即可；需系统有 Python 3.9+。包内附「制作 DMG.command」可生成 DMG 安装镜像 |
| Linux | `AloxazLauncher-Linux.zip` | 内含 `.deb` 安装包，解压后执行 `sudo dpkg -i aloxaz-launcher_1.1.0_all.deb` |

> 首次运行被系统拦截属正常：Windows SmartScreen 点「更多信息 → 仍要运行」；macOS 提示「无法验证开发者」时右键 → 打开（或执行 `xattr -dr com.apple.quarantine "/Applications/Aloxaz Launcher.app"`）。三个包都自带完整源码，可自行查看。

## 功能

- **微软登录**：设备码（Device Code）授权流程，不用在启动器里输密码，也支持 refresh token 自动续期
- **离线登录**：填个名字就能玩，UUID 按官方规则由名字生成，单机 / 局域网联机正常
- **版本管理**：正式版 / 快照 / 已安装筛选，一键安装，实时显示阶段、百分比、速度
- **依赖自动搞定**：客户端 jar、libraries（含各平台原生库）、资源索引与 3000+ 资源文件全部自动下载校验
- **Java 自动匹配**：检测系统 Java，版本不够时自动下载 Mojang 官方运行时（jre-legacy / gamma / delta / epsilon 等），版本需要 Java 8/17/21/25 都能对上
- **启动参数**：新旧两套格式都支持（1.7 的 `minecraftArguments` 与 1.13+ 的 `arguments` 规则系统），支持 natives 解压、log4j 配置、自定义分辨率、附加 JVM 参数
- **实时日志**：游戏输出清洗成可读文本，实时滚动，可一键结束进程
- **跨平台**：Windows 10/11、macOS、Linux 同一套代码；手机浏览器访问即用

## 快速开始

**推荐：直接下载上面的平台软件包**，双击即可运行；Windows 便携版已内置 Python，不需要另外安装。

想从源码运行（需要 Python 3.9+，Windows 安装时记得勾选 **Add Python to PATH**）：

1. 克隆本仓库或下载源码压缩包
2. 双击对应脚本：
   - Windows：`start.bat`
   - macOS：`start-mac.command`（首次可能需要 `chmod +x start-mac.command`）
   - Linux：`./start.sh`
3. 浏览器会自动打开 `http://127.0.0.1:8765`，按提示：登录 → 版本库安装 → 开始游戏

也可以直接命令行运行：

```bash
python main.py                 # 默认端口 8765，仅本机可访问
python main.py --lan           # 允许同局域网设备（手机）访问
python main.py --port 9000     # 换端口
python main.py --dryrun 1.21.4 # 只打印启动命令，用于排查
python main.py --data-dir D:\MC\Aloxaz   # 自定义数据目录
```

## 首次使用要做的两件事

**1）选账号**

- 离线账号：账号页填名字，点「使用离线账号」即可
- 微软账号：需要先填一个 Client ID（见下一节），然后账号页点「获取登录码」，浏览器打开提示的网址输入代码授权，成功后会自动进入

**2）配微软登录的 Client ID（想用正版才需要）**

微软登录必须用一个你自己名下的 Azure 应用（Mojang 的 API 只认注册过的客户端）。完全免费，三分钟搞定：

1. 打开 <https://portal.azure.com>，登录微软账号
2. 搜索「应用注册 / App registrations」→ 新建注册
3. 名称随便填，**账户类型选「个人 Microsoft 账户」**（第三项，consumers）
4. 创建后复制「应用程序(客户端) ID」，填到启动器 设置 → 微软应用 Client ID
5. 到「身份验证」页，把「允许公共客户端流」打开（Enable mobile and desktop applications / Allow public client flows = 是）

> 没有 Xbox 账号的微软账号不能登录 Minecraft，需要先去 xbox.com 建一个档案。未成年账号需要家长账号加入家庭组。

## 数据目录

默认位置（可在设置里改游戏目录）：

| 系统 | 路径 |
| --- | --- |
| Windows | `%APPDATA%\Aloxaz` |
| macOS | `~/Library/Application Support/Aloxaz` |
| Linux | `~/.aloxaz` |

```
Aloxaz/
├── config.json      # 设置
├── accounts.json    # 账号与 token
├── versions/        # 各版本 json 与客户端 jar
├── libraries/       # 依赖库
├── assets/          # 资源文件 / 索引 / log4j 配置
├── natives/         # 解压后的原生库
├── java/            # 自动下载的官方 Java 运行时
├── logs/            # 每次启动的完整日志
└── game/            # 游戏目录（存档、mods、resourcepacks 都在这里）
```

想加模组：把 Forge/Fabric 装到 `game` 目录后，用对应版本启动即可（本启动器负责原版启动链路，不内置模组加载器安装器）。

## 手机（Android）怎么用

Minecraft Java 版依赖桌面图形栈，原版客户端不能直接在 Android 上跑。所以 Android 端的用法是**手机遥控**：

1. 电脑上用 `start.bat --lan` 或 `python main.py --lan` 启动
2. 控制台会打印形如 `http://192.168.1.10:8765` 的地址
3. 手机连同一个 Wi-Fi，用浏览器打开这个地址

手机上能做的：切账号、装版本、启动/结束游戏、看日志、改设置。界面是自适应的，底部导航栏。

> 局域网模式等于把控制权开放给同网段设备，公共 Wi-Fi 下别开。真正想在手机上跑 Java 版，建议用 PojavLauncher 这类专门做了图形层移植的项目。

## 常见问题

**提示「当前 Java 版本过低」**
新版（1.20.5+ / 26.x）需要 Java 21/25。设置里打开「自动下载官方 Java」，或自己装对应版本后在设置里指定路径。

**下载很慢 / 断了**
Mojang 资源服务器在国内速度不稳定。把「下载线程」调到 24 再试；已经下好的文件会跳过，重试不会从头开始。

**端口被占用**
启动器会自动往后找可用端口，看控制台打印的实际地址。

**微软登录一直 pending**
授权页要点「继续」并确认，且账号需要已购买 Java 版。若提示 XErr=2148916233，说明该微软账号没有 Xbox 档案。

**杀毒软件报警**
启动器会启动 `java` 进程并写文件，属于正常行为；源码全在里面，可以自己看。

**Windows 版双击 exe 没反应**
先看 `%LOCALAPPDATA%\Aloxaz\logs\launcher-stdio.log`，程序自身报错写在 `%APPDATA%\Aloxaz\launcher-error.log`。

## 项目结构

```
AloxazLauncher/
├── main.py              # 入口：参数解析、启动本地服务、打开浏览器
├── aloxaz/
│   ├── paths.py         # 配置、账号存储、各平台目录
│   ├── net.py           # HTTP、并发下载、SHA1 校验、进度聚合
│   ├── versions.py      # 版本清单、规则匹配、依赖解析、安装
│   ├── auth.py          # 离线登录 + 微软设备码登录
│   ├── java.py          # Java 检测与官方运行时下载
│   ├── launch.py        # 启动命令拼装、进程与日志管理
│   └── server.py        # 本地 HTTP API + 静态资源
├── web/                 # 界面（原生 HTML/CSS/JS，无构建步骤）
├── start.bat / start-mac.command / start.sh / start-lan.bat
└── README.md
```

> 上面是源码仓库结构。平台软件包的内容略有不同：Windows 版把源码放在 `app/` 并附带 `runtime/`（内置 Python）；macOS 版把源码放在 `Aloxaz Launcher.app/Contents/Resources/app/`；Linux 版为 `.deb` 安装包。

## 说明

本项目是第三方启动器，与 Mojang / Microsoft 无关联。使用微软登录需要你自己拥有 Minecraft: Java 版。请勿用于绕过正版验证的用途。
