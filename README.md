# tmux-pocket

[![Build & Verify](https://github.com/Whning0513/tmux-pocket/actions/workflows/build-apk.yml/badge.svg)](https://github.com/Whning0513/tmux-pocket/actions/workflows/build-apk.yml)

**内网 Linux 服务器主动外连公网中继 + 手机/桌面端轻量微操的 `tmux` 远程监工工具（v2.0）。**

无需 SSH、无需公网 IP、无需 Frp/Tailscale 等内网穿透客户端；终端画面与控制指令全程端到端加密（`E2E_PSK`），支持 `v2:` `zlib` 透明压缩与 0 依赖单文件 Python 守护进程。

## 架构总览

```mermaid
flowchart LR
  subgraph Intranet["内网 GPU 服务器 (无公网 IP)"]
    TMUX["tmux sessions (0..7, 8..12, ...)"]
    AGENT["agent/tmux_agent.py<br/>Python 3 标准库 · 零依赖"]
    WD["agent_watchdog.sh + cron<br/>自愈守护 + 2h 自动循环"]
    TMUX <--> AGENT
    WD --> AGENT
  end

  subgraph Edge["公网无状态中继 (只见密文)"]
    CF["Cloudflare Workers + Durable Object<br/>(SQLite 持久化状态 + 内置 PWA)"]
    FA["relay/relay_fastapi.py<br/>(可选自建备用中继)"]
  end

  subgraph Client["终端控制端 (手机 / 桌面)"]
    APK["原生 Android App<br/>Kotlin + Jetpack Compose"]
    PWA["内置 Web / PWA<br/>桌面 & 移动端自适应"]
  end

  AGENT -- "HTTPS 主动出站<br/>v2: zlib + E2E 密文" --> CF
  APK -- "5G / Wi-Fi<br/>主/备中继自动故障转移" --> CF
  PWA -- "一键链接免密导入" --> CF
  APK -. "主线故障自动切换" .-> FA
```

## 核心特性 (v2.0)

- **端到端加密 + `v2:` `zlib` 透明压缩**：`PBKDF2-HMAC-SHA256` (100k 轮) + `HMAC-SHA256` CTR 流加密 + Encrypt-then-MAC，Python / Web Crypto / Kotlin 三端字节级互通；自动协商 `v2:` 压缩，终端负载体积下降约 5–10 倍，同时完全向下兼容 `v1:` 客户端。
- **按需高频同步 + 自愈守护**：前台查看时 1 秒高频同步，切后台退回极轻量心跳；服务端内置 `agent_watchdog.sh` + `crontab` 自愈与定期循环重启，Durable Object 持久化防休眠丢屏，客户端 3 次防抖消除瞬断误报。
- **远程新建会话 (`+`) & 多会话总览**：原生支持 `0..7` 翻页与远程 `+` 一键新建 `8..12` 或自定义命名会话，支持恒常小标题别名、后台自动预加载与红/绿/蓝状态角标。
- **极客方角美学 & 4 套皮肤**：全界面硬朗方角终端风，内置 `GitHub Dark` / `Matrix` / `Gruvbox` / `Daylight` 4 套主题一键切换。
- **精准交互与防丢机制**：
  - **一键复制最新回复**：智能剥离终端装饰线与思考块（适配 Claude Code / Codex / Gemini CLI / `</think>`），并支持点击任意行标“从此行复制到末尾”。
  - **ANSI 真彩 + 表格自适应横向滚动** + 长横线自适应渲染。
  - **草稿防丢**：未发送文本自动本地暂存，仅在服务端返回 `200 OK` 后才清空输入框。
  - **页内搜索 (`Ctrl+F` / 搜索按钮)**：关键词高亮、命中计数与 `↑`/`↓` 快速跳转。
  - **双指缩放 / `Ctrl+滚轮` 调字号**：支持 `2pt` ~ `24pt` 无级缩放。
  - **GPU 显存与归属者监控**：顶栏一键展开查看每张卡利用率、显存与占用用户。
  - **任务完成/异常通知**：支持应用内/浏览器桌面通知，以及服务端可选 `NOTIFY_WEBHOOK` 扩展钩子。
  - **备用中继自动故障转移**：可配置备用 Relay URL，主线路连续失败 3 次自动无感切换。
  - **Android 应用内自动更新**：持久签名密钥支持新版本覆盖安装，保留全部连接配置与惯用语。

## 目录结构

```text
tmux-pocket/
├── agent/
│   └── tmux_agent.py                # 服务器端单文件守护脚本（Python 3 标准库，零 pip 依赖）
├── agent_watchdog.sh                # flock 单例看门狗 + 日志轮转 + 2h 自动循环重启
├── install_agent.sh                 # 服务器一键安装与免密链接生成脚本
├── relay/
│   ├── wrangler.toml                # Cloudflare Workers + 单 Durable Object (SQLite) 配置
│   ├── package.json
│   ├── src/worker.js                # Cloudflare Workers 中继 + 托管 PWA
│   ├── pwa/index.html               # 桌面/移动端自适应 PWA
│   └── relay_fastapi.py             # 自建备用中继（FastAPI / Python stdlib 自动回退）
├── android/                         # 原生 Android 客户端（Kotlin + Jetpack Compose）
├── tests/
│   ├── test_e2e_and_integration.py  # Python <-> Web Crypto v1/v2 加密 + 中继全链路测试
│   └── test_web_crypto_interop.mjs  # Web Crypto 互通与回复切片单测
└── .github/workflows/
    └── build-apk.yml                # GitHub Actions CI（跨端测试 + Android 单测 + APK 发布）
```

## 快速开始

### 1. 部署公网中继

#### 方案 A：Cloudflare Workers（推荐，免费额度足够日常使用）

```bash
cd relay
npm install
npx wrangler login
npx wrangler secret put RELAY_TOKEN   # 输入自定义鉴权 Token
npx wrangler deploy
```

#### 方案 B：自有公网服务器备用中继 (`relay_fastapi.py`)

```bash
RELAY_TOKEN="你的鉴权Token" python3 relay/relay_fastapi.py --host 0.0.0.0 --port 8787
```

### 2. 内网服务器一键部署 Agent

```bash
RELAY_URL="https://tmux-pocket-relay.<你的子域>.workers.dev" ./install_agent.sh
```

脚本会自动生成 `.env`（若不存在）、配置 `crontab` 自愈守护并启动 `agent_watchdog.sh`，最后打印一条**一键连接 URL**（含 `#node=...&token=...&psk=...` 哈希片段，纯前端本地解析不经过服务器日志）。

常用可选环境变量（写入 `.env`）：
- `DEFAULT_SESSION_CWD`：远程 `+` 新建会话时的默认工作目录（默认 `$HOME`）。
- `NOTIFY_WEBHOOK`：可选 Webhook URL，当任意会话首次进入 `error` 或 `done` 状态时 POST JSON 事件。
- `http_proxy` / `https_proxy`：若内网需经本地代理出站，可在 `.env` 中指定。

### 3. 手机端 / 桌面端连接

- **Web / PWA**：直接用手机或电脑浏览器打开脚本输出的**一键连接 URL**即可自动导入并连接（支持“添加到主屏幕”）。
- **Android APK**：前往 [Releases](https://github.com/Whning0513/tmux-pocket/releases) 下载最新 `app-release.apk` 安装，在设置页顶部粘贴一键连接 URL 即可自动填充全部配置。

## 本地验证测试

```bash
node --check relay/src/worker.js
node tests/test_web_crypto_interop.mjs
python3 tests/test_e2e_and_integration.py
```

## 安全设计

- **传输鉴权**：所有 `/api/*` 均校验 `Authorization: Bearer <RELAY_TOKEN>`。
- **端到端加密 (`v1` / `v2`)**：`PBKDF2-HMAC-SHA256` (100,000 次迭代) 派生独立加密密钥与认证密钥，`HMAC-SHA256` CTR 流加密 + Encrypt-then-MAC；`v2:` 在加密前进行 RFC 1950 `zlib` 压缩（Compress-then-Encrypt-then-MAC）。中继侧永不持有 `E2E_PSK`，仅转发和缓存密文。
