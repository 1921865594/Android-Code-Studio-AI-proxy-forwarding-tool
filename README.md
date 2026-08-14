# AI转发（AI Proxy Forwarder）

一个运行在 Android 设备上的本地 AI API 代理转发服务。它将手机上的 DeepSeek API（OpenAI 兼容接口）包装成本地可发现的模型服务，使 Android Studio 等开发工具的 Local Provider 可以直接发现并调用 `deepseek-reasoner` 模型。

## 目录

- [项目简介](#项目简介)
- [核心特性](#核心特性)
- [架构设计](#架构设计)
- [工作原理](#工作原理)
- [支持的 API 端点](#支持的-api-端点)
- [快速开始](#快速开始)
- [配置说明](#配置说明)
- [权限要求](#权限要求)
- [项目结构](#项目结构)
- [技术栈](#技术栈)
- [构建指南](#构建指南)
- [日志与调试](#日志与调试)
- [注意事项](#注意事项)
- [版本历史](#版本历史)

---

## 项目简介

**应用名称**：AI转发

**包名**：`com.aizhuanfa.ai`

**当前版本**：1.1（versionCode 2）

该项目通过内嵌 `NanoHTTPD` 在 Android 设备上启动一个本地 HTTP 服务器，监听 `127.0.0.1:11434`（默认），将接收到的 OpenAI 兼容请求转发至上游 DeepSeek API。它同时兼容 Ollama API 格式，便于不同工具接入。

## 核心特性

- **OpenAI 兼容转发**：支持 `/v1/chat/completions`、`/v1/completions` 标准端点，可直接对接各类 OpenAI SDK。
- **Ollama API 兼容**：支持 `/api/chat`、`/api/generate`、`/api/tags` 等端点，方便接入 Ollama 生态工具。
- **模型强制重写**：无论客户端传入何种模型名，均重写为配置的 `realModel`（默认 `deepseek-reasoner`），避免模型不匹配。
- **DeepSeek Reasoner 强制开启**：当上游模型为 `deepseek-reasoner` 时，自动注入 `thinking_enabled`、`deep_think`、`reasoning_effort` 等参数，确保深度思考模式始终开启。
- **流式响应支持**：支持 SSE（Server-Sent Events）流式输出，实时转发上游响应。
- **持久化配置**：通过 `SharedPreferences` 保存配置，服务重启自动恢复。
- **前台服务保活**：以前台服务方式运行，降低系统回收概率，支持 Root 设备进一步保活。
- **完整日志系统**：日志同时输出到 Logcat、本地文件与应用内广播，便于调试。
- **自动权限引导**：启动时自动检查存储、电池优化、通知、悬浮窗等权限，逐一引导用户开启。
- **全局崩溃捕获**：`App.kt` 注册全局未捕获异常处理器，崩溃信息写入日志文件。

## 架构设计

```
┌─────────────────────────────────────────────────────────┐
│                      Android 设备                        │
│                                                         │
│  ┌──────────────┐   Intent + 配置    ┌──────────────┐  │
│  │ MainActivity │ ─────────────────▶ │ ProxyService │  │
│  │  (UI / 配置)  │                    │ (前台服务)    │  │
│  └──────────────┘                    └──────┬───────┘  │
│                                             │           │
│                                      ┌──────▼───────┐  │
│                                      │  ProxyServer │  │
│                                      │ (NanoHTTPD)  │  │
│                                      └──────┬───────┘  │
│                                             │           │
│                                    ┌────────▼────────┐ │
│                                    │   OkHttpClient  │ │
│                                    └────────┬────────┘ │
└─────────────────────────────────────────────┼──────────┘
                                              │
                                              ▼
                                    DeepSeek API / 上游服务
```

### 核心组件

| 组件 | 职责 |
|------|------|
| `MainActivity` | 配置界面、权限引导、服务启动/停止、日志展示 |
| `ProxyService` | 前台服务生命周期管理、配置加载/保存、HTTP 服务器托管 |
| `ProxyServer`（内部类） | NanoHTTPD 服务器，处理所有 HTTP 请求、协议转换、上游转发 |
| `App` | 全局崩溃捕获、日志文件初始化 |

## 工作原理

1. **启动阶段**：`MainActivity` 收集界面配置，通过 Intent 启动 `ProxyService`。
2. **服务初始化**：`ProxyService` 读取持久化配置，创建通知渠道，启动 `ProxyServer`。
3. **请求处理**：`ProxyServer.serve()` 根据 URI 和 HTTP 方法路由到对应处理器。
4. **请求转换**：将请求 JSON 标准化，强制写入目标模型名，注入 DeepSeek 深度思考参数。
5. **上游转发**：使用 OkHttp 向配置的 `targetApi` 发起请求，携带 API Key。
6. **响应回传**：将上游响应（含流式 SSE）转发回客户端。

## 支持的 API 端点

### OpenAI 兼容端点

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/v1/chat/completions` | 聊天补全（支持流式） |
| POST | `/chat/completions` | 聊天补全（别名） |
| POST | `/v1/completions` | 文本补全（自动转为聊天格式） |
| GET | `/v1/models` | 模型列表 |
| GET | `/models` | 模型列表（别名） |
| GET | `/v1/models/{model}` | 单模型详情 |

### Ollama 兼容端点

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/chat` | 聊天对话 |
| POST | `/api/generate` | 文本生成 |
| POST | `/api/show` | 模型信息 |
| GET | `/api/tags` | 模型标签列表 |
| GET | `/api/version` | 服务版本 |

### 健康检查

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/` | 健康检查 |
| GET | `/health` | 健康检查 |
| GET | `/v1/health` | 健康检查 |

## 快速开始

### 前置条件

- Android 10（API 29）及以上设备
- 可用的 DeepSeek API 访问权限
- （可选）Android Studio 或支持 OpenAI/Ollama 协议的客户端

### 步骤

1. **安装并启动应用**：将 APK 安装到设备，打开 AI转发应用。
2. **配置上游参数**：填写上游 API 地址、API Key、模型名称。
3. **授权权限**：跟随引导开启存储、电池优化、通知、悬浮窗权限（建议开启）。
4. **启动服务**：点击「启动本地代理转发」按钮。
5. **验证服务**：在浏览器或客户端访问 `http://127.0.0.1:11434/v1/models`，确认返回模型列表。

### 在 Android Studio 中使用

1. 确保手机与开发机处于同一网络（或使用 ADB 端口转发）。
2. 在 Android Studio 中配置 Local Provider，地址填写 `http://127.0.0.1:11434`。
3. 从模型列表中选择 `deepseek-reasoner`。
4. API Key 由代理在手机内部自动注入，无需在客户端填写。

## 配置说明

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `targetApi` | `http://127.0.0.1:8765/v1` | 上游 API 基地址 |
| `apiKey` | 内置默认值（见源码） | 上游 API 认证密钥 |
| `modelName` | `deepseek-reasoner` | 对外展示/暴露的模型名 |
| `realModel` | `deepseek-reasoner` | 实际转发至上游的模型名 |
| `proxyHost` | `127.0.0.1` | 本地监听地址 |
| `proxyPort` | `11434` | 本地监听端口 |

> **安全提示**：默认 API Key 已硬编码在源码中。请勿在生产环境使用默认密钥，务必替换为自己的 API Key。

### 配置持久化

所有配置通过 `SharedPreferences`（`proxy_config`）持久化存储，服务重启后自动加载。

## 权限要求

| 权限 | 用途 |
|------|------|
| `INTERNET` | 访问上游 API |
| `ACCESS_NETWORK_STATE` | 检查网络状态 |
| `WAKE_LOCK` | 保持设备唤醒 |
| `POST_NOTIFICATIONS` | Android 13+ 前台服务通知 |
| `FOREGROUND_SERVICE` | 前台服务运行 |
| `FOREGROUND_SERVICE_DATA_SYNC` | 前台服务类型声明 |
| `MANAGE_EXTERNAL_STORAGE` | Android 11+ 日志文件写入 |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗展示（保活辅助） |

### 权限检查流程

应用按以下顺序自动引导用户授权：

```
存储权限（Android 11+）→ 电池优化白名单 → 通知权限 → 悬浮窗权限
```

若设备具有 Root 权限，应用会尝试调整 `oom_score_adj` 以提高后台存活率。

## 项目结构

```
app/src/main/
├── kotlin/com/aizhuanfa/ai/
│   ├── App.kt                    # Application 类，全局崩溃捕获
│   ├── MainActivity.kt           # 主界面、权限引导、服务控制
│   └── service/
│       └── ProxyService.kt       # 前台服务 + NanoHTTPD 服务器
├── res/
│   ├── layout/
│   │   ├── activity_main.xml     # 主界面布局
│   │   └── dialog_settings.xml   # 设置/日志对话框
│   ├── values/                   # 颜色、字符串、主题
│   └── xml/                      # 备份/数据提取规则
└── AndroidManifest.xml           # 应用清单
```

## 技术栈

| 技术 | 版本 | 说明 |
|------|------|------|
| Kotlin | JVM 17 | 主要开发语言 |
| NanoHTTPD | 2.3.1 | 轻量级 HTTP 服务器 |
| OkHttp | 4.12.0 | 上游 HTTP 客户端 |
| AndroidX | 最新稳定版 | AppCompat、Core、Lifecycle |
| Material Components | 最新稳定版 | Material Design 3 UI |
| Kotlin Coroutines | 1.8.1 | 异步任务处理 |
| org.json | Android 内置 | JSON 解析与构建 |

## 构建指南

### 环境要求

- Android Studio 最新稳定版
- JDK 17
- Android SDK 36
- Gradle 8.x（随项目配置）

### 构建步骤

```bash
# 克隆或导入项目后，在项目根目录执行：
./gradlew assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`

### 关键构建配置

```groovy
compileSdk 36
minSdk 29
targetSdk 34
```

## 日志与调试

### 日志输出位置

1. **Logcat**：`TAG = "ProxyService"` 或 `"App"`
2. **本地文件**：`{externalFilesDir}/logs/proxy.log`
3. **应用内广播**：`MainActivity.ACTION_LOG_UPDATE`（`com.aizhuanfa.ai.LOG_UPDATE`）

### 日志级别

- `ℹ️` 信息类日志
- `📡` 请求接收日志
- `📥` 请求体接收日志
- `📤` 上游请求体日志（截断至 4000 字符）
- `⬅️` 上游响应头日志
- `📄` 上游响应体日志（截断至 4000 字符）
- `✅` 成功日志
- `⚠️` 警告日志
- `❌` 错误日志
- `🔁` 模型重写提示
- `🧠` DeepSeek 深度思考开启提示

### 崩溃日志

`App.kt` 注册全局未捕获异常处理器，崩溃信息自动附加到 `proxy.log` 文件，同时广播到 Activity。

## 注意事项

1. **安全警告**：源码中硬编码了默认 API Key，请务必替换。
2. **网络环境**：上游 API 地址 `127.0.0.1:8765` 指向设备本机，若上游在远程服务器，需修改配置。
3. **端口冲突**：本地监听端口 `11434` 可能与其他服务冲突，可在界面修改。
4. **流式响应**：流式转发采用 `chunked` 编码，客户端需支持 SSE 解析。
5. **深度思考强制开启**：当模型为 `deepseek-reasoner` 时，以下参数会被强制注入到每个请求中：
   - `thinking_enabled=true`
   - `deep_think=true`
   - `enable_thinking=true`
   - `thinking=true`
   - `reasoning_effort=medium`
   - `reasoning={"effort":"medium"}`
6. **模型重写**：所有请求的 `model` 字段都会被重写为 `realModel`，客户端传入的模型名仅用于判断是否需要触发深度思考注入。
7. **后台保活**：建议开启电池优化白名单与悬浮窗权限；Root 设备可获得更强保活能力。

## 版本历史

### v1.1（当前）

- 新增 DeepSeek Reasoner 深度思考强制开启逻辑
- 新增 Ollama API 完整兼容层
- 新增流式响应支持
- 新增自动权限引导流程
- 新增全局崩溃捕获
- 优化日志输出与截断策略

### v1.0

- 初始版本，支持基础 OpenAI 兼容转发

---

**License**：未指定。使用前请确认上游 API 的使用条款。
