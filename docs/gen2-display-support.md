# 二代光机（500×380 / 有效 480×380）显示适配方案

> 2026-11-18 调研并**已实施**（同日落地，见 §5 实施记录）。核心结论：
> ① 建立 `GlassesDisplaySpec` 单一事实源（眼镜端上行真实 displayMetrics → 手机端全局消费），
> 把投屏编码 / AIUI 基准 / 图表快照等分辨率消费点全部从硬编码 480×640 切到运行期取值；
> ② HUD 场景 DSL 的 480×640 重新定义为「设计空间」契约（提示词/双端解析器/存量主题共用不变），
> 眼镜端渲染窗口按实际屏等比缩放居中——任意分辨率零改动自适应。
> 二代真机摸底（§1）仍建议执行，用于验证上行数值与 FIT 观感。

## 0. 硬件事实（用户提供）

| 代际 | 光机面板 | 实际使用 |
|---|---|---|
| 一代 | 480×640 | 480×380 |
| 二代 | 500×380 | 480×380 |

关键未知数：**二代 OS 的 framebuffer / 窗口到底报什么？**（480×380？500×380？还是兼容 480×640？）
一代代码实测（AiuiLinkActivity 注释）窗口是 `Rect(0,0-480,640)`，即一代 OS 报 480×640。
"实际用了 480×380" 与 "OS 报 480×640" 同时成立意味着可见区只是 buffer 的一部分（居中？贴顶？）——
这必须真机确认，直接决定适配工作量。

## 1. 真机摸底（二代眼镜，先做，半小时内出结论）

```bash
adb -s <二代眼镜> shell wm size          # 物理/覆盖分辨率
adb -s <二代眼镜> shell wm size -d
adb -s <二代眼镜> shell dumpsys display | grep -iE "mBaseDisplayInfo|real|mode"
adb -s <二代眼镜> shell dumpsys window windows | grep -E "mBounds|mMaxBounds"
```

- RokidLink 现成日志：`AiuiLinkActivity` 启动即打印
  `screen ${contentW}x${contentH} density=${dm.density}`（读的 `resources.displayMetrics`）。
- **边缘标记测试**（最直观）：临时推一张全屏图，四角画十字 + 顶/底边画 1px 亮线，
  拍眼镜实拍确认「实际可见区」相对 buffer 的位置（裁顶、裁底还是居中）。

三种情形对应的结论：

| 摸底结果 | 含义 | 工作量 |
|---|---|---|
| A. 报 480×380 或 500×380 | OS 直接是二代原生 | 中：换常量 + 主题纵向适配（本文主体） |
| B. 报 480×640（兼容模式） | 系统把 480×640 映射到 500×380 面板 | 小验证 + 可能整体压扁，需实拍判断可否接受 |
| C. 报 480×640 且一代同样只有 380 可见 | 可见区早已是 480×380 安全区 | 改为「安全区布局」即可，buffer 不动 |

## 2. 现状盘点：480×640 都写死在哪

### 已经是动态的（不用改 ✅）

- **投屏协议**：`PhoneMirrorServer`（眼镜端）帧头 `[rot(1)][w(2)][h(2)]` 逐帧带宽高，解码全动态。
- **眼镜端投屏显示**：`PhoneMirrorActivity` 全屏 `ImageView FIT_CENTER` + 2% overscan，任意宽高比自适应。
- **手机端投屏 UI**：`ScreenMirrorStateHolder.glassesWidth/Height` 由解码首帧/降级帧回填。
- **眼镜端 AIUI 窗口**：`AiuiLinkActivity` 用 `resources.displayMetrics` 取真实窗口。
- **过程时间线**：`ProcessTimelineController` 用 `displayMetrics.heightPixels`。

### 写死 480×640 的（要改 ❌）

**phone-app：**

| 位置 | 内容 |
|---|---|
| `glasses/HudDsl.kt` | `SCREEN_W=480 / SCREEN_H=640`：解析护栏、zone 表、"full" 区 |
| `glasses/HudRenderer.kt` | 离屏渲染固定 480×640 位图 |
| `ai/tools/GlassHudToolProvider.kt` | 工具描述告诉模型「画布 480×640」——**模型按这个生成坐标** |
| `domain/AiConversationService.kt` | 自查帧文案「480x640 静态帧」 |
| `glasses/ChartGlassPush.kt` | 离屏 WebView 快照 480×640 |
| `store/ChatWebRenderCard.kt` | 快照模式容器 480×640 |
| `glasses/GlassImageUploader.kt` | 图片显示盒尺寸按 480×640 面板设计 |
| `aiui/AiuiWebHost.kt` | `DESIGN_WIDTH=480 / DESIGN_HEIGHT=640`（AIUI 页设计基准） |
| `aiui/AiuiDemoActivity.kt` | 画布严格 480:640 |
| `mirror/PhoneMirrorService.kt` | VirtualDisplay 固定 480×640（编码分辨率） |
| `util/AppConfig.kt` | `MIRROR_WIFI_WIDTH/HEIGHT`、`MIRROR_BASE_SIZE`、`SCRCPY_WIFI_MAX_SIZE` |
| `demo/SideBySideCompositor.kt` | 拼屏画布 CANVAS_H=640 |
| 5 个测试文件 | Hud*DslTest / HudExprTest 的 env 数组里 480f/640f |

**RokidLink：**

| 位置 | 内容 |
|---|---|
| `HudOverlayController.kt` | `SCREEN_W=480 / SCREEN_H=640`：zone "full"=[0,0,480,640]、护栏钳制、背景位图、expr env 的 sw/sh |
| `GlassesOverlayController.kt` | 弹窗/占位尺寸按 480×640 面板 |

**文档/技能（单一事实源）：** `docs/hud-dsl.md`、aiui-dev 技能「页面按 480×640 全屏设计」。
⚠️ HudDsl 与 HudOverlayController 是**同源双副本**，任何改动两端 + 文档 + 测试四处同步。

## 3. 改造方案

### 3.1 架构层：建立单一「眼镜显示规格」事实源（一次到位）

新增 `GlassesDisplaySpec`（宽、高、密度、代际标识），来源两条路：

1. **眼镜端上报（权威）**：RokidLink 启动时读 `displayMetrics`，沿用既有 HELLO/自定义指令通道
   推给手机；手机端落全局单例，带一代回退值 480×640。
2. **投屏首帧回填（已有，校验用）**：`ScreenMirrorStateHolder` 的首帧尺寸与 spec 比对，
   不一致记日志（防上报通道没接通时静默错位）。

所有常量引用点改为读 spec；「设计坐标系」与「物理 buffer」分离：

- **逻辑坐标系 = 480×380 安全区**（两代通用，宽相同、有效高相同——这是最省事的统一基准）；
- 眼镜端渲染层按真实窗口把逻辑坐标**居中缩放/平移**一代的变换矩阵。
  HUD 的 zone 机制天然支持：zone 表按实际分辨率生成，`zoneW/zoneH` 已经进了 expr env，
  绝大多数相对布局的表达式绑定（sw/sh）自动适配。

### 3.2 HUD 主题（工作量最大的一块）

1. `HudDsl` / `HudOverlayController` 双副本的 SCREEN 常量 → 改为构造期传入（下发 scene 时
   附带 `sw/sh` 字段或端侧自读真实窗口），zone "full" 按实际值生成。
2. `GlassHudToolProvider` 工具描述：分辨率文案改为运行期注入实际值——
   模型生成坐标必须按真实画布，否则二代上全部溢出。
3. `HudRenderer`（手机自查帧/预览）按 spec 渲染；`HudPreviewCard` 已按画布缩放，跟随即可。
4. **存量主题兼容**（480×640 老场景在二代上）：
   - 首选「端侧等比缩放 + 垂直居中」：480×640 → 缩放系数 min(380/640, 480/480)=0.59，
     画面变小且左右留黑边——可接受性要实拍判断；
   - 备选「老场景按一代渲染、新场景按二代渲染」（scene 里带版本标记）；
   - 不推荐纵向压扁（0.59 压缩比变形不可接受）。
5. 测试同步：5 个 Hud*Test 的 env 数组、`checkI18nKeysSynced` 不涉及、
   `docs/hud-dsl.md` 作为单一事实源同步更新。

### 3.3 AIUI 页面

- 眼镜端 `AiuiLinkActivity` 已按真实 dm 取 contentW/H ✅，ink 内 CSS `width/height:100%` 的布局
  大体自适应；风险在**固定 px 定位**的页面。
- 手机端 `AiuiWebHost.DESIGN_*` 与 aiui-dev 技能设计基准改为按代际分档（一代 480×640 /
  二代 480×380），预览 WebView 布局跟随。
- `AiuiDemoActivity` 画布比例同步。

### 3.4 图表/图片推送

- `ChartGlassPush` 快照尺寸、`ChatWebRenderCard` 容器、`GlassImageUploader` 显示盒
  全部改为按 spec 计算（480 宽不变，主要是 640→380 的高度变化）；
  `ChartGlassPush` 的分级降质阈值随之微调。

### 3.5 投屏（改动最小）

- 手机端编码：`PhoneMirrorService` VirtualDisplay 与 `AppConfig.MIRROR_WIFI_*` 改为按
  GlassesDisplaySpec 取值（二代 = 480×380，一次编码无变形）；
- 协议、眼镜端解码、两端显示层均已动态，无需动。
- 蓝牙档 160×213 比例随之调整（本来就按面板比例缩放）。

### 3.6 实施顺序建议

1. 摸底（§1）→ 确定情形 A/B/C；
2. `GlassesDisplaySpec` 上报 + 消费骨架（不动渲染行为，二代假机跑通取值）；
3. 投屏编码跟随（小、独立、先收益）；
4. HUD 双副本 + 工具描述 + 预览 + 测试同步（大，单独立项）；
5. AIUI 基准分档 + 图表/图片尺寸；
6. 存量主题兼容策略实拍定稿。

## 4. 风险提示

- **模型侧坐标错位是最大风险**：工具描述/提示词里的分辨率若与新画布不一致，
  AI 生成的主题会整体溢出或偏小——文案必须和渲染端同源（读同一个 spec）。
- HUD 双副本 + 文档三处不同步会重现「手机预览能过、眼镜解析拒绝」；
  改完必跑 `check_tool_wiring.py` 与 Hud*Test。
- 二代若报 500×380（宽 500 ≠ 480），还要决定 20 列的取舍（居中裁 or 内容缩放）——摸底前不预判。

## 5. 实施记录（2026-11-18，两端编译 + AiChannelTest/Hud*Test 全绿）

### 5.1 架构：GlassesDisplaySpec 单一事实源

- 新增 `phone-app/.../glasses/GlassesDisplaySpec.kt`：`width/height/confirmed`，
  回退默认 480×640，带 100..4096 合理区间护栏，`update(w,h,source)` 去重。
- **来源①（权威）**：眼镜端上行 `TOPIC_GLASSES_DISPLAY`（`rokidlab_glasses_display`，
  载荷 `[cmd,version,w,h]`，AiChannel 双副本同步 + checkProtocolSynced 门禁通过）；
  GlassesIpReporter.sendDisplaySpec() 搭 IP 上报触发点（CXR 连接建立 + WiFi 回调 + 注册即发），
  独立去重、不依赖 WiFi；CxrLHiRokidSession 接收 → `GlassesDisplaySpec.update(source="uplink")`。
- **来源②（校验）**：投屏首帧回填（ScreenMirrorStateHolder 三处：H.264 onVideoSizeChanged /
  screencap / 降级帧，source="mirror-first-frame"）。

### 5.2 消费点动态化（全部跟随 spec，未上报 = 旧行为）

| 消费点 | 改法 |
|---|---|
| `AppConfig.MIRROR_WIFI_WIDTH/HEIGHT` | const → getter 读 spec |
| `AppConfig.MIRROR_BT_HEIGHT` | 宽固定 160，高按眼镜宽高比等比（480×640→213 与旧值一致；480×380→127） |
| `AppConfig.SCRCPY_WIFI_MAX_SIZE` | getter = spec 长边 |
| `ChartGlassPush.SNAPSHOT_W/H` | const → getter 读 spec（图表快照 VirtualDisplay/WebView layout） |
| `ChatWebRenderCard` 快照容器 480px/640px | 字符串改从 ChartGlassPush 同源取值 |
| `AiuiWebHost.DESIGN_WIDTH/HEIGHT` | const → getter 读 spec（预览卡/全屏页 aspectRatio 自动跟随） |
| `SideBySideCompositor.CANVAS_H` | const → getter 读 spec（拼屏录制成片高） |
| `ScreenMirrorStateHolder` 首帧回填 | 同时喂 spec（见 5.1②） |

**已动态、无需改**（确认过）：PhoneMirrorServer 帧头协议 / PhoneMirrorActivity FIT_CENTER /
ScreenStreamDecoder 流头解析 / AiuiLinkActivity 真实 displayMetrics / ProcessTimelineController。

### 5.3 HUD：设计空间与物理屏分离（关键决策）

- `HudDsl.SCREEN_W/H`、ZONES 表、`GlassHudToolProvider` 速查文案、`HudRenderer` **保持 480×640
  不变**——它们是 DSL「设计空间」契约：模型生成坐标、双端解析护栏、存量主题都锚定它。
  改它 = 全部存量主题重画 + 提示词重写，收益为零。
- 眼镜端 `HudOverlayController.HudView.onDraw` 加**设计空间→实际窗口等比映射**
  （`fit=min(vw/480, vh/640)` 居中，translate+scale；一代 480×640 时 fit=1 走零开销直画路径）。
  二代 480×380 上：构图完整、与手机预览一致，整幅等比缩到中间（≈0.59 倍），无裁切无变形。
  存量主题零改动即可正确显示；后续要「占满二代屏」属于内容工作（新主题按二代出稿），
  不在本层。
- ⚠️ 双副本纪律：手机端 HudRenderer 渲染位图仍是设计空间尺寸（预览卡自行缩放），
  两端构图语义一致。

### 5.4 刻意保留的「非分辨率耦合」常量

- `GlassImageUploader.MAX_W/H`（224×133）与眼镜端 GlassesOverlayController 显示盒：
  用户实拍调定的**相对观感尺寸**，不是面板分辨率耦合（宽 480 两代一致，保持即可）。
- `PhoneMirrorServer` 坏帧跳帧兜底 480*640：仅损坏帧的跳字节数启发式，非渲染路径。

### 5.5 验证与遗留

- `checkProtocolSynced`（AiChannel 双副本门禁）/ `check_tool_wiring.py` 通过；
- 两端 `compileDebugKotlin` 通过；AiChannelTest 37 例（含 glasses_display 往返+护栏新用例）、
  Hud*Test 全部通过；
- 遗留：二代真机摸底（§1 命令清单）验证上行数值与 HUD FIT 观感；
  `PhoneMirrorService:451` 注释提到 MIRROR_BASE_SIZE 已是陈旧描述（该常量已无实际消费）。
