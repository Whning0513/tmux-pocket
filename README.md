# tmux-pocket

内网服务器主动外连公网中继 + 手机端轻量交互的 `tmux` 远程监工与微操工具。无需 SSH、无需内网穿透客户端，支持端到端加密（E2E PSK）与按需高频同步。

## 目录结构

```text
tmux-pocket/
├── agent/
│   └── tmux_agent.py                # 服务器端单文件守护脚本（仅 Python 3 标准库，零依赖）
├── relay/
│   ├── wrangler.toml                # Cloudflare Workers + 单 Durable Object 配置
│   ├── package.json
│   ├── src/worker.js                # Cloudflare Workers 中继 + 托管 PWA
│   ├── pwa/index.html               # 移动端深色自适应 PWA 界面
│   └── relay_fastapi.py             # 自有公网机器单文件备用中继（FastAPI / stdlib 自动回退）
├── android/                         # 原生 Android 客户端（Kotlin + Jetpack Compose）
├── tests/
│   ├── test_e2e_and_integration.py  # 本地端到端联调测试
│   └── test_web_crypto_interop.mjs  # Python <-> Web Crypto 互通与回复切片单测
└── .github/workflows/
    └── build-apk.yml                # GitHub Actions 自动编译 Debug/Release APK
```

## 1. 部署公网中继

### 方案 A：Cloudflare Workers（推荐，免服务器免数据库）

```bash
cd relay
npm install
npx wrangler login
npx wrangler secret put RELAY_TOKEN   # 输入你的中继鉴权 Bearer Token
npx wrangler deploy
```

部署完成后会得到 `https://tmux-pocket-relay.<你的子域>.workers.dev`：
- 手机浏览器直接访问该地址即可使用内置 PWA（支持“添加到主屏幕”）。
- 也可将此 URL 填入 Android 客户端。

### 方案 B：自有公网机器一键启动备用中继 (`relay_fastapi.py`)

```bash
# 如已安装 fastapi + uvicorn 则以 FastAPI 运行；未安装会自动回退至 Python 标准库 HTTP 服务
RELAY_TOKEN="你的鉴权Token" python3 relay/relay_fastapi.py --host 0.0.0.0 --port 8787
```

> 提示：若在手机浏览器使用 PWA，浏览器要求在 **HTTPS**（或 `localhost`）下才开放 Web Crypto API；自有公网机器建议前置 Caddy / Nginx 反代自动签发 HTTPS 证书，或直接使用原生 Android APK。

## 2. 服务器后台启动 `tmux_agent.py`

在无公网 IP 的内网 Linux 服务器上，一行命令后台启动（仅需 Python 3，零 pip 依赖）：

```bash
nohup env RELAY_URL="https://tmux-pocket-relay.<你的子域>.workers.dev" \
  NODE_ID="$(hostname)" \
  RELAY_TOKEN="你的鉴权Token" \
  E2E_PSK="你的端到端预共享密钥" \
  python3 /path/to/tmux-pocket/agent/tmux_agent.py > /tmp/tmux-pocket.log 2>&1 &
```

默认监控名为 `0`、`1`、`2`、`3` 的四个 `tmux` 会话：
- 手机在前台查看时（每 5 秒续期 `viewer_online_until = now + 15s`），Agent 每 **0.8 秒** 推送当前活跃会话画面并拉取指令。
- 无人查看时，自动退回每 **8 秒** 一次的轻量心跳轮询。

## 3. 手机端使用与 Android APK 构建

### 方式 A：直接使用内置 PWA
手机浏览器打开你的 Relay URL，点击左上角配置 `Relay URL`、`Node ID`、`RELAY_TOKEN` 与 `E2E_PSK` 即可。

### 方式 B：GitHub Actions 自动云端编译 APK（无需本地 Android Studio）
1. 将本仓库推送到你的 GitHub 私有仓库（`main` 或 `master` 分支）。
2. GitHub Actions 会自动触发 `.github/workflows/build-apk.yml`：
   - 运行 JVM 单元测试（`E2ECipher` 与 `ReplyExtractor`）；
   - 编译生成 Debug 与 Release APK。
3. 在仓库的 **Actions -> Build Android APK -> Artifacts** 中下载 `tmux-pocket-release-apk` 或 `tmux-pocket-debug-apk` 安装到手机即可。

### 方式 C：本地编译 APK

```bash
cd android
gradle testDebugUnitTest assembleRelease
# 输出路径: android/app/build/outputs/apk/release/app-release.apk
```

## 4. 本地自测验证

```bash
node tests/test_web_crypto_interop.mjs
python3 tests/test_e2e_and_integration.py
```

## 安全与加密说明

- **传输鉴权**：所有 `/api/*` 请求均校验 `Authorization: Bearer <RELAY_TOKEN>`。
- **端到端加密 (`tmux-pocket-e2e-v1`)**：终端画面与下发指令在 `tmux_agent.py` 和手机端之间通过 `PBKDF2-HMAC-SHA256`（100,000 次迭代）派生独立加密密钥与 MAC 密钥，采用 `HMAC-SHA256` CTR 流加密 + Encrypt-then-MAC 校验，中继侧仅存储密文。
