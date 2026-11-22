# 更新日志

## v5.4

- **WiFi 明文合规中继**：眼镜 WiFi 配置链路的明文传输改为合规中继方案
- **抬头唤醒可靠性**：息屏抬头唤醒的 IMU 零点毒值自愈
- **投屏稳定性**：投屏失联自动释放
- 手机端 5.4（versionCode 40）/ 眼镜端 RokidLink 5.4（versionCode 31）

## v5.3

- **抬头唤醒**：眼镜端 `HeadUpController`——息屏 IMU 抬头唤醒 AI（三段式校准 / 滞回 / 冷却）
- **歌词逐字通道**：CXR 整首 LRC 通道（门禁按 link 身份重开）+ 逐字 `ext.lc0..lc7` 下行
- **HUD DSL v3**：`polygon`/`path` 椭圆弧、线性渐变、跑马灯、部件库 `part:`，及缓动 / 弧排 / 帧序列 / 自定义字体 / 自转 / 转场扩展（详见 `docs/hud-dsl.md`）
- **修复**：`glass_hud` schema 缺 `items` 导致严格端点整请求 400；HUD 预览卡文案全量走语言包，旧消息 caption 多语言兼容
- **省电设计**：新增 `docs/power-saving-design.md`（v1，结论标注证据等级）
- 手机端 5.3（versionCode 39）/ 眼镜端 RokidLink 5.3（versionCode 30）

## v5.2

- **HUD DSL 集成**：cheatsheet 与内置技能 `hud-design` 接入生成链路
- **重装眼镜端卡死修复**：孤儿 SDK 回调护栏（per-op generation guard）+ 120s 超时兜底，`isInstallingRokidLink` 不再永久卡 true
- 手机端 5.2（versionCode 38）/ 眼镜端 RokidLink 5.1（versionCode 29，本版未动）

## v5.1

- **眼镜 WiFi 配置**：引导/设置新增眼镜 WiFi 配置页，投屏与文件管理前置检查
- **链路版本门控**：`LinkVersionGate` 两端版本比对 + 更新横幅，替代每次启动的安装引导步
- **HUD 主题定时联动**：`HudThemeScheduler` 定时/情景自动切换主题；DSL v2 文档补强 + hud-design 技能
- **AI 收件箱与快路直办**：`AgentInbox` 后台任务排队、`TurnSettleGuard` 收尾守卫、`QuickActionRouter` 快路直办；新增 `BackoffPolicy` / `VersionedCache` / `PickedToolHistory` / `MusicDirectAction`
- **眼镜端省电**：`ScreenStateHub` 灭屏省电、`AssistantPageWatcher` 轮询降压、`HudDebugReceiver` 调试直推
- 手机端 5.1（versionCode 36）/ 眼镜端 RokidLink 5.1（versionCode 29）

## v5.0

- **拍摄录制**：眼镜端 `CameraRecordingController` / `CameraRecordingService` + 手机端录制通道与工具
- **本地 FFmpeg**：FFmpeg addon 与 `ffmpeg_probe` / `ffmpeg_convert` 工具，支持图片转格式/缩放
- **共享盘落盘**：拍照/截屏落盘到 `/mnt/lab`，`show_image` 支持容器内本地路径（含路径白名单护栏）
- **音乐多曲队列**：`control_music` 支持 `songNames`，播完自动接下一首
- **TTS 兜底停止**：眼镜端退出 AI 场景后手机兜底停止播报（`stopSpeak` 三路齐停）
- **HUD DSL v2**：框架化与渲染增强（随本版发布）
- 手机端 5.0（versionCode 35）/ 眼镜端 RokidLink 5.0（versionCode 28）

## v4.9

- **HUD DSL v2 框架化**：表达式求值器（递归下降纯函数 + r01 确定性伪随机 + `sin` 走 StrictMath 跨设备逐位一致）；宏实例参数 `p.名字|缺省` 解析期静态替换、`fall` 下落循环、`text dir:down` 纵排
- **双端同源护栏**：EXPR-SYNC 标记区间逐字节同源，`checkProtocolSynced` 门禁自动把关；眼镜端 `HudOverlayController` 解析/绘制/求值全量同源
- **渲染链路增强**：主题图片缓存与 AiChannel HUD 图片协议；cheatsheet/docs 同步 v2 语法与护栏
- 手机端 4.9（versionCode 34）/ 眼镜端 RokidLink 4.9（versionCode 27）

## v4.8

- **生成式 HUD 全链路**：12 类图形原子 + text + `bind` 实时数据键（battery / link / ai_state / timer / calendar_next / unread / tool_result），双端同源解析与护栏；`HudDataHub` 事件驱动采集 + 400ms 节流下行 + 重连全量补发
- **`hud_display` 工具**：AI 显式把工具结果上屏（`tool_result` 键，≤20 字护栏）
- **HUD 主题管理**：保存/复用/设置页管理 + 手机端实时预览卡；主题应用↔停止切换（`HudThemeStore.activeId` 持久化）
- **群组工具作用域**：`GroupToolScope` 与审批闸门适配（新增 `GroupScopeGuard`）+ 配套单测
- **知识库删除确认** + 危险色统一（`ActionText` 支持自定义颜色）
- **全链路审计修复**：聊天生成门禁、会话存储加锁与崩溃自愈、工具链准入与审批加固、眼镜桥接线程纪律、构建护栏（密钥扫描 + CI + 工具接线体检）
- 手机端 4.8（versionCode 33）/ 眼镜端 RokidLink 4.8（versionCode 26）

## v4.7

- **眼镜自定义图**：AI 设置页选图，打开眼镜助手页时显示在屏幕上方
- **查找手机**：新增 `find_phone` 工具，眼镜喊话让手机响铃
- **过程时间线上眼镜**：`AgentStep` 步骤流 overlay，步点轨（本轮每步一个圆点，手机端与眼镜端等量同源）；卡片几何修正；过程标题与手机端同源
- **「/」快捷菜单 + 「@」空库反馈**
- 手机端 4.7（versionCode 32）/ 眼镜端 RokidLink 4.7（versionCode 25）

## v4.6

- **`ask_user` 伪工具**：模型需要拍板时手机弹选项卡（单选/多选/自定义输入），轮内阻塞回填
- **本机网页预览**：`WebPreviewActivity` 独立轻量窗承载 WebView
- **工具产物回报 `ProducedFileSink`**：落盘后回报真实产物路径
- **聊天页体验重构**：欢迎建议词、回到底部、上下文占用条改图标、过程卡实时 token
- **审批链**：过期确认框操作提示、Shell 超时结果结构化
- **AI 基建加固**：`AiConversationService` / `OpenAiService` / `AgentTaskStore` / `SessionTrace` / `WriteSubagent` 增强
- 手机端 4.6（versionCode 31）/ 眼镜端 RokidLink 4.6（versionCode 24）

## v4.5

- **主动式陪伴批次**：Goal 目标对象（`create_goal` / `update_goal` / `list_goals`）、记忆联想、重要性分级、消息摘要
- **工具授权写前日志 + Shell 分阶段审批 + 提示词防护栏**：`ApprovalGate` 留痕出口、`ShellStageAnalyzer` 分阶段解析、`PromptGuardrails` 注入防护
- **乐奇工具页双端录像**：眼镜 + 手机拼屏成片
- **聊天贴底跟随**：判据改为 `pinnedToBottom` 状态
- **打断轮半截正文落事件流** + 无槽位续做提示 + Agent 全链路评估修复
- 手机端 4.5（versionCode 30）/ 眼镜端 RokidLink 4.5（versionCode 23）

## v4.4

- **长期记忆 mem0 式评分淘汰**：按相关度/新鲜度/重要度综合打分，低分先出；RRF 混合检索（k=60）
- **Token 计量（`TokenMeter`）**：jtokenkit 压缩记账，为上下文压缩阈值提供真实依据
- **子代理双型 + 槽位**：只读研究子代理 + 可写执行子代理，各自独立槽位
- **MCP OAuth 授权**：PKCE + DCR 完整流程；动态工具注入
- **四个新工具**：`open_navigation`、`uninstall_phone_app`、`set_flashlight`、`get_step_count`
- **`pull_official_aiui`**：从眼镜拉取官方智能体到手机
- **remi 本地执行环境**：聊天里跑带窗口的 Python 图形程序
- **云萌云端 TTS + 音色管理**：19 音色 + 语速 + 试听；先备声后显示
- 手机端 4.4（versionCode 29）/ 眼镜端 RokidLink 4.4（versionCode 22）

## v4.3

- **结构性省 token**：闲聊快路（`ChatFastPath`）零工具装配；工具意图路由（`ToolIntentRouter`）按白名单装配，全量 103 工具 Schema ≈ 2 万 token/轮 → 个位数
- **聆听模式持续对话重构**：句子聚合（2s 尾窗合并）；回答期真闭麦（pause/resume）；空闲常开
- 手机端 4.3（versionCode 28）/ 眼镜端 RokidLink 4.3（versionCode 21）

## v4.2

- **主动式陪伴**：5 种陪伴场景 + 4 档频率 + 7 项主动能力（早晚安、空闲闲聊、主动回访、日程简报、走走拍拍、关怀提醒、会话内陪伴）；决策门统一准入；响应率自适应调频
- **环境聆听**：持续听周围，两级 VAD 端点检测，识别结果回注对话链路
- **MCP 本地 stdio**：Ubuntu 容器内拉起 MCP server；uv/uvx 一键安装
- **长期记忆混合检索**：词法 2-gram + 向量余弦 RRF 融合（k=60）
- 手机端 4.2（versionCode 27）/ 眼镜端 RokidLink 4.2（versionCode 20）

## v4.1

- **屏幕操作域（无障碍）**：`read_screen` / `tap_screen` / `swipe_screen` / `press_key` / `type_text`；读屏取元素树而非截图；无障碍截屏通道免弹窗
- **本机网页预览**：`start_web_preview` / `stop_web_preview`，Ubuntu 容器常驻网页服务
- **模型供应商管理**：内置 12 家品牌预设，密钥走 Android Keystore 加密；拉取 `/models` 清单与余额查询
- **聊天富卡片**：公式（KaTeX）、图表（mermaid）、表格、文件、音视频，全部本地离线渲染
- **眼镜端链路加固**：ASR 推送 WiFi 优先 + 蓝牙兜底双通道；常驻下行观测自愈
- 手机端 4.1（versionCode 26）/ 眼镜端 RokidLink 4.1（versionCode 19）

## v4.0

- **会话架构接缝化重构**：新增 `approval` / `compaction` / `llm` / `session` / `subagent` 能力包；会话事件流全程记录可回放；多会话管理
- **IMU 头动规则**：眼镜端 20Hz 六轴上报，手机端判定；点头/摇头/静止规则，动作放开为任意工具调用；审批弹窗支持头动手势应答
- **外部 MCP 工具集**：MCP 客户端 + 设置页管理，统一进风险档与审批闸门
- **知识库混合检索**：BM25 + 向量语义双路召回（RRF k=60）
- **引导与权限收敛**：启动期弹窗统一由引导步逐项检测
- 手机端 4.0（versionCode 25）/ 眼镜端 RokidLink 4.0（versionCode 18）

## v3.9

- **眼镜端连续对话（多轮免唤醒）**：首轮唤醒后可连续追问
- **AIUI 页面 ↔ Lab 工具桥正式打通**：`.ink` 页面内可直接调用手机端工具
- **全新音乐播放器 AIUI 应用**：全屏封面 + 三行滚动歌词，语音点歌
- **AI 回复与官方回声彻底区分**：显式来源标记，Lab 文字独立气泡
- 手机端 3.9（versionCode 24）/ 眼镜端 RokidLink 3.9（versionCode 17）

## v3.5

- **AI Agent 核心升级**：长期记忆改 SQLite（FIFO 200 条/90 天/bigram top-12）；会话记忆改滚动摘要（≤800 字）；知识库 BM25 IDF + provenance；SSE 重连指数退避
- **12 个新手机域工具**：天气/电话/日历/闹钟/计算/联系人搜索等，工具总数达 34
- **手机端六层架构重构（L0~L5）**：`platform` / `connection` / `glasses` / `domain` / `ai` / `feature`+`store`+`app`
- **Lab 工具桥**：AIUI 页面调手机端工具（回调式桥 + 黑名单 + 超时截断）
- **ASR 防抖 + 推送恢复补读**：同文+处理中才丢弃；断连恢复立即补读积压文字
- **CXR-L SDK 升级 1.1.0 → 1.1.2**；RokidLink 迁移 Maven bridge；R8 启用（13.8MB → 8.7MB）；HTTP 切换 OkHttp 4.12.0
- 大量 bug 修复与测试增长（phone-app 90 测试类 / 1122 用例）
