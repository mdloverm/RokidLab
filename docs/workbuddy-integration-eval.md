# WorkBuddy LLM 接入 Lab 评估（纯净 Lab，2026-11-29）

> 🔴 **状态更新（11-29 12:13）**：用户拍板"不依赖电脑"，**路径 B 第一期已落地**——
> 新增 `ai/workbuddy/WorkBuddyAuth.kt` + `store/WorkBuddyLoginCard.kt`，`OpenAiService` 加
> `extraHeaders`、`LlmRegistry` 检测 WB host 注入身份头。路径 A（电脑网关）可用但被否决。
> 编译与单测 52/52 通过，未打包装机。协议抠取细节与真机待验证项见 `.workbuddy/memory/2026-11-29.md`。
> 下文保留原始评估（路径 A/B 的取舍分析），结论仍成立，仅执行状态以上述为准。

> 背景：DSH 已于 11/28 全量撤掉，工作区恢复到 11/27 16:07 基线（HEAD `b3a29ac`，202 处未提交改动，`compileDebugKotlin --rerun-tasks` 已通过）。
> 本文只回答一个问题：**不跑 DSH、不搭桥，怎么在 Lab 里用上 WorkBuddy 的模型和积分。**
> ⚠️ `docs/dsh-*.md` 那一批记录的是已被否决的融合/反向桥方案，仅供考古，不要按它们推进。

---

## 一、结论

`dsh-connect-workbuddy` **插件本体在纯净 Lab 里装不了**（它是 provider 插件，依赖 cordis / `ctx.llm` / DSH 设置面板）。

但它做的事——把 WorkBuddy 账号额度变成 OpenAI 兼容接口——**可以用三种方式拿到**：

| 路径 | 能不能用 | 代价 | 建议 |
|---|---|---|---|
| **A. 独立网关 + 手动配自定义模型** | ✅ 理论可行，**未真机实测** | 一次性配置，零代码改动 | **先做这个** |
| **B. 写 Lab 原生 provider** | ✅ 技术上可写 | 1–2 周（核心）+ 持续维护税 | A 跑通且嫌麻烦再做 |
| **C. 装插件本体** | ❌ | — | 不做 |

DSH Go 之所以"装上自动刷出模型"，是因为它跑的就是完整 DSH 引擎、模型选择器读 DSH 自己的 provider 表。Lab 的模型选择器读的是自己的 `ProviderCatalog`，没有这张表——所以 A/B 都绕不开，区别只是"手动配一次"还是"写代码自动导入"。

**扣积分这件事两条路完全一样**：请求带着你授权的那份 WB 登录态调上游，扣的是同一个账号额度，不存在"绕一圈就没积分"。

---

## 二、路径 A：独立网关（推荐先验证）

网关把 WB 私有协议转成 OpenAI 兼容接口，Lab 把它当普通自定义模型用。

**仓库**：`Ianzhyh/workbuddy-to-dsh`（MIT，零依赖 Node，Node 18+，proot 已有 Node 24）

**端口**：桥 `127.0.0.1:8790`，控制台 `127.0.0.1:8792`
**接口**：`/v1/chat/completions`、`/v1/models`（另有 Anthropic `/v1/messages`、Responses）

### 步骤

1. proot 里 clone 到 `/mnt/lab`（↔ 手机「下载/Lab」）：
   ```bash
   cd /mnt/lab && git clone https://github.com/Ianzhyh/workbuddy-to-dsh
   ```
   没 git 就先用「安装包」工具装（别在 `run_shell` 里裸跑 apt）。
2. 起控制台：`cd /mnt/lab/workbuddy-to-dsh && nohup bash scripts/start.sh >/tmp/wb-console.log 2>&1 &`
   （仓库零依赖，无需 `npm install`；只起控制台，桥由控制台按钮管理；也可单独 `bash bridge/start-bridge.sh`）
3. 手机浏览器开 `http://127.0.0.1:8792` →「账号与插件登录」→「**浏览器一键授权**」→ 点「启动桥服务」。
   🔑 授权在**网页控制台自带**，不需要 DSH 插件面板，也不需要装 WorkBuddy 桌面端——这是能在纯净 Lab 走通的关键（已查 README 原文）。
4. 取 token：控制台「客户端接入」页复制；或 `~/.workbuddy-bridge/bridge-token`；或 `.env` 的 `WORKBUDDY_LOCAL_TOKEN=`。
   取模型 ID：`curl -H "Authorization: Bearer <token>" http://127.0.0.1:8790/v1/models`
5. Lab：`ChatSettingsDialog` →「模型供应商」→ `ProviderManagePage` → 自定义服务：
   Base URL `http://127.0.0.1:8790/v1`，API Key = token，模型拉取或手输 →「保存并使用」（会下发眼镜端）。
   `network_security_config` 已把 `127.0.0.1` 明文白名单，proot 与宿主共享网络栈，回环直连可用。

### 风险

- **非官方路径**，上游改协议即失效；仅个人自用，只用官方仓库（token 是明文凭据）。
- 桥是常驻后台 node 进程，被杀要重启；首次授权只需一次。
- **未真机实测**：function calling / 多模态格式能否对上、常驻进程会不会被系统杀，都得跑一遍才知道。

---

## 三、路径 B：原生 provider（源码评估）

读 `dsh-connect-workbuddy` 源码后的实况：`src/` 下 **109 个 TS 文件**，入口 `index.ts` **1500+ 行**，还有 client UI、账号池、签到成长、生图视频、搜索桥。真正要抄的核心只有 4 块，协议端点都是公开的：

| 模块 | 协议实况 | Lab 对应改动 |
|---|---|---|
| **OAuth 登录** | `POST /v2/plugin/auth/state` 拿 state → 浏览器开 `/login?state=` → 轮询 `GET /v2/plugin/auth/token?state=` → `GET /v2/plugin/account` 拿 uid。**非标准 OAuth，无 client_id/secret** | 新写 `WorkBuddyAuth.kt`，授权页用系统浏览器/Activity |
| **模型目录** | `GET /v3/config`（国内降级 `/v2/enterprises/personal/models`），需客户端身份头，解析积分倍率/模态/推理档等 20+ 字段 | 新 catalog provider，`ProviderManagePage` 加品牌预设 |
| **聊天** | `POST /v2/chat/completions`，强制 `stream:true`、`tool_choice` 压平为字符串、CLI 身份头、WorkBuddy 自定义 SSE | `OpenAiService` 加自定义 header 参数（现在只带 `Authorization`）；SSE 解析多半可复用 |
| **token 刷新** | `X-Refresh-Token` 头 + 十几种错误分类（`model_busy` / `channel_reject` / `model_queue` / `account_restricted` …） | 新写刷新与错误映射，**这是长尾大头** |

### 工作量

- **必需核心**（能聊 + 自动出模型）：**1–2 周** — 一个新 Kotlin provider + `OpenAiService` 小改 + 设置页接入
- **积分显示**：+2–3 天 — 余额接口 + 卡片/标签 UI
- **完整等效**：+3–6 周 — 账号池、签到成长、生图视频、搜索桥

### 三个卡点

1. **非官方接口**：聊天/目录/积分全是 WB 客户端内部接口，上游一改就失效——持续维护税，和否掉 DSH 桥的理由同类。
2. **客户端身份头**：目录读取要用「App 身份三元组」；好消息是手机走浏览器授权、不读桌面 App 加密文件，省掉 at-rest 解密那一坨；坏消息是身份头要构造正确，否则被渠道网关 11128 拒。
3. **错误分类**：十几种错误类型都来自真机踩坑，少写一种就多一类静默失败。

### 判断

**技术上完全可写，但这是用 1–2 周换"省一次手动配置"。** 网关方案已经把协议适配做完了，填一次 Base URL 就能用，模型更新点「拉模型」即可。除非真觉得每次手填麻烦、且愿意长期维护一套非官方协议，否则不推荐现在做。

---

## 四、下一步

1. **你真机跑路径 A**（按上面 5 步），验证三件事：模型列表能否拉出、普通对话是否通、带工具/图片的对话是否通。
2. **通了** → 配进 Lab 用起来，本文归档；只有嫌手动配置麻烦时才启动路径 B。
3. **不通** → 把报错发我，先定位是协议对不上还是进程被杀；若是协议层的硬伤，路径 B 也不用做（同样的协议）。
4. 我把这份评估写进本文即为固化，下次会话无需重读源码。

> 按用户约定：不打包、不装机、不代替设备实测；上述步骤由用户自行执行。
