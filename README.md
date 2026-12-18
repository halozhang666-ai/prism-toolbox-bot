# Prism 工具箱（开源版）

面向网易《我的世界》基岩版**租赁服**的 Android 机器人工具箱。通过机器人账号登录服务器，在服务器内自动执行建筑导入/导出、像素画绘制、音乐播放等批量操作。

**当前版本：v1.0.5-beta.2** · 主语言：Go 1.26+（Android 通过 JNI 嵌入）

---

## 一、能力边界（能做什么 / 不能做什么）

### ✅ 能做什么

| 能力 | 说明 |
|------|------|
| **建筑导入** | 支持 `.mcstructure`、`.schematic`、`.mcworld`、`.bdx` 四种格式；三遍放置引擎（含方块实体 NBT 标准化）、断点续传、预清空、指令方块朝向还原 |
| **建筑导出** | 将服务器内区域导出为 `.mcstructure` / `.mcworld` 等；分块导出、3D 体素预览 |
| **像素画 / 地图画** | 图片转方块像素画，66 种颜色方块 + CIELAB 感知色差自动匹配 |
| **自由绘制** | 在悬浮窗/网页上涂鸦，实时放置到服务器 |
| **音乐播放** | MIDI 解析 + 服务器内实时播放（唱片机/音符盒） |
| **媒体播放** | ASCII 帧视频/图片播放 |
| **飞行与寻路** | 机器人自动飞行、寻路移动、到达指定坐标 |
| **指令方块工程** | 批量生成/处理命令方块相关结构 |
| **物品制造 / 皮肤** | 服务器内自动合成物品、处理皮肤 |
| **AI 助手** | 内置 AI 对话助手，可通过调用 Lua API / 插件函数辅助操作 |
| **Lua 插件系统** | 加载、运行、管理 Lua 插件，自定义自动化逻辑 |
| **多机器人** | 多账号并行调度（注：多机器人导入模式无断点/恢复） |
| **Web 界面** | 单文件 Web UI（Three.js 3D 预览、SSE 实时更新、飞行/绘制/设置等面板） |
| **Android 壳** | 悬浮窗、常驻服务、通知、开机自启、全屏钢琴/悬浮窗页面 |

### ⚠️ 不能做什么（限制与依赖）

- **不是独立单机工具**：必须连接一个运行中的网易基岩版**租赁服**，并用机器人账号登录后才能执行操作；没有服务器就没有功能。
- **依赖网易 MCBE 协议栈**：通过 `flowers-for-machines`（基于 PhoenixBuilder 的 MCBE 协议栈）与服务器通信，仅面向网易基岩版租赁服环境，不适用于 Java 版 / 其他服务器。
- **在线功能需要服务端**：登录、虚拟币（Nuts）、文件/插件市场、版本检查、AI 代理等在线能力连接作者提供的认证服务端。自建部署需自行替换服务端地址（见「在线功能」）。
- **多机器人导入无断点/恢复**：单机导入有断点续传，多机器人并行导入模式没有。
- **不保证跨版本兼容**：随网易 MCBE 协议更新，旧版本可能失效，需同步更新协议栈。
- **构建 APK 需自行签名**：开源版不含任何签名密钥，发布 APK 前需准备自己的 keystore（见「构建」）。

---

## 二、目录结构

```
prism-toolbox-public/
├── bot-apk/                  # Go 编写的机器人服务端 + Android 壳
│   ├── *.go                  # 主程序（package main），HTTP 服务器 + 机器人连接 + 任务调度
│   ├── building/             # 建筑格式解析与放置：mcstructure/schematic/mcworld/bdx 解析器、
│   │                         #   三遍放置引擎 importer.go、方块实体 NBT 标准化、统计与 3D 预览
│   ├── media/                # 媒体模块：颜色方块匹配（CIELAB 感知色差）、MIDI 解析、ASCII 帧播放
│   ├── config/               # JSON 持久化配置
│   ├── state/                # BoltDB 断点（checkpoint）、任务控制器
│   ├── prism/                # 认证服务端 API 客户端（登录、虚拟币 Nuts、市场、版本检查）
│   ├── frontend/             # 单文件 Web UI（Three.js 3D 预览、SSE 实时更新、各功能面板）
│   │   └── js/pages|features # 页面与功能模块（建筑/地图画/音乐/飞行/绘制/插件/AI 等）
│   ├── android/              # Android 壳：MainActivity / KeepService / 悬浮窗 / AndroidManifest
│   ├── cmd/                  # 独立小工具（如 parse_mcworld 解析器）
│   ├── flowers-for-machines/ # AGPL-3.0 协议栈本地副本（经 go.mod replace 引入）
│   ├── skills/               # 机器人技能文档（基岩版指令 / 展示实体等）
│   ├── go.mod / go.sum       # Go 模块与依赖
│   └── docs/ 说明见下
├── flowers-for-machines/     # AGPL-3.0 依赖随源码分发的顶层副本（满足许可证要求）
├── docs/                     # 构建 / API / 飞行参考文档、各版本 CHANGELOG
├── LICENSE                   # GNU AGPL-3.0
└── README.md
```

### 核心文件（bot-apk/）

| 文件 | 职责 |
|------|------|
| `main.go` | HTTP 服务器入口：API 路由、SSE Hub、文件上传下载 |
| `bot.go` / `bot_conn.go` | 底层机器人连接：登录、心跳、BotManager 连接/断开/OP 确认 |
| `task_dispatch.go` | 中央任务调度器：导入（两遍+断点）、导出（分块）、像素画、进度条 |
| `building/importer.go` | 三遍放置引擎 |
| `media/color.go` | 66 种颜色方块 + CIELAB 感知色差匹配 |
| `libmain.go` | Android JNI 入口（`//go:build android`） |

---

## 三、构建

### 桌面运行（无需 Android）

```bash
cd bot-apk
go run .   # 启动在 :8080，浏览器打开 http://localhost:8080
```

`libmain.go` 带 `//go:build android` 约束，桌面编译时自动排除，使用 `main_native.go`。

### Android 交叉编译 + 签名

```bash
cd bot-apk
mkdir -p android/app/src/main/jniLibs/arm64-v8a

# 1) 编译 Go → ARM64 共享库（Go 1.23+ 必须加 -checklinkname=0）
CC=/path/to/ndk/aarch64-linux-android21-clang \
CGO_ENABLED=1 GOOS=android GOARCH=arm64 \
go build -ldflags="-s -w -checklinkname=0" -buildmode=c-shared \
  -o android/app/src/main/jniLibs/arm64-v8a/libprism.so .

# 2) 编译 APK
cd android && ANDROID_HOME=/path/to/sdk ./gradlew assembleRelease

# 3) 签名（务必用 apksigner，勿用 jarsigner）
apksigner sign --ks 你的.keystore --out 输出.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

> **重要**：开源版不含任何签名密钥。构建发布 APK 前请自备 keystore。签名混用 `jarsigner` 会破坏 native lib 提取路径，导致 `INSTALL_FAILED_INVALID_APK`。

详细规范见 [`docs/01-build-and-release.md`](docs/01-build-and-release.md)。

---

## 四、在线功能

登录、虚拟币（Nuts）、文件/插件市场、版本检查、公告、AI 代理等在线功能连接**作者提供的认证服务端**。开源版按维护者决定保留服务端地址，因此构建后可直接连接作者服务器使用在线功能；自建部署则需替换 `prism/` 包与 `config/config.go` 中的服务端地址。

---

## 五、关于隐私

为保护作者，本开源版**不包含**：

- 各签名密钥（`release.keystore`、`debug.keystore`、`market_priv.pem` 等）
- P2P 出口节点（`node_exit.go`）
- 网络抓包、调试日志、测试地图世界、构建产物（APK）
- 私有设计文档

---

## 六、协议

本仓库整体遵循 **GNU AGPL-3.0**。详见 [LICENSE](LICENSE)。

`flowers-for-machines` 协议栈同样为 AGPL-3.0，随源码分发。
