# HUD DSL v1 规范（生成式眼镜 HUD）

> 手机端对话经 `glass_hud` 工具生成场景 DSL → 手机端渲染预览卡 → 下发
> `AiChannel.TOPIC_HUD_CTRL` → 眼镜端 `HudOverlayController` 解释渲染为悬浮层。
> 手机端解析器：`phone-app/.../glasses/HudDsl.kt`；眼镜端解释器：`RokidLink/.../HudOverlayController.kt`（两者逻辑同源，双副本维护）。

## 设计原则

1. **原子层足够低**：只有几何/发光原语，不固化任何风格词汇——风格全部由宏（macros）组合表达，宏随场景一起下发，眼镜端永不升级即可渲染新风格。
2. **单绿屏物理约束**：所有颜色收敛为 4 档「墨色」（ink 0–3），由绿屏物理特性决定，DSL 不允许出现任意色值。
3. **护栏优先**：解释器在解析期就拒绝超限场景，防止把眼镜拖死。

## 顶层结构

```json
{
  "v": 1,
  "bg":  { "scanline": 0.08, "grid": 48, "gridOpacity": 0.10 },
  "macros": { "宏名": [元素, ...], ... },
  "scene": [元素, ...]
}
```

- `v`：必须为 1，其他版本拒绝。
- `bg`：全屏背景质感层（可省略）。`scanline` = 扫描线强度 0–0.2（0 关闭）；`grid` = 网格间距 px（0 关闭）；`gridOpacity` = 网格线透明度，中央最亮向外径向渐隐。
- `macros`：可选。宏 = 元素数组，供 `{"type":"use","use":"宏名"}` 引用。
- `scene`：必填。元素列表，按顺序绘制。

## 区域锚点（zone）

元素坐标默认相对 `zone` 矩形**左上角**；缺省 `x`/`y` 时取区域中心。区域矩形针对官方表盘页实测（480×640）：

| zone | left | top | width | height | 说明 |
|---|---|---|---|---|---|
| `top-center` | 128 | 8 | 224 | 133 | 自定义图盒子位 |
| `A` | 8 | 10 | 116 | 180 | 表盘左上空闲区 |
| `B` | 356 | 10 | 118 | 180 | 表盘右上空闲区 |
| `C` | 6 | 552 | 468 | 80 | 状态栏下方横带 |
| `full` | 0 | 0 | 480 | 640 | 全屏（默认） |

## 元素（type）

公共字段：`zone`、`x`、`y`、`opacity`(0–1)、`width`(线宽 px)、`stroke`(墨色档 0–3，默认 3)、
`fillInk`(填充墨色档，-1 = 不填充，默认)、`dash`([on, off] 虚线)、`anim`。

| type | 专属字段 | 说明 |
|---|---|---|
| `circle` | `r` | 圆环（stroke） |
| `arc` | `r`、`start`(度,0=正上)、`sweep`(度) | 弧段 |
| `line` | `x2`、`y2` | 线段（x,y → x2,y2） |
| `rect` | `w`、`h` | 矩形（x,y = 左上角） |
| `dot` | `r` | 实心圆点 |
| `polygon` | `r`、`sides`(≥3) | 正多边形（外接圆半径，x,y = 圆心） |
| `path` | `d` | SVG 路径（支持 M/L/H/V/C/Q/Z 绝对坐标，相对 zone） |
| `use` | `use`(宏名)、`dx`/`dy`(可选偏移) | 展开宏（宏内元素带各自 zone/x/y，加 dx/dy 平移） |
| `brackets` | `len`(臂长)、`inset`(边距) | 四角 L 形角标（全屏定位，忽略 zone） |
| `ruler` | `w`、`step`(刻度间距)、`major`(长刻度间隔) | 水平刻度尺（x,y = 左端点） |
| `ping` | `r`(最大扩散半径)、`interval`(秒) | 扩散脉冲（必须带 anim 外的 interval） |
| `text` | `content`、`size`(px,8–48,默认24)、`align`(left/center,默认left) | 文本（x,y = 基线锚点；content 或 bind 必有其一，≤20 字符） |

### 数据绑定（bind）

元素加 `"bind": { "key": "数据键", "as": "映射方式" }`，把实时数据映射到图形属性；数据经
`AiChannel.TOPIC_HUD_DATA` 事件驱动下行（小包+节流），眼镜端更新即重绘。无数据显示空态：
text 显示 `--`，sweep=0、count=0、enum 置暗（0.3 倍亮度、无呼吸）。

**key 白名单**（不在表内的键解析期拒绝）：

| key | 类型 | 值 | as=text 显示 | 备注 |
|---|---|---|---|---|
| `battery_glass` | percent | 0–100 | `87%` | ⚠️ 官方表盘已有电量，默认别用 |
| `battery_phone` | percent | 0–100 | `85%` | ⚠️ 同上 |
| `link` | enum | connected / disconnected | `ON` / `OFF` | |
| `ai_state` | enum | idle / busy | `IDLE` / `BUSY` | busy = 正在思考/调工具 |
| `timer` | number | 剩余秒数（0=无） | `MM:SS`（本地走秒） | |
| `calendar_next` | number | 距下一日程秒数（空=2h 内无日程） | `45m` / `1h05`（本地走秒） | 30 分钟粒度刷新 + 走秒补齐；精确日程看 get_calendar |
| `unread` | number | 待摘要通知数（空=无） | 条数（不走秒） | 消息摘要开关开启才采集 |
| `tool_result` | text | 自由短文本（≤20 字符） | 原文 | `hud_display` 工具写入（AI 显式控制，非自动推送） |

**as 映射**（`as` 可省略，按元素类型推断：arc→sweep、dot→count、text→text、其他→enum）：

| as | 适用元素 | 映射规则 | key 类型限制 |
|---|---|---|---|
| `sweep` | arc | sweep = 值/100×360（钳 0–360） | percent |
| `count` | dot | 光点数 = 值/100×容量（向右排布，间距 `step`，暗点画轨道） | percent |
| `enum` | 任意图形 | on（connected/busy）= 正常亮度+呼吸；off = 0.3 倍亮度、无呼吸 | enum |
| `text` | text | 文本替换为显示值（见上表） | 全部 |

护栏：单场景 bind 元素 ≤ 8；bind 元素建议配一条 ink 0 的静态轨道（弧/点阵底下），无数据时不至于空白。
文本一律 ASCII 短词（绿端美学，免双语资源）；设计准则同前——官方表盘已有时间/电量，勿重复做数据面板。

### 动画（anim）

`"anim": { "type": "spin|orbit|pulse|fade", "period": 秒, "reverse": bool, "orbitR": px }`

- `spin`：绕元素自身 (x,y) 旋转。
- `orbit`：元素作为光点绕 (x,y) 公转，轨道半径 `orbitR`（默认 100）。
- `pulse`：透明度呼吸（0.35–1）。
- `fade`：透明度摆动（0.2–1，慢于 pulse）。

## 墨色（stroke / fillInk）

| 档 | 色值 | 语义 |
|---|---|---|
| 0 | `#1E5C36` | 暗轨（最底层的结构线） |
| 1 | `#2E7A4B` | 中轨 |
| 2 | `#9FE8B8` | 次亮（辅助文字级） |
| 3 | `#46FF86` | 亮绿（主强调，省着用） |

## 护栏（解析期强制，超限直接拒绝）

| 项 | 上限 |
|---|---|
| 展开后元素总数 | 64 |
| 带动画元素数 | 6 |
| `use` 嵌套深度 | 2 |
| dslJson 字符数 | 12 000 |
| bind 元素数 | 8 |
| text 内容长度 | 20 字符 |
| 坐标/半径 | 钳制到 [-50, 530]×[-50, 690] |

## 协议

`AiChannel.TOPIC_HUD_CTRL = "rokidlab_hud_ctrl"`，载荷 `[cmd, version, action, dslJson]`：

- `try`：眼镜端 12s 试戴（自动收起）
- `apply`：常驻（直到 `hide`）
- `hide`：收起（dslJson 空串）

手机端 `preview` 动作只渲染本地预览卡，不下发。

数据下行：`AiChannel.TOPIC_HUD_DATA = "rokidlab_hud_data"`，载荷 `[cmd, version, count, k1, v1, …]`
（事件驱动小包+节流，只发变化的键；眼镜端存 dataMap，更新即重绘。键白名单见「数据绑定」表）。
重连时手机端全量重发（`HudDataHub.resendAll`），新会话的眼镜端 dataMap 不缺历史键。
`tool_result` 键由 `hud_display` 工具写入（AI 显式把工具结果/状态词上屏），其余键由手机端系统状态采集。

## 示例（贾维斯轨道风）

```json
{
  "v": 1,
  "bg": { "scanline": 0.08, "grid": 48, "gridOpacity": 0.1 },
  "macros": {
    "satellite": [
      { "type": "dot", "r": 2.4, "anim": { "type": "orbit", "period": 34, "orbitR": 148 } }
    ]
  },
  "scene": [
    { "type": "brackets", "len": 20, "inset": 8, "width": 2 },
    { "type": "circle", "zone": "top-center", "x": 112, "y": 66, "r": 52, "stroke": 1 },
    { "type": "arc", "zone": "top-center", "x": 112, "y": 66, "r": 44,
      "start": 0, "sweep": 140, "anim": { "type": "spin", "period": 50 } },
    { "type": "circle", "zone": "full", "x": 240, "y": 320, "r": 190, "stroke": 1, "opacity": 0.5 },
    { "type": "use", "use": "satellite", "zone": "full", "x": 240, "y": 320 },
    { "type": "ruler", "zone": "C", "x": 34, "y": 596, "w": 412, "step": 48, "major": 3, "stroke": 2 }
  ]
}
```
