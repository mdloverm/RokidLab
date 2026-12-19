# RokidLab

[简体中文](./README.md) | [English](./README.en.md)

Rokid 眼镜配套手机应用。核心是一个 **AI Agent**（乐奇）：对话即可控制眼镜、调用手机能力、生成眼镜端智能体应用；同时提供应用商店、双向投屏、文件管理、ADB 工具、蓝牙手柄等配套功能。

> 设计师请参考 [UI-DESIGN.md](./UI-DESIGN.md)，开发者请参考 [DEV_GUIDE.md](./DEV_GUIDE.md)。

> ⚡ 爱发电赞助主页：[https://ifdian.net/a/rokidlab](https://ifdian.net/a/rokidlab)

> 🏪 商店 GitHub 源项目地址：[https://github.com/Anezium/RokidBrew](https://github.com/Anezium/RokidBrew)

---

## 核心：乐奇 AI Agent

乐奇是运行在手机端的 AI 助理，以 Agent 形态工作——理解意图、规划步骤、调用工具、在眼镜上语音播报结果。

### 对话与记忆

- **多模型接入**：OpenAI 兼容协议，内置 14 家供应商预设（DeepSeek / Kimi / 通义千问 / 智谱 / 火山方舟 / 硅基流动 / OpenAI / Anthropic / Gemini / xAI / OpenRouter / WorkBuddy / Trae / 自定义），也支持本地 Ollama 模型
- **多轮会话记忆**：自动携带上下文（理解「再来一首」「它是什么」等指代），超长会话用滚动摘要压缩（≤800 字 pinned system message），跨数小时不失忆
- **长期记忆**：SQLite 持久化，跨会话记住用户称呼与偏好；价值评分淘汰（importance + 访问热度 + 新近度 + 冲突合并）+ 词法/向量混合检索（RRF k=60），重启不丢失
- **知识库 RAG**：导入 txt 文档自动分块入库，BM25 词法召回 + 可选的向量语义召回（需在设置中配置嵌入模型后启用），AI 回答可引用来源
- **拍照问 AI**：眼镜拍照 → 本地 OCR（PP-OCRv4，首次需联网下载约 15MB 模型，之后离线可用）→ 知识库检索 → AI 生成答案并语音播报
- **眼镜语音播报**：AI 回复经 CXR-L 通道发送到眼镜端朗读；支持云萌多音色 TTS

### 工具系统（148 个工具 / 18 个域）

Agent 通过工具与真实世界交互，覆盖 18 个域：info / knowledge / glasses / timer / goal / media / display / web / files / aiui / phone / research / vision / hearing / shell / mcp / browser / screen。

- **眼镜控制**：打开应用、查询电量/系统信息、屏幕展示、TTS 播报
- **定时任务**：「5分钟后提醒我喝水」→ 到点眼镜语音播报；定时打开应用
- **手机能力**：计算器、联系人搜索、拨打电话、设置闹钟、日历读写、音量控制、查找手机
- **本机执行**：app 内自持 proot Ubuntu 容器，AI 直接执行 shell / 跑 Python / apt 装包
- **屏幕操作**：无障碍读屏/点击/滑动/输入（`read_screen` / `tap_screen` / `swipe_screen` / `type_text`）
- **联网与媒体**：搜索、天气（Open-Meteo 免 Key）、音乐播放（酷我音源）、网页预览
- **外部 MCP**：stdio / HTTP server + OAuth 授权，动态工具统一进审批闸门
- **子代理**：只读研究子代理 + 可写执行子代理，各自独立槽位

### 多角色编排

分组即「一套独立的 agent 配置」：人设（systemPrompt）、专属模型、工具 / MCP / 技能的**纯排除式收窄**，分组之间数据隔离。给分组配了人设或专属模型后，它就成为一个可被派活的「角色」。

- **专属模型（选择式）**：在分组设置里从已配置好的供应商下拉选择、再选模型；API Key 走 AndroidKeyStore 加密，不写进分组配置，留空即跟随全局模型
- **角色派活**（`dispatch_role_task` / `dispatch_write_role_task`）：主对话模型按角色名把任务派给指定角色，复用子代理的槽位 / 轮次预算 / 审批闸门 / 过程上报链路。只读版派调研、写版派本机执行（写文件 / 设定时器等）；两者是独立工具，写版按本机副作用档走串行泳道、失败不重试
- **能力收窄**：角色可独立禁用工具 / MCP / 技能（纯排除式）；派活时以**目标角色分组**的收窄为准，不继承发起会话的收窄
- **边界不因角色放宽**：角色人设前置注入 systemPrompt，但工具边界、轮数预算、外部副作用拒发、Ask 不代确认等硬约束始终在后；角色只换模型 / 人设 / 收窄，不改安全档次

### 安全与审批

- **风险三档分级**：READ_ONLY / LOCAL_SIDE_EFFECT / EXTERNAL_SIDE_EFFECT
- **审批闸门**（`ApprovalGate` + 13 个 ToolGuard）：页面准入 → 插件接缝 → 未知工具 → 工具开关 → 分组收窄 → 计划模式 → 无人值守范围 → 来源限流 → 页面高权限域 → 眼镜依赖 → 记忆审批 → Shell 分阶段审批 → 风险确认
- **双确认通道**：眼镜端确认优先，手机端兜底；支持头动手势应答（点头确认/摇头取消）
- **工具开关**：聊天设置 →「管理 AI 工具」统一管理，支持中英文

### 主动式陪伴

- 5 种陪伴场景 + 4 档闲聊频率；7 项主动能力（早晚安、空闲闲聊、主动回访、日程简报、走走拍拍、关怀提醒、消息摘要）
- 决策门统一准入：静默冷却 → 主动收敛期 → 免打扰时段 → 每日额度与间隔
- 响应率自适应调频，连续被忽略自动进入收敛期

### AIUI 智能体生成（对话即开发）

与乐奇对话，直接在眼镜上生成和运行 AIUI 智能体应用，无需写代码。

- **对话生成**：说「做个番茄钟」→ AI 自动生成完整项目代码 → 打包 .aix 推送眼镜渲染
- **源码统一在 Lab**：工程源码只有一份，存放在 Lab 共享盘 `aiui_projects/<项目>/`（容器内 `/mnt/lab/aiui_projects/`）——文件管理器、AI 文件工具、容器脚本改的是同一份，随做随改，改完重装即生效
- **技能体系**：内置 AIUI 官方组件规范 + API 参考 + 设计指南，生成前自动加载确保代码合规
- **先读再改**：说「把番茄钟颜色改成红色」→ AI 先读取现有源码，精准修改后重装
- **Lab 工具桥**：AIUI 页面可回调手机端工具（全域白名单 + 黑名单 + 高权限域需用户确认），让智能体与外部世界交互
- **项目管理**：统一管理已生成应用（列表/打开/重装/删除），支持本地上传 .aix

### 会话架构

- **多会话管理**：新建/重命名/删除/切换 + 持久化；对话记录图、执行轨迹、上下文占用栏
- **全程可回放**：SessionGraph / SessionTrace 记录模型可见内容，支持导出
- **上下文压缩**：`CompactionEngine` 按模型窗口动态调整阈值；`TokenMeter` 真实 token 计量
- **省 token 路由**：闲聊快路零工具装配；任务轮按意图白名单装配（全量工具 Schema ≈ 数万 token/轮 → 个位数）

---

## 其他功能

### 应用商店
- 浏览/搜索/安装 Rokid 眼镜应用，多商店源切换（Gitee / GitHub）
- 应用更新管理、下拉刷新、分类标签本地化、本地 APK 安装

### 双向投屏
- **屏幕镜像**：眼镜画面实时显示在手机（ADB over TCP + scrcpy H.264 硬件编码）
- **手机投屏**：手机画面投射到眼镜（MediaProjection + Socket 灰度传输），全品牌兼容修复

### 文件管理
- 通过 ADB 浏览和管理眼镜文件：上传/下载/删除/重命名/新建文件夹/复制粘贴
- 图片预览、文本查看、APK 直接安装到眼镜

### ADB 工具
- WiFi 直连眼镜 ADB（无需 adb.exe，自实现完整协议）
- 应用管理（查看/启动/卸载/冻结/提取 APK）、定时消息、系统信息、Shell 命令、输入模拟、按键设置

### 蓝牙手柄
- 手机模拟蓝牙 HID 键盘/鼠标/游戏手柄控制眼镜
- 鼠标模式（触控板 + 键盘输入三层方案）、按键模式（14 个可自定义按键）、智能重连

### 设置
- 眼镜端 RokidLink 服务管理、商店源切换、多语言切换（中/英）、系统日志面板、后台保活、开发者提交应用

---

## 技术栈

- **语言**: Kotlin | **UI**: Jetpack Compose (Material 3)
- **通信**: CXR-L SDK（手机↔眼镜）、ADB over TCP（自实现）、蓝牙 HID、RFCOMM 隧道 + WiFi 双线路
- **AI**: OpenAI 兼容客户端、`ToolRegistry`（148 工具/18 域）、`ApprovalGate` 审批闸门、滚动摘要、长期记忆（SQLite + RRF 混合检索）、知识库 RAG（BM25 + 可选向量）、本地 OCR（PP-OCRv4 + ONNX）、proot Ubuntu 容器、MCP 客户端、子代理
- **投屏**: MediaProjection + Socket；屏幕镜像 scrcpy-server + MediaCodec
- **本地化**: Android 原生资源（values/ + values-en/），构建期 zh↔en key 对齐门禁
- **设计风格**: 双主题（丝绒炭黑 / 冰蓝冰川），模块色配色，详见 [UI-DESIGN.md](./UI-DESIGN.md)

## 构建

> 两种布局：在 `RokidLab` 目录下用短路径（`:phone-app`）；作为外层壳工程子模块时用 `:cxrl:RokidLab:phone-app`。

```powershell
# 在 D:\rokidapp\cxrl\RokidLab 执行
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.11.9-hotspot"

.\gradlew.bat :phone-app:compileDebugKotlin   # 编译校验
.\gradlew.bat :phone-app:assembleDebug        # 构建手机应用
.\gradlew.bat :RokidLink:assembleDebug        # 构建眼镜端服务
.\gradlew.bat :phone-app:testDebugUnitTest :RokidLink:testDebugUnitTest  # 单元测试
```

### 安装

```powershell
adb -s 9fc033b0 install -r phone-app/build/outputs/apk/debug/RokidLab-v6.4-debug.apk   # 手机（版本号以 phone-app/build.gradle.kts 的 versionName 为准）
adb -s 1901092534015091 install RokidLink/build/outputs/apk/debug/RokidLink-debug.apk   # 眼镜
```

### 构建期门禁

七道门禁挂在 `preBuild`：`checkProtocolSynced`（双端协议同源）、`checkI18nKeysSynced`（中英 key 对齐）、`checkKeyPathEmptyCatch`（关键链路空 catch）、`checkNoBareCatch`（全仓空 catch 棘轮）、`checkToolWiring`（工具三表一致）、`checkNoHardcodedSecrets`（明文密钥）、`checkReadmeVersionSynced`（README 版本号对账）。

打包时另有一道：`checkRokidLinkAssetFresh`（assets 内 RokidLink.apk 不得落后于眼镜端源码，防止 `-x` 排除导致旧 APK 进包）。Release 还有两道闸门：`checkGitClean`（工作区必须干净）+ 单测必须通过。

## 项目结构（概览）

```
RokidLab/
├── phone-app/              手机端应用
│   └── src/main/java/com/rokidlab/phone/
│       ├── app/            主入口 / DI 容器（L5）
│       ├── platform/       能力探测 / SDK 桥 / ADB 传输（L0）
│       ├── connection/     通道仲裁 / 双线路路由（L1）
│       ├── glasses/        眼镜会话层（L2）
│       ├── domain/         领域服务（L3）
│       ├── ai/             AI Agent 核心（L4）
│       │   ├── tools/      27 个 ToolProvider（按域拆分）
│       │   ├── approval/   审批闸门 + 13 Guard
│       │   ├── session/    会话事件流
│       │   ├── subagent/   子代理
│       │   ├── mcp/        MCP 客户端
│       │   └── ...         llm / compaction / embedding
│       ├── adb/            ADB 协议实现
│       ├── design/         设计系统（双主题配色）
│       ├── hid/            蓝牙 HID
│       ├── mirror/         投屏模块
│       ├── store/          商店与主界面 UI（L5）
│       └── ...             filemanager / keepalive / model / music / network / settings / util
├── RokidLink/              眼镜端配套应用（自动打包到 phone-app assets）
├── docs/                   项目文档
├── UI-DESIGN.md            UI 设计参考
├── DEV_GUIDE.md            开发者指南
└── CHANGELOG.md            版本更新日志
```

## 依赖

- **CXR-L SDK** (`com.rokid.cxr:client-l:1.1.2`) — 手机↔眼镜通信
- **CXR-S SDK** (`com.rokid.cxr:cxr-service-bridge:1.0`) — 眼镜端桥接
- Jetpack Compose (Material 3)、OkHttp 4.12.0、RapidOCR (PP-OCRv4 + ONNX Runtime)、R8
- 最低版本：手机端 Android 10 (API 29)，眼镜端 Android 9 (API 28)

## 许可

MIT License

## 作者

**DLOVER**
