# HUD DSL 规范（生成式眼镜 HUD，v1 语法 + v2 参数化/表达式）

> 手机端对话经 `glass_hud` 工具生成场景 DSL → 手机端渲染预览卡 → 下发
> `AiChannel.TOPIC_HUD_CTRL` → 眼镜端 `HudOverlayController` 解释渲染为悬浮层。
> 手机端解析器：`phone-app/.../glasses/HudDsl.kt`；眼镜端解释器：`RokidLink/.../HudOverlayController.kt`（两者逻辑同源，双副本维护）。

## 设计原则

1. **原子层足够低**：只有几何/发光原语，不固化任何风格词汇——风格全部由宏（macros）组合表达，宏随场景一起下发，眼镜端永不升级即可渲染新风格。
2. **单绿屏物理约束**：所有颜色收敛为 4 档「墨色」（ink 0–3），由绿屏物理特性决定，DSL 不允许出现任意色值。
3. **护栏优先**：解释器在解析期就拒绝超限场景，防止把眼镜拖死。
4. **风格多样性由提示词层负责**：DSL 与解释器不感知风格；**改风格策略不动本协议**。
   - 2026-10-21 定稿「cheatsheet 只给语法骨架不给视觉示例」——初衷防趋同，但 2026-10-24 用户实测「不管什么风格，出来的 HUD 都差不多」：零视觉锚点反而把产出拉向先验收均值（同心圆 + brackets + 扫描线的「默认科幻脸」），语法骨架里的 bg 默认值被照抄，且无反同构机制（「连续生成必须不同」一句话压不住 in-context 自我模仿）。
   - 2026-10-24 修订（cheatsheet 结构重排）：**创作契约前置**（立意三问 + 默认套路黑名单 + bg 按意象定制 + 构图范式轮换清单 + 多样性铁律）+ **正交构图示例矩阵**（三个极小片段：阵列重复/极简单线/角落栖息，只示范构图差异、明示禁止照抄）。防趋同的正确解法既不是「不给示例」（拉向均值）也不是「给唯一示例」（单一锚点），而是差异极大的多锚点 + 黑名单。
   - 2026-10-25 修订（用户四连实测反馈，全部落在提示词层与工具层，未动 DSL/协议/渲染）：
     - 「让做很多动画还是做不了/不会组合」⇒ 契约⑤的克制被模型当成硬顶。cheatsheet 新增【动画编排】段：预算明示（48 实例/256 元素/32000 字符）+ 组合模式（每元素≤2，spin+glow/orbit+pulse/dashFlow+fall…）+ 编排三法（分组错峰 phase/类型混搭/宏实例化）+ 明确「用户要求丰富时契约让位」。
     - 「不主动找答案/不主动看参考」⇒ 能力与提示双缺口：fetch_webpage 原先剥掉所有标签、模型拿不到页面图片 URL（`WebTools.extractImageUrls` 现按 ≤8 张 http/https 直链列出，懒加载属性优先于占位 src）；system prompt 新增【创作先找参考】条款（设计/创作任务+具体风格词 ⇒ 先 search_web，要不要检索取决于模型有没有把握、不取决于用户提没提）；cheatsheet 图片节补「search_web→fetch_webpage→hud_image」工作流。hud_image 的 URL 下载同步改走 NetGuard（引导模型传网页图 URL 后，裸连会成为内网探测旁路）。
     - 「预览/保存跟设计有出入」⇒ 根因是 glass_hud 无状态（scene 每次重传、模型重新生成即漂移）。新增 lastScene 记忆（内存 + `filesDir/hud_last_scene.json`）：try/apply/save 不传 scene 即零出入沿用上一次设计；`pickSceneJson` 纯函数由单测钉住（参数优先、缺省沿用、都没有返回 null）。
   - 2026-10-25 **skill 化改造**（用户定调：DSL 做框架，设计规范做成可升级 skill，代码与规范各改各的，参考 aiui-dev 的技能模式）：创作规范从 Kotlin 字符串常量（改一轮要编译+打包+装机，眼镜端还要 CXR 通道）迁入**内置技能 `hud-design`**（`phone-app/src/main/assets/skills/hud-design/SKILL.md`，经 `load_skill` 按需加载），上游 = gitee 独立仓库（dlover1314/rokidlab-hud-skill），设置页技能管理可「同步官方」拉新版。**三源分工**（谁是源，防双写漂移）：
     | 层 | 载体 | 拍什么 | 为什么在这 |
     |---|---|---|---|
     | 协议/语法 | `HudDsl.kt` + `glass_hud` 工具描述里的最小语法集 | 语法契约、限额、校验 | 与解析器同版本；上游 skill 与 App 解析器错配会写出被拒的 DSL ⇒ **版本强耦合，不进独立仓库** |
     | 风格/规范 | `assets/skills/hud-design/SKILL.md`（gitee 可升级） | 创作契约/黑名单/构图范式/多样性铁律/动画编排/参考工作流/正交示例 | 演进频率远高于协议；改规范不再需要改代码发版 |
     | 开发者文档 | 本文件 | 双端契约、字段语义 | 不随包进模型 |
   - 示例语法由 `HudCheatsheetTest` 防腐烂（改坏示例即测试红——模型会照抄示例，示例错了比没有示例更糟）；另钉住：技能正文 ≤12000 字符全文加载阈值、技能名与 glass_hud 描述的 `load_skill(name="hud-design")` 纪律互相咬合。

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

元素坐标默认相对 `zone` 矩形**中心**；缺省 `x`/`y` 时取区域中心。区域矩形针对官方表盘页实测（480×640）：

| zone | left | top | width | height | 说明 |
|---|---|---|---|---|---|
| `top-center` | 128 | 8 | 224 | 133 | 自定义图盒子位 |
| `A` | 8 | 10 | 116 | 180 | 表盘左上空闲区 |
| `B` | 356 | 10 | 118 | 180 | 表盘右上空闲区 |
| `C` | 6 | 552 | 468 | 80 | 状态栏下方横带 |
| `full` | 0 | 0 | 480 | 640 | 全屏（默认） |

⚠️ **坐标空间 = 中心原点（2026-10-21 翻转，勿改回左上角）**：`x,y` 是元素定位点相对**区域中心**的偏移
（`full` 画布中心 = 0,0；+x 向右，+y 向下；偏移可正可负，-150 = 中心左 150px），不是左上角绝对值。
旧语义是「相对区域左上角的绝对值」，实测两轮模型都按中心原点思维写坐标（把 `x:0,y:0` 当画布中心、
四角装饰写 ±152/±236 负数偏移）⇒ 照片被扔到左上角、负数偏移被 clampCoord 压糊在角上
（设备截图 + 会话日志实锤）。翻成中心原点后，模型的自然写法即正确写法。

**定位规则所有元素一致**：`circle`/`dot`/`arc`/`polygon`/`ping` = 中心点；
`rect`/`image`/`brackets`/`ruler` = 框中心（极少数要左上角定位才加 `"anchor":"topleft"` opt-out）；
`line` = (x,y)→(x2,y2) 两端；`path` 的 `d` 是以元素 x,y 为原点的局部坐标；`text` = 基线锚点。
宏内部件缺省 x/y = use 定位点（2026-10-20 修复在此语义下自动保持）。

## 元素（type）

公共字段：`zone`、`x`、`y`、`opacity`(0–1)、`glow`(**2026-11-19 霓虹光晕**：半径 px，0–12 默认 0——主几何之前先画一遍低透明模糊同形（BlurMaskFilter，硬件加速 API 28+；不支持时静默无光晕），适合霓虹描边/发光点，配 `anim glow` 亮度呼吸更佳；别整场景上光晕——模糊 pass 倍增绘制开销；⚠️ 双端 PARSE-SYNC：`HudDsl.El.glow` ↔ 眼镜端 `El.glow`，数值替换白名单/EXPR_ATTRS 均已含 `glow`)、`width`(线宽 px)、`stroke`(墨色档 0–3，默认 3)、
`color`(**2026-10-30 方案 A 彩色预留**：`ok`/`warn`/`danger`/`info`/`accent1..4` token 或 `"#RRGGBB"`——
彩屏硬件直用原色，当前单绿眼镜按 Rec.601 亮度自动降级映射墨档 0–3（`HudInk.lumInk`），主题写一次两代硬件通用；
未设 = 用 stroke 墨档，老主题零影响)、`fillInk`(填充墨色档，-1 = 不填充，默认)、
`grad`(**2026-10-30 v2.2 线性填充渐变**，见「线性渐变」节)、`dash`([on, off] 虚线)、`anim`、`bindOn`("enum键:值" 条件显隐)。

| type | 专属字段 | 说明 |
|---|---|---|
| `circle` | `r` 或 `rx`/`ry` | 圆环（stroke）；`rx`/`ry` 定义椭圆（缺省 = r，斜视角轨道用） |
| `arc` | `r`、`start`(度,0=正上)、`sweep`(度) | 弧段 |
| `line` | `x2`、`y2` | 线段（(x,y) → (x2,y2)，两端同为相对区域中心的偏移） |
| `rect` | `w`、`h`、`radius`(圆角 px，缺省 0)、`anchor`(topleft) | 矩形（x,y = 框中心；`anchor:"topleft"` 时 x,y = 框左上角） |
| `dot` | `r` | 实心圆点 |
| `polygon` | `r`、`sides`(≥3) 或 `pts` | 正多边形（外接圆半径，x,y = 圆心）；**v2.1**：`pts:"x,y x,y ..."` 任意顶点串（3–16 个，局部坐标以元素 x,y 为原点、同 `d` 语义，与 `sides` 二选一；scale 呼吸围绕定位点缩放） |
| `path` | `d` | SVG 路径（支持 M/L/H/V/C/Q/Z；`d` 为以元素 x,y 为原点的**局部坐标**）；**v2.1 加 `A`**：`A rx ry rot large-arc sweep x y`（SVG 椭圆弧端点式全语义，rot 任意角度，双端 W3C F.6.5 换算；退化：rx/ry=0→直线，起终点重合→空段） |
| `use` | `use`(宏名)、`dx`/`dy`(可选偏移)、`rot`(整组旋转度)、`mirror`(整组水平镜像) | 展开宏（宏内元素带各自 zone/x/y，加 dx/dy 平移）；rot/mirror 绕 use 定位点（use 所在 zone 中心+x/y+dx/dy）做整组变换，不支持嵌套变换 |
| `repeat`（v2.6 程序化阵列） | `mode`(ring/line/grid，默认 ring)、`n`(次数 1–64)、`body`(重复的元素模板数组，1–8 项)；ring: `x`/`y`(圆心)、`r`(半径)、`from`/`to`(起止角度，默认 0/360)；line: `x`/`y`(起点)、`x2`/`y2`(终点)；grid: `x`/`y`(起点)、`cols`(列数)、`dx`/`dy`(步长) | **程序化展开**：解析期把 body 迭代 n 次，每轮注入循环参数（见下），自身不产生元素。⚠️ body 必须显式写 `"x":"p.x","y":"p.y"` 才能落到阵列点（省略则全堆到 repeat 定位点）；body 内不可再套 repeat/use（深度护栏 2）；n×body 展开后总数仍受 `MAX_ELEMENTS=256` 兜底。用于电路节点环、走线阵列、网格、放射线等密集结构——替代手写几十上百个坐标 |

#### repeat 循环参数（每轮注入 scope，可直接作数值属性或进 `expr:`）

| 参数 | 含义 | 可用模式 |
|---|---|---|
| `p.x` / `p.y` | 阵列点相对 repeat 定位点 x/y 的偏移（px） | 全部 |
| `p.i` | 0 起的迭代序号 | 全部 |
| `p.t` | 归一化进度 0..1（n>1 时 `i/(n-1)`，否则 0） | 全部 |
| `p.ang` | 当前点角度（度） | ring |
| `p.col` / `p.row` | 当前列 / 行序号 | grid |

示例（一圈 12 个辉光节点，展开后 12 个 dot）：
```json
{"type":"repeat","mode":"ring","n":12,"x":0,"y":0,"r":60,"from":0,"to":360,
 "body":[{"type":"dot","x":"p.x","y":"p.y","r":1.5,"glow":2,
          "opacity":"expr:0.4+0.6*p.t"}]}
```
每轮 `p.x/p.y=60·(cosθ,sinθ)`、`p.ang=θ`、`p.t=i/11`；`expr` 内 `p.t` 在解析期替换为数字字面量（复用宏参数替换机制，零运行时开销）。双端同源：`HudDsl.expandRepeat`（手机）与 `HudOverlayController.expandRepeat`（眼镜）逐行镜像。

| `brackets` | `w`/`h`(框大小，缺省=全屏)、`len`(臂长 px)、`inset`(框内缩 px) | 四角 L 形角标框（x,y = 框中心；旧实现固定屏幕四角且忽略 w/h/y，2026-10-21 重写） |
| `ruler` | `w`、`step`(刻度间距)、`major`(长刻度间隔) | 水平刻度尺（x,y = 刻度行中心，从 x-w/2 向右排） |
| `ping` | `r`(最大扩散半径)、`interval`(秒) | 扩散脉冲（必须带 anim 外的 interval） |
| `text` | `content`、`size`(px,8–48,默认24)、`align`(left/center,默认left)、`dir`(down=逐字符纵排,步进 size×1.2,x,y 为首字符锚点)、`hollow`(**2026-10-30** true=空心字,描边填充,描边宽=size/14 随字号缩放)、`mw`(**2026-10-30 v2.3** marquee 裁剪窗口宽 px,40–480,仅 marquee 动画消费,缺省 0=滚到有效区域右缘)、`font`(**2026-10-30 v2.4** mono/bold/italic/bolditalic 字体**样式**,不做字体族) | 文本（x,y = 基线锚点；content 或 bind 必有其一，≤20 字符；**P1-1：content 支持 `\n` 显式换行，≤4 行、每行 ≤20 字符，中文可用**——行距 size×1.2，align 逐行生效；不做自动 wrap：measureText 跨设备有 1 字级差异，双端不一致。字形以眼镜端系统字体为准，小字号中文可读性待实测。带 marquee 时单行上限放宽到 60、align 忽略，见「marquee 跑马灯」节；`content` 可内联 `{expr:算式}` 插值，见「content 插值」节） |
| `image` | `id`、`w`、`h`、`anchor`(topleft)、`mask`(circle/round)、`blend`(screen/add/multiply) | 位图主视觉（x,y = 显示框中心，图按 contain 居中适配 w×h 框；`anchor:"topleft"` 时 x,y = 框左上角；居中构图直接写 x:0,y:0，免手算；id 为 `hud_image` 工具登记的资源 id；不支持 stroke/fillInk/width/dash；mask/blend 见「图片主视觉」节） |
| `video`（2026-11-25 透明视频） | `id`、`w`、`h`、`loop`(缺省 true 循环)、`speed`(0.25–4,缺省 1)、`mask`(circle/round)、`blend`(screen/add/multiply)、`rot`(自转度) | 透明视频主视觉（x,y = 显示框中心，同 image 语义；id 为 `hud_video` 工具登记的资源 id；**必须带 alpha 的透明 webm/VP9**；眼镜端独立 WebView 浮层播放——Chromium 原生保 alpha，MediaPlayer 会丢透明变黑底；支持 `expr:` 逐帧动画如 `x:"expr:sin(t*0.4)*100"` 来回溜达；上限 2，见「视频主视觉」节） |

### 图片主视觉（hud_image 两步式）

位图不内嵌 DSL（32 000 字符护栏也装不下图片），走**先资源后场景**两步：

1. 模型调 `hud_image` 工具传图片地址（http/https URL、**本地文件路径** `file://` 或绝对路径、或 base64）→ 手机端等比缩到长边 ≤240px、
   JPEG q80 编码，登记进 4 槽 LRU 表（id 自增 `img1`/`img2`…，新登记顶掉最旧 = 旧 id 过期），
   并经 `TOPIC_HUD_IMAGE` 先行下发眼镜端缓存；
2. 在 `glass_hud` 的 scene 里引用 `{"type":"image","id":"img1","x":0,"y":0,"w","h"}`
   （x,y = 框中心相对画面中心的偏移，居中就写 0,0）。实时下发点（preview/try/apply）解析时校验 id 已登记，未登记直接拒绝（报错回给模型）；
   主题库等离线场景不校验（保存时不检查，占位框兜底）。

**本地路径优先（2026-10-21）**：用户在对话里发过的图，其 `file://` 路径会随该轮用户消息
一起附带给模型（见 `ChatScreen.sendWithAttachments`）——模型直接把这个路径传给 `hud_image`，
手机端读文件解码（先量边界再 `inSampleSize` 采样防 OOM，>32MB 拒）。
不再需要用户重传 base64，也不需要把本地图改画成矢量图或去找外部 URL。

**锚点 anchor（2026-10-21 随中心原点翻转改版）**：所有元素 x,y 语义统一为「元素定位点相对
区域中心的偏移」，box 元素（rect/image/brackets/ruler）的定位点 = 框**中心**——这正是模型的
自然写法（居中写 0,0），2026-10-21 之前它是框左上角，导致两轮实测错位。极少数场景要按左上角
定位时，显式写 `"anchor":"topleft"`（此时 x,y = 框左上角）。约束：`anchor` 仅
image/rect/brackets/ruler 支持（其他 type 写即拒）；不能与 x/y/w/h 的 `expr:` 表达式同用
（每帧求值会覆盖解析期的锚点归一化）。两端解析器（手机 `HudDsl.parseEl` /
眼镜 `HudOverlayController.parseEl`）同源实现，必须双改。

**蒙版与混合（2026-10-25 P1-3，仅 image；2026-10-30 v2.4 扩展）**：
- `"mask":"circle"`：圆形蒙版，直径 = min(w,h)（随 scale 动画呼吸缩放）；缓存 miss 的占位框
  仍是矩形虚线框。头像/圆形主视觉用。
- `"mask":"round"`（v2.4）：圆角矩形蒙版，圆角固定 `min(w,h)/8`（image 不支持 `radius`
  字段——`radius` 仍仅 rect；故自定义圆角暂不可用）。缩略图/卡片式主视觉用。
- `"blend":"screen"`：位图与已绘内容 Screen 叠印——位图黑区透出下层墨线、亮区加亮，
  做图文叠印层次（配 ink 0 暗轨/线稿底效果明显）。
- `"blend":"add"`（v2.4）：加色叠印（PorterDuff ADD）——比 screen 更硬的提亮，适合光晕/高光。
- `"blend":"multiply"`（v2.4）：乘算压暗——位图与下层取乘积，做暗部纹理/阴影层次。
- 两个字段仅 image 支持（其他 type 写即拒），值白名单外解析期拒绝；双端渲染同源。

⚠️ **存量主题影响**：2026-10-21 之前的已存主题按旧「左上角绝对值」语义保存，翻转后会整体位移
（如 full 区域 x=240,y=320 旧=画布中心、新=中心右下方 240px 外）——让模型重新生成，
或 `load` 后把坐标改为中心偏移量再 `save` 同名覆盖。

**主题持久化**：`save` 时场景引用的登记图随主题落盘为 `image_<id>.jpg` 副本（`filesDir/hud_themes/<id>/`）；
`use` / 主题管理页「应用」会先**按原 id 回灌**手机登记表并重推眼镜端缓存（先资源后场景），
再下发场景 DSL —— 重启、换机、登记表被顶掉后应用主题，图依然完整。
推送失败不阻塞场景下发（眼镜端画虚线占位框兜底，重新应用一次即可恢复）。
对话微调已存主题：`glass_hud` `action=load`（返回主题 DSL 原文**并记为编辑底稿**）→ `action=edit` + ops 微调 → `save` 同名覆盖（不传 scene 即保存底稿）。

### 视频主视觉（hud_video 两步式，2026-11-25）

透明视频不内嵌 DSL（体积/护栏都装不下），同样**先资源后场景**两步：

1. 模型调 `hud_video` 工具传**本地 webm 文件路径**（如桌宠皮肤 `assets/webm/<动画名>.webm`）→
   手机端读文件（≤10MB）→ base64 → 按 6000 字符/片分片逐片下发（`TOPIC_HUD_VIDEO`，
   片间 15ms 节流）→ 眼镜端按 id 攒齐 total 片 → base64 解码落盘 `filesDir/hud_videos/<id>.webm`；
2. 在 `glass_hud` 的 scene 里引用 `{"type":"video","id":"vid1","x":0,"y":0,"w","h"}`，
   可选 `loop`（缺省 true）/`speed`（0.25–4）/`mask`/`blend`/`rot`。

**为什么用透明 WebView 播放**：VP9 的 alpha 在 Matroska 里是独立附加帧，Android
`MediaPlayer`/`SurfaceView` 路径会丢弃 alpha（宠物变黑底方块）；Chromium `<video>` 原生渲染
alpha。眼镜端 `HudOverlayController.makeVideoView` 为每个 video 元素挂一个透明、
不可触焦点 WebView 子浮层，坐标按场景元素 x/y/w/h（中心原点）换算成窗口位置。
任一分片失败 ⇒ 眼镜端缺片不落盘 ⇒ 场景里该 video 无浮层（静默跳过，日志
`video overlay skipped`），重调一次 `hud_video` 即恢复。

**约束**：单场景 ≤2 个 video（每个一个浮层）；视频必须带 alpha（透明背景 webm），
不透明视频请转图用 `hud_image`（体积小一个量级）；只收本地路径，不收 http(s)。
链接断开/眼镜重连后 `hud_videos/` 落盘文件仍在，但场景重建需重新下发场景 DSL
（`rebuildVideoOverlays` 按 videoId 找已落盘文件，无需重传视频本身）。

### 局部更新协议（action=edit，2026-10-30）

**背景**：修改设计的唯一途径曾是整段重传 scene；护栏放开到 32000 字符/256 元素后，
大主题重传逼近模型单轮输出上限，JSON 写到一半被截断（用户实测「修改主题时说输出被截断」）。
`edit` 让模型只输出**改动本身**——ops 数组依序应用在上一次设计（或显式 scene 底稿）上：

| op | 形状 | 语义 |
|---|---|---|
| `set` | `{"op":"set","id"\|"index","fields":{...}}` | fields 合并进目标元素（字段值可 expr） |
| `remove` | `{"op":"remove","id"\|"index"}` | 删除元素 |
| `insert` | `{"op":"insert","element":{...},"index"?}` | 插入（index 缺省=追加到末尾） |
| `move` | `{"op":"move","id"\|"index","to":n}` | 调 z 序（移到下标 to） |
| `bg` | `{"op":"bg","fields":{...}}` | 合并进顶层 bg（无则创建） |

- 定位：`id` = 元素可选公共字段 `"eid":"名"`（解析/渲染两端均忽略，纯编辑锚）；`index` = scene 数组下标 0 起。
- 纯函数 `applyEditOps`：错误一律 `IllegalArgumentException`（message 原文回给模型自我修正）；
  任一 op 失败整体失败，底稿不被半改。ops ≤ 32。
- 执行链 `editScene`：底稿 → ops → 统一解析校验（含部件物化）→ 记为新当前设计 →
  刷新预览卡 + 附渲染帧给模型自查；后续 try/apply/save 不传 scene 即零出入沿用。

动画兼容：spin/scale/glow/pulse/fade 与 use 组变换天然生效；**orbit 与 dashFlow 拒绝**
（orbit 会以圆点替代元素本体、dashFlow 语义为描边流动，对位图无意义），解析期拒绝。
构图建议：image 放视觉重心，矢量元素做周围装饰与数据绑定。

### 主题包（.hudtheme）

本质 zip（`HudThemeStore.export` / `import`），与主题目录同构：

| 条目 | 说明 |
|---|---|
| `manifest.json` | {format:"hudtheme", v:1, name, createdAt, app} |
| `scene.json` | 场景 DSL 原文（唯一真相源） |
| `image_<imgId>.jpg` | 图片副本（可选；导入方按 `image_` 前缀解包回灌登记表，旧包没有 → 占位框兜底） |
| `preview.png` | 静态首帧（可选；缺省导入方自己渲染） |

导入为新 id 落库（重名自动加后缀）；旧版导入方显式按名读取、未知条目忽略 → 含图包向后兼容。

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
| `music` | enum | playing / paused | `PLAY` / `PAUSE` | 10s 轮询；HUD 活动窗口内才采集（2026-10-25 P1-2） |
| `timer` | number | 剩余秒数（0=无） | `MM:SS`（本地走秒） | |
| `calendar_next` | number | 距下一日程秒数（空=2h 内无日程） | `45m` / `1h05`（本地走秒） | 30 分钟粒度刷新 + 走秒补齐；精确日程看 get_calendar |
| `unread` | number | 待摘要通知数（空=无） | 条数（不走秒） | 消息摘要开关开启才采集 |
| `gps_speed` | number | km/h（空=无定位） | 取整条数 | 5s/5m GPS 订阅；权限缺失/室内无 fix 显示 `--` |
| `gps_bearing` | number | 度 0–359（空=无定位） | 八方位 `N/NE/E/SE/S/SW/W/NW` | 同上 |
| `steps` | number | 今日步数（按本地日切基线） | 条数 | 需身体活动权限；不支持计步传感器显示 `--` |
| `head_yaw` | number | 转头角（右转=正，±90°） | 取整度数 | **眼镜端 IMU 本地注入**（不走手机回环）；手机预览无此键=零位移 |
| `head_pitch` | number | 俯仰角（低头=正，与屏幕 y 同向，±90°） | 取整度数 | 同上 |
| `clock_h` / `clock_m` / `clock_s` | number | 时 0–23 / 分 0–59 / 秒 0–59 | 取整数值 | **本地时钟键**（2026-10-30）：不走数据通道、渲染端按设备时钟现取——零流量零延迟、双端一致；秒针 arc 配 `sweep:"expr:v*6"`；绑定时按走秒键重绘 |
| `clock_hm` | text | `14:30` | 原文 | 本地时钟键；`date_short`(`10-30`)、`weekday`(`周五`) 同类 |
| `music_pos` | number | 播放进度 0–100（空=未播放） | 取整数 | **系统自动推送**（2026-10-30 `LyricHudFeed` 2s 节流，播放停止清空；非 ext 名额）；进度环/条 bind 直接用 |
| `mouth` | number | 口型开合度 0–100（空=无声/闭嘴） | 取整数 | **系统自动推送**（2026-11-19 `MouthHudFeed`：云萌 PCM 链路=振幅包络按播放头查表真同步；眼镜离线 TTS=文本伪包络；~12 包/秒走 `updateMouth` 快车道**绕过 400ms 合并节流**，包络走完自动清空）；数字人矢量嘴部：circle 配 `bind{"key":"mouth","as":"offset","max":100,"amp":1}` 取 `v` + `ry:"expr:1+v/12"` 随语音张合（amp 钳 1..160 取下限=满量程仅 1px 位移可忽略） |
| `tool_result` | text | 自由短文本（≤20 字符） | 原文 | `hud_display` 工具写入（AI 显式控制，非自动推送） |
| `ext.名字` | number* | 动态值（数值或文本，写入方自定） | 原文 | **动态数据键**（2026-10-27 P1-2，见下节） |
| `ext.lc0`~`lc7` | text | 歌词逐字滚动窗口（lc0=最新字 … lc7=最老字；放歌才有值） | 单字原文 | **系统预留**（2026-10-29 `LyricHudFeed` 250ms 推进，播放停止清空；不占 ext 24 键名额） |

\* ext 键归 number 语义（比例映射须显式 `max`），但 `as=text` 显示原文——数值/文本都行。

**ext.* 动态数据键（2026-10-27 P1-2，插件数据生态入口）**：

- 键名：`ext.` + `[a-z][a-z0-9_]{0,15}`（如 `ext.mood`、`ext.focus_min`）；不在内建白名单里的
  自定义数据一律走 ext 前缀，解析器两端（手机/眼镜）按此规则放行
- 写入：`hud_display` 工具新增 `data` 参数——`{"data":{"mood":"calm","focus":25}}`（短名自动加
  `ext.` 前缀），值 ≤20 字符、空串=清除；hub 存量上限 24 个 ext 键
- 语义自定：`as=text` 显示原文（数值/文本都行）；`as=sweep/count/bar/progress/offset/spark`
  走数值路径（须显式 `max`，值须可解析为数字，否则空态）；`bindOn` 相等
  （`"bindOn":"ext.mood:calm"`）与阈值（`"bindOn":"ext.focus_min:<10"`）都支持；`key2` 也可用 ext 键
- 典型链路：AI 从对话/搜索/其他工具拿到数值 → hud_display data 写入 → 常驻场景的 bind 元素
  实时更新（如专注分钟环形弧、心情徽章、倒计时进度条）

**as 映射**（`as` 可省略，按元素类型推断：arc→sweep、dot→count、text→text、其他→enum）：

| as | 适用元素 | 映射规则 | key 类型限制 |
|---|---|---|---|
| `sweep` | arc | sweep = 值/满量程×360（钳 0–360） | percent 或 number+max |
| `count` | dot | 光点数 = 值/满量程×容量（向右排布，间距 `step`，暗点画轨道） | percent 或 number+max |
| `bar` | rect | 比例填充条：clip 裁剪填充宽 = w×值/满量程（`barFill` 墨色 0–3 默认 3；轨道用元素自身 stroke/fillInk 画） | percent 或 number+max |
| `progress` | line | 按比例描绘：从 (x,y) 画到 (x2,y2) 的值比例处（静态轨道另画一条 line） | percent 或 number+max |
| `enum` | 任意图形 | on（connected/busy/playing）= 正常亮度+呼吸；off = 0.3 倍亮度、无呼吸 | enum |
| `text` | text | 文本替换为显示值（见上表） | 全部 |
| `offset` | 任意图形 | **数据位移**（2026-10-26）：位移 = 值/满量程×`amp` px，钳 ±\|amp\|；key 绑主轴（`axis` 默认 x），`key2` 绑另一轴（数值键，须≠key） | percent 或 number+max |
| `spark` | line | **历史趋势折线**（2026-10-27）：(x,y)-(x2,y2) bbox 为趋势区，每秒采样当前值入 32 点环形缓冲（≈半分钟），窗口内自动 min/max 归一化，旧左新右；折线继承元素 stroke/width/dash | percent 或 number |

`bar`/`progress`/`offset`/`spark` 必须显式写 `as`（推断表不含它们）；`bar` 可配 `"barFill":0-3` 指定填充墨色
（仅 as=bar 的 rect 有效，越界钳制）。

**as=spark 历史趋势（2026-10-27）**：

- 语义：把数值键的**过去 ≈30 秒**画成折线（sparkline）——趋势一眼可读，比数字更省注意力
- 区：`(x,y)-(x2,y2)` 的包围盒；旧样本在左、最新在右；窗口内自动 min/max 归一化
  （全等值画水平中线），**不需要也不接受 `max`**
- 采样：每秒 1 笔入环形缓冲（32 点，双端同源 `SparkBuf`），缺数据 = NaN 缺口断线，恢复后续上；
  <2 个有效样本不绘制（轨道可另配一条静态 line，同 count/progress 惯例）
- 预览语义：手机预览逐帧采样真实数据源，趋势随预览时长逐渐成形；主题库静态缩略图**不采样**
  （`render()` 走 `sparkSample=false`，避免一次性渲染污染缓冲）
- 适合：速度/步数/电量等连续量；数值跳变类（unread、ai_state）用趋势意义不大

**as=offset 数据位移（2026-10-26，IMU 眼动/视差的头号用例）**：

- 语义：把数值按比例换成**像素位移**叠加到元素坐标上（expr 求值之后），`amp` = 满量程最大位移
  （|amp| 1–160，**负值=反向**——眼动主题可自选「跟随/反相视差」）；缺数据的轴零位移 = 元素停在原位
- 双轴眼芯：`{"key":"head_yaw","as":"offset","axis":"x","max":90,"amp":18,"key2":"head_pitch"}` ——
  转头→眼芯横滚、抬头/低头→纵滚，`max:90` = ±90° 打满 ±18px
- 数据源分工：head 键由**眼镜端** SensorManager（GAME_ROTATION_VECTOR）本地注入 dataMap——
  眼动跟随要的是转头即动，手机回环的延迟/抖动不可接受；场景绑 head 键时自动挂传感器
  （`needsHead`），HUD 收起即停。**手机预览无 head 数据 = 静态居中**，真机才动——这是预期行为
- 平滑：眼镜端 EMA 低通（α=0.35）+ 0.4° 死区 + 写入节流 ≤30Hz，静止时零重绘
- 其他用法：速度指针位移（`gps_speed` + `axis:"x"` + `max:120` + `amp:40`）等任何「数值驱动位移」

**显示模板 format（2026-10-26）**：`as=text` 的 bind 可加 `"format":"{v} km/h"`——`{v}` =
displayText 结果占位符（含 `--` 空态也替换，标签保持可见）。仅 as=text 支持；≤20 字符；必须含
`{v}`，除 `{v}` 外不允许出现花括号（解析期拒绝）；替换后超 20 字符再截断（运行时长度解析期
不可知）。应用逻辑 `HudBind.applyFormat`（手机）↔ 渲染端 `applyFormat`（眼镜）同源双副本。
典型用法：`{"key":"gps_speed","as":"text","format":"{v} km/h"}`、`{"key":"steps","as":"text","format":"{v} 步"}`。

**fadeMs 淡出（2026-10-29 歌词逐字数据流配套）**：bind 元素可加 `"fadeMs":100..10000`（毫秒）——
键值变化后元素线性淡出：alpha = 1 − (now−锚点)/fadeMs，锚点 = 该键新值到达时刻（渲染端 dataMap
到达即记账，双端同源），新值到达即重新全亮；缺省 0 = 不淡出；任意 as 可用。含 fadeMs 的场景视为
逐帧动画场景（hasAnim，自动跑 ticker，无其他动画也能连续淡出）。

**歌词逐字数据流（2026-10-29）**：播放中的歌由手机端 `LyricHudFeed` 每 250ms 把歌词拉平成字符流
（跳空白、行内按时间均分推进），滚动窗口 8 个字写入系统预留键 `ext.lc0`（最新）…`ext.lc7`（最老），
播放停止自动清空。主题把 8 个 text 元素分别 `bind {"key":"ext.lcN","as":"text","fadeMs":3000..5000}`
摆进画面（位置随机/错落/纵排皆可，可配 spin/scale）即得「新字进、老字淡出」的歌词逐字特效。
lc* 键不占 ext 24 键名额；`hud_display` 的 data 别写它们（250ms 内会被数据流覆写）。

**满量程 max（2026-10-25 P1-2）**：比例映射（sweep/count/bar/progress/offset）的 100% 基准。percent 键
恒 100（显式写 `max` 拒绝）；number 键量程各异（km/h、度、步数）**必须显式** `"max": 2..999999`
（如 `{"key":"gps_speed","as":"bar","max":120}` = 120km/h 满量程）；as=text/enum/spark 不按比例，
给 max 拒绝（spark 窗口内自动 min/max）。
缺 max 的 number 键比例映射解析期拒绝并提示「只要原值显示请用 as=text」。

护栏：单场景 bind 元素 ≤ 8；bind 元素建议配一条 ink 0 的静态轨道（弧/点阵底下），无数据时不至于空白。
文本短句优先（绿端美学；2026-10-25 P1-1 起放开中文，`\n` 最多 4 行）；设计准则同前——官方表盘已有时间/电量，勿重复做数据面板。

**条件显隐（bindOn）**：元素加 `"bindOn": "link:connected"`——enum 键当前值等于指定值时显示，
否则整元素隐藏（数据未到达时也隐藏）。与 `bind as=enum`（置暗）互补：bindOn 管「在不在」，
enum 管「亮不亮」。key 仅限 enum 键（link/ai_state/music），值任意状态串（`link:disconnected`、
`ai_state:idle`、`music:paused` 等反状态均合法）。

**bindOn 数值阈值（2026-10-25 P0-1）**：`"bindOn": "timer:<300"`——键后直接跟比较符与阈值
（写法 `key:比较符值`），条件满足才显示（无数据/非数值 → 隐藏）。比较符 `</<=/>/>=/==/!=`
（`<=` 优先于 `<` 匹配）；键限 percent/number 类（battery_glass/battery_phone/timer/calendar_next/
unread/gps_speed/gps_bearing/steps/music_pos/clock_h/clock_m/clock_s，2026-10-30 补入后四键）。
典型用法：`battery_phone:<=20` 低电量告警弧、`unread:>0` 有新消息才亮、`timer:<300` 倒计时紧迫态、
`gps_speed:>60` 超速才亮、`music:playing` 只在放音乐时显示。
相等比较（`key:值`）仍仅 enum 键；数值键误写相等（如 `timer:300`）解析期拒绝并提示阈值写法。
求值逻辑 `HudBind.matchOn`（手机）↔ `bindOnMatch`（眼镜）同源双副本。

### 动画（anim）

`anim` 可为**单对象**或**数组（最多 2 个组合动画）**：
`"anim": { "type": "...", ... }` 或 `"anim": [{...}, {...}]`。

公共动画字段：`period`（秒，1–300，默认 10）、`phase`（0–360，周期内相位偏移——错开多元素的
呼吸/旋转节奏，点阵波浪/涟漪的关键）、`reverse`（反向）、`delay`（秒，0–300，默认 0——起始延迟，
延迟期内元素停在首帧态，入场序列用不同 delay 依次进场）、`once`（布尔，默认 false——true 只播
一个周期后冻结在终态，「开机序列：先展开再稳态」的最小实现；稳态循环动画不写）。

| type | 专属字段 | 说明 | 适用元素 |
|---|---|---|---|
| `spin` | — | 绕元素自身 (x,y) 旋转 | 任意图形 |
| `orbit` | `orbitR`(px，默认 100) | 元素作为光点绕 (x,y) 公转并画轨迹环 | 任意图形（image 拒绝） |
| `pulse` | — | 透明度呼吸（0.35–1） | 任意图形 |
| `fade` | — | 透明度摆动（0.2–1，慢于 pulse） | 任意图形 |
| `scale` | `amp`(0–0.9，默认 0.3) | 半径/尺寸 ±amp 正弦呼吸（rect 绕自身中心缩放） | circle/dot/rect/polygon |
| `glow` | `amp`(0–0.9，默认 0.5) | 亮度 ±amp 呼吸 | 除 ping 外 |
| `dashFlow` | `speed`(px/s，1–300，默认 30) | 虚线蚂蚁线沿路径流动（需元素带 `dash`:[on,off]） | 描边图形（非 dot/text/ping/image） |
| `marquee` | `speed`(px/s，10–300，默认 60) | 水平循环滚动跑马灯（裁剪窗口内无缝循环，见「marquee 跑马灯」节） | 仅 text |

护栏：动画实例总数 ≤ 48（数组每项算 1 个实例，每元素 ≤ 2）；同元素动画类型不可重复；
不适用组合与缺失前提（如 dashFlow 无 dash）解析期拒绝。

## 墨色（stroke / fillInk）

| 档 | 色值 | 语义 |
|---|---|---|
| 0 | `#1E5C36` | 暗轨（最底层的结构线） |
| 1 | `#2E7A4B` | 中轨 |
| 2 | `#9FE8B8` | 次亮（辅助文字级） |
| 3 | `#46FF86` | 亮绿（主强调，省着用） |

## 线性渐变 grad（2026-10-30 v2.2，评测缺口第 3 项）

```json
{"type":"rect","x":0,"y":200,"w":300,"h":24,
 "grad":{"from":"0","to":"3","angle":0}}
```

`grad` = `{"from":端点色, "to":端点色, "angle":度}`：

| 字段 | 取值 | 缺省 |
|---|---|---|
| `from`/`to` | 墨档 `"0"`–`"3"`、`color` 同款 token（`ok`/`warn`/`danger`/`info`/`accent1..4`）或 `"#RRGGBB"` | 必填（缺即拒） |
| `angle` | 屏幕数学角度（y 向下）：`90`=上→下、`0`=左→右、`180`=下→上；归一化 0–360（540≡180 静默归一） | 90（上→下） |

语义（与 `fillInk` 平涂的关系）：

- **适用类型白名单**：`rect`/`circle`/`dot`/`polygon`/`path`——其余类型（line/arc/brackets/ruler/ping/text/image/use）解析期直接拒绝（渐变只做填充不作用于描边，描边仍走 stroke 墨档）；
- **存在即启用填充**：`grad` 写了就覆盖 `fillInk` 平涂（无论 `fillInk` 是否设），与描边无关；典型用法 = 渐变填充 + 一条 `stroke` 描边；
- **解析期定型**：`from`/`to` 经 `HudInk.parse` 定型为 ARGB 对随 DSL 下发，渲染端零解析；
- **方向**：渐变沿元素**包围盒**定向（rect = 框、circle/dot = 圆外接方、polygon = 顶点实际包围盒、path = 路径实测包围盒），端点 = 包围盒中心 ± 半投影，恰好铺满元素；scale 呼吸时包围盒同步缩放（path 不参与 scale）；
- **单绿呈现**：ARGB 直接给 `LinearGradient`，单绿硬件按亮度自然呈现「暗→亮」渐变（与 `color` 字段「写一次两端通用」同思路）；不做墨档降档——渐变的明暗就是内容本身。

## 护栏（解析期强制，超限直接拒绝）

| 项 | 上限 |
|---|---|
| 展开后元素总数 | 256 |
| 动画实例数（每元素 ≤2 组合） | 48 |
| `use` 嵌套深度 | 2 |
| `repeat.n`（单次迭代数） | 64 |
| `repeat.body`（模板元素数） | 8 |
| dslJson 字符数 | 32 000 |
| bind 元素数 | 8 |
| text 内容长度 | 20 字符（带 marquee 动画的 text 单行放宽到 60，见「marquee 跑马灯」；含 `{expr:}` 插值时按原文 ≤40、≤4 段，见「content 插值」） |
| image 元素数 | 4（引用的**不同资源 id** 也 ≤4：帧序列与多图共享 4 槽位图缓存） |
| video 元素数 | 2（引用的**不同资源 id** 也 ≤2：每个 video 一个 WebView 浮层，内存/合成开销远大于位图） |
| 坐标/半径 | 钳制到 [-50, 530]×[-50, 690] |

> 2026-10-26：`image 元素数` 上限 2→4（2 槽太紧：主视觉+底图即满；240×240×4 ≈ 230KB/张，
> 双端 4 槽 ~1.8MB 付得起。四处同步：手机 `HudDsl.MAX_IMAGES` / 眼镜 `MAX_IMAGES` +
> `IMAGE_CACHE_SIZE` / `GlassesImageCacheMirror.SLOTS`）。
>
> 2026-10-30：元素 128→256、dslJson 16 000→32 000（硬件摸底 E512=75% CPU 有余量 +
> 眼镜端 debugApply 已异步 parse，主线程不再被大场景解析卡住）；新增「不同资源 id ≤4」护栏
> 配套帧序列（超过会反复换入换出 LRU 位图缓存，每帧 miss = 重新解码）。

## 协议

`AiChannel.TOPIC_HUD_CTRL = "rokidlab_hud_ctrl"`，载荷 `[cmd, version, action, dslJson]`：

- `try`：眼镜端 60s 试戴（自动收起；2026-10-25 用户要求由 12s 调长，`TRY_ON_MS`）
- `apply`：常驻（直到 `hide`）
- `hide`：收起（dslJson 空串）

手机端 `preview` 动作只渲染本地预览卡，不下发。

预览卡时间轴（2026-10-25 P1-4，纯手机端）：预览画布下方一行「播放/暂停 + 0–30s 滑块 + 时刻
读数」——拖动滑块即暂停并把 t 钉到该时刻（`HudRenderer.renderFrame` 本来就按 t 画，核对任意
动画中间帧），点播放从当前 t 继续；播放超过 30s 滑块钉在末端（动画继续播，拖动即定位）。
对话预览卡 / 全屏 / 主题管理预览三个面共用同一画布组件，自动获得时间轴。协议零改、眼镜端零改。

### 预览与眼镜端的差异（2026-10-30 用户报「手机预览跟实际不一致」后的处置）

**已修（结构性偏差）**：

| 差异 | 旧行为（错） | 现行为 |
|---|---|---|
| 背景 | 预览恒铺不透明 `#050805` 黑底；眼镜端是 `PixelFormat.TRANSLUCENT` 叠加层、**从不铺底色**（真实环境透出）⇒ 预览里墨档 0/1 的暗线「看得见」，戴上去就糊 | 实时预览走「环境模拟底」（对角渐变 + 柔光斑 + 暗角）+ `renderFrame(opaqueBg=false)` 透明叠加，结构与真机一致；PNG 留档/缩略图仍铺实底（文件需要不透明底） |
| 起始时刻 | 预览从 `t=0` 起播，带 `delay` 的入场元素还没出现 ⇒ 看起来「比真机少元素」 | 起点 `PREVIEW_START_MS = 3000ms` 稳态，与 `action=look` 的 `DEFAULT_LOOK_T` 同源同值（预览首帧 = 模型自查帧 = 戴上去看到的画面） |

**固有差异（设计内，不是缺陷）**：

- `head_yaw` / `head_pitch` 视差：预览无 IMU ⇒ 静止；眼镜端跟着头部实时位移。构图要经得起位移（关键元素留边距）。
- 彩色预览开关（预览卡调色板图标）：开启后显示 `color` 原色，眼镜端单绿硬件恒按亮度降级墨档。默认关闭（= 眼镜所见）。
- 动画相位：预览从卡片创建起算，眼镜端从下发时刻起算，同一时刻快照必然不同相位——比对请用时间轴滑块钉同一 t。
- 字体度量：`measureText` 跨设备有 1 字级差异（眼镜端系统字体为准），故不做自动 wrap；弧排/跑马灯的字符间距会有细微不同。
- 图片：眼镜端 LRU 4 槽，缓存 miss 画虚线占位框；手机登记表命中则预览有图。重新 `use` 一次即可恢复。
- 单绿亮度：眼镜是单色绿显，墨档 3 最亮；亮度感知受环境光影响，黑底预览无法代表强光下观感。

数据下行：`AiChannel.TOPIC_HUD_DATA = "rokidlab_hud_data"`，载荷 `[cmd, version, count, k1, v1, …]`
（事件驱动小包+节流，只发变化的键；眼镜端存 dataMap，更新即重绘。键白名单见「数据绑定」表）。
重连时手机端全量重发（`HudDataHub.resendAll`），新会话的眼镜端 dataMap 不缺历史键。
`tool_result` 与 `ext.*` 动态键由 `hud_display` 工具写入（AI 显式控制，非自动推送），其余键由手机端系统状态采集。

采集键启停（2026-10-25 P1-2）：gps_speed/gps_bearing/steps/music 由手机端按需采集——场景绑定这些键
⇒ 采集器常开；未绑定则活动窗口兜底（glass_hud 下发/hud_display 后续期 10 分钟），`hide` 或空闲超时即停
并清数据（HUD 显示空态，不留过期值）。定位/身体活动权限缺失时静默跳过对应采集器（不弹权限框，
授权后下次窗口自动续上）。

图片资源下行：`AiChannel.TOPIC_HUD_IMAGE = "rokidlab_hud_image"`，载荷 `[cmd, version, id, base64Jpeg]`
（`hud_image` 工具下发，**必须先于引用它的 hud_ctrl 场景到达**；眼镜端 4 槽 LRU 缓存（2026-10-26 由 2 槽扩容），
miss 时画虚线占位框、不拒绝场景）。

### 视觉闭环（2026-10-30 P0，底层框架化决策 3）

agent 生成后不再盲画——渲染帧回传对话上下文，多模态模型看图自查（构图/密度/墨色层次/
重叠越界），主动修正后再交付用户。技术链路复用 look_at_view/capture_screen 的出图通道：

- `glass_hud action=preview` **显式传了新 scene** ⇒ 自动渲染一帧（默认 t=3s，`lookTimeOf`
  缺省/解析失败回退，钳 0..300）挂 `VisionToolProvider.offerRenderFrame`；省略 scene（沿用
  上次设计）不重复注入——上次已看过，同帧注入只烧 token 不产生信息。
- `glass_hud action=look`：模型主动取帧，`t` 指定时刻（秒，0-300；查 once 入场终态传大值、
  查首帧传 0）。scene 省略 = 看上一次设计；无任何历史设计时拒绝并提示先 preview。
- 帧渲染与预览卡完全同源：`HudRenderer.renderFrame(scene, t, canvas, data, anchors, images,
  sparkSample=false)`，`data/anchors` 取 `HudDataHub` 实时值（bind 元素显示真实数据而非空态），
  hud_image 登记图 miss 画占位框——**模型看到的帧 = 用户预览卡所见**。JPEG q85 全分辨率
  480x640（自查要看清细节），落盘不要求（帧只为看图，无 show_image/ffmpeg 需求）。
- 投递判定走 `VisionToolProvider.visionPathAvailable`（唯一判据：开了「图像理解」且模型
  supportsImage）——不可用时不挂帧、工具结果**不得**承诺图片（防幻觉描述）。OCR 转文字
  路径对自家渲染帧无意义，刻意不走。
- 注入消息的 caption（AiConversationService lookImages 循环）按工具名区分：glass_hud 的
  帧标注为「你刚设计的场景」，附自查清单——与 look_at_view（现实世界）/capture_screen
  （手机屏幕）三类来源三种措辞，防转述错位。
- `glass_hud` 已登记 `pendingImageTools`：主循环工具执行后同线程取帧注入带 image_url 的
  user 消息（同轮生效）；收尾总结轮与 look/capture 同规则整体摘除（总结轮无带图注入链）。

## v2：参数化与表达式（2026-10-21）

框架化核心：type 表冻结，新效果不再加代码，而是三块积木组合——AI 拿到用户意象后组装配置。

### 宏实例参数（空间维）

宏定义内字段值可写 `"p.名字"`（use 未提供且无缺省 → 拒绝）或 `"p.名字|缺省"`；`use` 时用 `p` 对象逐实例注入，解析期静态替换，零运行时开销：

```json
{"macros": {"rain": [
     {"type": "text", "content": "1", "x": "p.x", "y": "expr:(t*p.v0)%h", "dir": "down"}
 ]},
 "scene": [
     {"type": "use", "use": "rain", "p": {"x": 32, "v0": 60}},
     {"type": "use", "use": "rain", "p": {"x": 64, "v0": 110}}
 ]}
```

- 可参数化字段：数值字段 + `delay` + `dash` + `anim`（对象/数组整体）；**v2.4 加字符串字段** `color` / `font` / `mask` / `blend` / `grad.from` / `grad.to`（枚举或 token 字符串）；其余字段出现 `p.*` 解析期拒绝
- **v2.4 p 值可为字符串**：数值字段的 p 值仍必须是数字（写字符串 → 报错「必须是数字」），
  枚举/颜色字段的 p 值可为字符串，缺省写法 `"p.c|info"` 的缺省部分同样可为字符串。`grad` 对象
  递归替换 `from`/`to`（如 `"grad":{"from":"p.a|1","to":"p.b|3"}`）
- expr 体内可引用宏参数 `p.名字`（解析期替换为数字字面量，如 `(t*p.v0)%h`）；**表达式里只认数值参数**——`p.名字` 是字符串时报错（表达式没有字符串域）
- 护栏：单宏 `p.*` 引用 ≤12 处；单 use 的 p 键 ≤6；参数名 `[a-z][a-zA-Z0-9]{0,11}`；嵌套 use 作用域合并（外层继承、内层覆盖）

### 部件库 part:（2026-10-30 v3，决策 1：用户积累机制）

框架只提供机制、不内置任何部件（出厂种子为空）：agent 在设计中发现值得复用的组合 →
`glass_hud action=part_save`（`part`=部件名、`elements`=元素数组）存为**带参部件**（用户部件库，
`filesDir/hud_parts/<名>.json` 持久化，`HudParts` 管理）→ 后续场景以
`{"type":"use","use":"part:名字","p":{...}}` 引用。

- 名字：`part:` + `[a-z][a-z0-9_]{0,15}`（如 `part:rain`、`part:eye_core`）；`part_list` 动作查看已有部件
- 参数化：部件元素字段可写 `"p.名字"`（use 未提供且无缺省 → 拒绝）或 `"p.名字|缺省"`——与宏实例
  参数**同一套机制**（p 注入、护栏、use 嵌套深度、组变换全部通用）；部件可套部件（≤2 层）
- **手机端展开、眼镜端零感知**：scene 下发/预览/入库前经 `HudDsl.materializeParts` 物化——被引用
  部件（含传递闭包）的定义内联为 `__part_名字` 宏、引用全树改写，产出**自包含** DSL；眼镜端 /
  预览卡 / 主题库只见普通宏。`__part_` 为物化保留前缀——用户宏与部件物化同名冲突即拒
  （物化会覆写它，静默覆盖是数据丢失；物化产物本身可正常 parse）；物化后超 32 000 字符
  拒绝（部件体随场景内联，眼镜端同一护栏会拒，源头先报清楚）
- **主题包零改动**：主题 DSL 保存的是物化后的自包含场景，`.hudtheme` 无需携带部件条目——比
  原案「打包携带/导入回灌」更简单且更健壮（部件库被清空主题依然完整可用）
- 校验分工：`part_save` 时做定义级校验（`HudDsl.validatePart`：名字格式/非空/每项是对象/`p.*`
  规则与宏一致）；元素与护栏的完整校验在部件被场景引用的解析期发生（lastScene 记忆、预览卡、
  主题库里的 DSL 均为物化后形态）

### v3 表达力扩展（2026-10-30 三批：缓动 / 弧排 / 帧序列 / 自定义字体 / 自转 / 转场）

基于 2026-10-24 硬件摸底（渲染算力富余 10 倍+，瓶颈在表达预算）的能力补齐：

**anim.ease 缓动**（双端，PARSE-SYNC(ease) 门禁）
- `"ease":"linear|in|out|inout|back"`，缺省 linear = 历史行为（正弦呼吸/匀速）零变化
- 呼吸类 `pulse/fade/scale/glow`：三角波折返 + 缓动整形，循环点速度为零无断裂
- 一次性 `spin/orbit` 须配合 `once:true`：进度整形（`back` 允许越过 360° 再回弹落位；
  orbit 越过整圆等于回到起点，钳回 [0,1]）——「入场回弹落位」专用
- `fall/marquee/dashFlow` 一律拒绝（流动动画加缓动会在循环点产生速度断裂）
- 可被宏参数化（字符串域：`"p.e|out"`）

**text.arcR 弧排文字**（双端，PARSE-SYNC(arctext) 门禁）
- `arcR`: 弧排半径 px，`|arcR| ∈ [24,400]`；`>0` 顶弧（外凸，字顶朝外）、`<0` 底弧（内凹，字顶朝圆心）；
  `0`（缺省）= 普通横排
- 圆心 = 元素 `(x,y)`，字符**基线**落在圆上，整串关于正顶/正底居中、左→右阅读，逐字符测量 + 切向旋转；
  `align` 忽略；单行 ≤24 字符（超出截断）
- 与 `dir:"down"`、`marquee`、`fall` 互斥（解析期拒绝）；bind/tpl 运行时产出含 `\n` 时整段回退横排（防御）

**image.rot 自转 / frames 帧序列**（双端）
- `rot`: 绕框中心自转角度（-360..360，默认 0）；`mask`/`blend` 随转；占位框同语义；数值属性可配 expr/宏参数
- `frames`: 2–4 个已登记 hud_image id 的数组，按 `frameMs`（默认 250ms，钳 [60,5000]）循环换帧；
  与 `id` 二选一（解析期拒绝同现）
- **不同资源 id 总数 ≤4**（新护栏）：帧序列与多图共享眼镜端 4 槽 LRU 位图缓存，超限反复换入换出
  （每帧 miss = 重新解码）——元素数护栏管「画几次」，这条管「驻留几张」

**自定义字体 font:"font:名字"**（双端）
- `font` 字段接受内置样式（`mono/bold/italic/bolditalic`）或 `"font:名字"` 自定义引用；
  名字 `[a-z][a-z0-9_]{0,31}`
- 投放：ttf 文件放**双端** `filesDir/hud_fonts/<名字>.ttf`（眼镜端 `adb push` 到
  `/sdcard/Android/data/com.rokidlab.rokidlink/files/hud_fonts/`，手机端同理）；
  双端各持 LRU 4 槽缓存；文件缺失/解码失败 = 回退默认字体（不崩、不空字，Log.w 可见）
- 预览一致性：手机端 loader 由 `GlassHudToolProvider` 注入（applicationContext），与眼镜端同目录同名约定

**主题切换转场**（眼镜端显示层）：新场景挂载时 250ms 全局淡入（硬切→柔和）；灭屏中 apply
直接全亮不浪费动画；hide 保持硬切（收起本应干脆）。

**眼镜端 parse 异步化**：`debugApply`（adb 直推）移单线程后台解析 + 世代计数 latest-wins
（防旧场景后到覆盖新场景）；生产路径 handleCtrl 本就在 binder 线程解析。2026-10-24 压测的
1328ms@769 expr 主线程卡顿由此消除。

### 属性表达式 expr:（时间维）

几何字段值可写 `"expr:算式"`，每帧求值覆盖静态几何（copy-on-draw，不改解析本体）：适用 `x/y/x2/y2/r/rx/ry/w/h/opacity/glow/size/start/sweep/stroke`，其余字段拒绝。`x/y/x2/y2` 的求值结果 = **相对区域中心的偏移**（与静态值同语义，运行时加回 zone 基准；2026-10-21 中心原点翻转后同步改）。`stroke`（2026-10-26）= 墨色档随帧求值（闪烁/信号渐变/故障抖亮），求值结果钳 [0,3] 四舍五入取整。

- 变量（env = [t, i, w, h, sw, sh, v]）：`t`(秒) `i`(元素序号) `w`/`h`(元素 zone 宽高) `sw`/`sh`(480/640)
  `v`(**2026-10-30** 本元素 bind 键数值化值——`HudBind.numeric` 现取，本地时钟键也能取到；无绑定/非数值 = 0。
  数据×时间混合表达：秒针 `sweep:"expr:v*6"`、数据随值呼吸 `opacity:"expr:0.3+0.7*v/100"`、
  分针 `sweep:"expr:v/60*360"`)
- 函数：`min(a,b)` `max(a,b)` `floor(x)` `abs(x)` `sin(x)` `cos(x)`（平滑波形：漂浮/波浪/心跳类运动；均走 `StrictMath` fdlibm 固定算法，跨设备逐位一致）`pow(a,b)`（幂：加速落体/抛物线/缓动；NaN/Inf 归 0）`r01(n)`（确定性伪随机 0–1，100ms 时间粒度，双端一致；驱动明暗/位置的逐元素错落）。`sin`/`cos`/`pow` 禁用 `Math` intrinsic 快路径（libm 差异破坏铁律）；`cos(x)` 与 `sin(x+1.5708)` 等价（测试锚点）
- 运算：`+ - * / %`、一元负号、括号；优先级 `* / %` 高于 `+ -`
- 永不抛：除零/模零/求值错误一律归 0；语法错误解析期拒绝
- 护栏：每条 ≤48 字符、每元素 ≤3 个 expr 属性、全场景 ≤48 个、数字字面量 ≤6 位、嵌套深度 ≤4
- 求值结果钳制：x/x2 ∈ [-50,530]、y/y2 ∈ [-50,690]、r/rx/ry/w/h ∈ [0,690]、opacity ∈ [0,1]、glow ∈ [0,12]、size ∈ [8,48]、start ∈ [-360,720]、sweep ∈ [0,360]、stroke ∈ [0,3]（四舍五入取整）
- 带 expr 的元素计入 hasAnim（眼镜端 ticker 常跑）；同一表达式同帧同输出，静态缩略图（t=0）与逐帧预览共用解析结果

### fall 位移动画（快捷维）

`{"type":"fall","speed":90}`：y 向匀速循环位移 `(t*speed)%zoneH`，出底回顶（数字雨/飘落类）。`speed` 钳 [10,300]，单位 px/s，默认 90。任一元素可用（text/ping 独立分支内同样生效），可与 spin 等组合。fall 与 `y: expr:(t*speed)%h` 语义等价（测试锚点），只是更短。

### marquee 跑马灯（2026-10-30 v2.3，评测缺口第 4 项）

`{"type":"marquee","speed":60}`：**仅 text**，水平循环滚动（公告/滚动通知/长标题）。`speed` =
滚动速度 px/s，钳 [10,300]，默认 60；默认右→左，`reverse:true` 左→右。忽略 `period`/`phase`
（循环周期由文本宽决定）；`delay`/`once` 可用（delay 期内文本停在首帧 = 头在窗口右缘）。

```json
{"type":"text","x":-220,"y":290,"size":18,"content":"这是一条很长的滚动公告，60 字符以内都装得下……","anim":{"type":"marquee","speed":40}}
```

- **裁剪窗口**：`[x, x+mw)`。text 新可选字段 `mw`（40–480 px，解析期钳制）；缺省 0 = 滚到
  **有效区域右缘**（`zoneCx + zoneW/2`，含 use 偏移——use 组内的 marquee 文本窗口随组平移）。
  窗口 y 范围 = 基线上方一个字号、下方半个字号。跑马灯必须裁剪：否则长文本叠画到其他元素上。
- **无缝循环**：循环距离 = 文本宽 + 窗口宽（渲染端 `measureText` 逐帧测量，本地字体自洽，
  预览 = 眼镜所见允许 1 字级字体差）。循环点处「尾恰滚出窗口左缘」与「头恰进入窗口右缘」
  是同一瞬间——几何上无缝，无空窗无重叠。默认方向文本头从窗口右缘滑入（dx=0）滚到尾出
  左缘（dx=cyc）；reverse 为其时间反演镜像。
- **互斥拒绝**（解析期）：`marquee` + `dir:"down"`（水平滚动与逐字符纵排冲突）、
  `marquee` + `\n` 多行（窗口单行）、`marquee` + `fall` 同元素（x 向滚动与 y 向循环并存时
  裁剪窗随 fall 平移出屏）。
- **兼容**：`bind as=text`（公告/歌词核心用例——注意替换后文本仍按 20 字符截断，超长滚动
  用 content）、`hollow`（空心字照滚）、`glow`/`color`/`opacity`。`align` 忽略（x 即窗口
  左缘与文本起始锚点）。
- **字符上限放宽**：带 marquee 的 text 单行 ≤ 60 字符（`MAX_MARQUEE_CHARS`，跑马灯的意义
  就是长文本滚动，窗口裁剪不受屏宽限制）；非 marquee 仍 ≤ 20。宏参数 `mw` 可参数化（P_SUBST_KEYS）。

### content 插值（字符串域 expr，2026-10-30 v2.4）

`expr:` 只管几何（数值域），**字符串域**用 text 的 `content` 内联占位符 `{expr:算式}`：
每帧求值后按固定规则格式化成文本，与字面量拼接成最终内容——实时 FPS/坐标读数、数据驱动的
标签文字等，不必再拆成多条 text。

```json
{"type":"text","x":-220,"y":-280,"size":14,"font":"mono","content":"FPS {expr:floor(t*10)%60}  X {expr:floor(sin(t)*20)+240}"}
```

- **解析期编译**：占位符在解析时拆成字面量段（n+1）与表达式段（n），`HudExpr.compile` 一次，
  渲染期每帧只做 eval + 拼接（零解析开销）；算式语法错误解析期即拒（错误原文回模型）。
- **求值环境**：与 `expr:` 属性完全一致（`t`/`i`/`w`/`h`/`sw`/`sh`/`v`），同帧同输出。
- **格式化规则（双端同源，`HudExpr.fmt`）**：整数原样、非整数保留 1 位小数；NaN/Inf → "0"。
  固定规则而非平台 `Float.toString`——后者在 1.0E-4 这类值上双端可能不一致。
- **护栏**：占位符 ≤4 段（`MAX_TPL_SEGMENTS`，再多分多条 text）；按**原文**计长 ≤40 字符
  （`MAX_TPL_CHARS`，算式源码另受 `expr` 的 48 字符约束）；单行（不支持 `\n`）；
  求值结果按 `MAX_TEXT_CHARS`(20) 截断（运行时长度解析期不可知，与 `bind.format` 同规则）。
- **互斥拒绝**：与 `bind as=text`（数据文本用 `bind.format` 的 `{v}` 占位）、`marquee`
  （文本宽每帧变化会让滚动抖动；滚动静态长文本用 content）同用即拒。可与 `font`/`hollow`/
  `dir:"down"`（逐字符纵排）/动画组合。
- **与 `bind.format` 不冲突**：插值占位符是 `{expr:` 前缀，`{v}` 是数据模板，语义与解析互不干扰
  （但同一 text 不同时开 `as=text` 与插值，见上）。

### 双端同源守护

表达式求值器（递归下降，手写，零 import）在双端各持一份逐字节副本：`HudDsl.kt` ↔ `HudOverlayController.kt` 的
`// ══EXPR-SYNC-BEGIN══` / `// ══EXPR-SYNC-END══` 标记区间。`checkProtocolSynced`（preBuild 钩子）逐字节比对，区间内只准用 kotlin stdlib / `java.lang.Math`（保证双端都可编译）。改求值器必须两端同改，或只改一处后整段复制。

**v2.1 几何原语**（2026-10-30）：`parsePts`/`validatePath`（解析）与 `buildPath`/`svgArcTo`/`polygon` pts 分支（渲染）
无标记守护、手动同源：`HudDsl.kt`+`HudRenderer.kt` ↔ `HudOverlayController.kt`，改一处必须同步另一处
（`svgArcTo` 为 W3C F.6.5 端点→圆心换算，两份逐行一致）。

**v2.2 线性渐变**（2026-10-30）：`grad` 解析/`gradInk`（解析）与 `gradShader`/drawEl 填充分支（渲染）
同上手动同源：`HudDsl.kt`+`HudRenderer.kt` ↔ `HudOverlayController.kt`，改一处必须同步另一处
（单测锁定解析契约：`HudGradDslTest`）。

**v2.3 marquee 跑马灯**（2026-10-30）：`hasAnimType`/text 分支 mw+互斥/parseAnims 校验（解析）与
text 分支 marquee 位移+clipRect（渲染）同上手动同源：`HudDsl.kt`+`HudRenderer.kt` ↔
`HudOverlayController.kt`，绘制段（measure/窗口/dx/tx/clip）逐行一致，改一处必须同步另一处
（单测锁定解析契约：`HudMarqueeDslTest`）。

**v2.4 字符串域 expr / font / 蒙版混合扩展**（2026-10-30）：`parseTpl`/hasTpl 校验/font 白名单
（解析）与 `evalTpl`/paint.typeface（渲染）、`mask round`/`blend add+multiply`（解析+渲染）同上
手动同源：`HudDsl.kt`+`HudRenderer.kt` ↔ `HudOverlayController.kt`。新增的 `HudExpr.fmt` 落在
**EXPR-SYNC 区间内**，逐字节门禁自动覆盖（区间内注释同样必须两端逐字一致）。
（单测锁定解析契约：`HudTplDslTest`）。

## v4 实验（2026-12-04，仅手机端——眼镜端未同步，勿下发）

> 探索期单端试错（路线见 `docs/hud-dsl-v4-gaps.md`）：下列能力只在 Lab 的
> `HudDsl.kt`/`HudRenderer.kt` 实现，供手机预览卡 + 模型自查帧条闭环使用。
> **含下列语法的场景下发眼镜会被 fail-closed 拒绝**（眼镜端解析器不认识），v4 定稿
> （M2 spec-first + conformance）后才双端同步。cheatsheet 不宣传、工具描述不提及，
> 由「探索 → 反馈 → 定稿」的流程决定去留。

### G1：group 组（v4-gap G1 探针证据：鸟/狼/海浪组运动全靠逐元素 expr 手拼）

```json
{"type":"group","x":80,"y":-120,"rot":15,"scale":1.2,"mirror":false,
 "anim":{"type":"spin","period":8},
 "window":[0,6],
 "children":[
   {"type":"polygon","x":0,"y":0,"pts":"0,-14 12,10 -12,10","stroke":2,"fillInk":1},
   {"type":"dot","x":18,"y":6,"r":2,"stroke":3}
 ]}
```

- `children`（1..16 个）：元素坐标**相对组定位点**（zone 中心 + x/y）；group 是展开期原语
  （自身不产生元素），子元素照常支持动画/expr/bind。
- 组级静态变换：`rot`（±360°）/`mirror`/`scale`（0.2..4）绕组定位点应用（canvas 变换）。
- 组级动画 `anim`（单对象或数组 ≤2）：白名单 **spin/orbit/scale/fade/pulse**——canvas 变换/
  整层透明度可对一组统一应用；`fall/marquee/dashFlow/glow` 是元素级语义（循环位移裁剪、
  描边流光对一组不成立），解析期定向拒绝。ease 仅 linear。
- 未知字段定向报错；**不支持嵌套 group**（组是最小编排单位；分层用宏打包）；rot/mirror
  不与外层 use 变换叠加。组不占宏深度预算（children 与 group 同深度展开，组内宏照常用）。
- 宏体里的 group 照常吃 `p.*` 参数替换（children 数组递归替换）。
- 组级 `window` 作为全体子元素的缺省时间窗（子元素自带 window 优先）。

### G2：时间窗 window + 循环次数 loop（v4-gap G2 探针证据：烟花只能开场放一次）

```json
{"type":"arc","x":0,"y":0,"r":60,"start":0,"sweep":90,"stroke":3,
 "window":[2.5,7],          ← 仅播放第 2.5~7 秒区间可见（秒，0 ≤ t0 < t1 ≤ 300）
 "anim":{"type":"spin","period":2,"loop":2}}   ← 播 2 个周期（4s）后冻结
```

- `window:[t0,t1]`（元素级或组级）：窗外整元素跳过；配合 delay/phase 即「时间轴编排」的
  最小实现（烟花第一响 [0,3]、第二响 [3,6]、落幅 [6,10]）。
- `anim.loop`：0 = 无限循环（缺省，历史行为不变）；N（1..60）= 播 N 个周期后冻结——
  `once:true` 的泛化（once 等价 loop:1，两者互斥解析期拒绝）。spin/orbit 冻结在整圈落位，
  pulse/fade 冻结回周期起点态。
- ⚠️ 含 window 的场景 `hasAnim` 为真（时间函数需要 ticker 驱动）。

### G3-lite：repeat 实例伪随机 p.r / p.r360（v4-gap G3 探针证据：星空烧掉 100% expr 预算）

```json
{"type":"repeat","mode":"grid","n":48,"x":-217,"y":-296,"cols":8,"dx":62,"dy":58,
 "body":[{"type":"dot","x":"p.x","y":"p.y","r":1.8,"glow":2,"opacity":0.9,
          "anim":{"type":"pulse","period":4,"amp":0.7,"phase":"p.r360"}}]}
```

- repeat 每轮注入 `p.r`(0..1) 与 `p.r360`(0..360) 两个**实例级确定性伪随机**值：
  按实例索引播种的 StrictMath sin-hash，同一份 JSON 在任何解析器展开出同一组数值
  （跨平台一致性是将来进 spec 的前提）。
- **展开期替换成具体数值**——不消耗 expr 预算。逐星相位（`"phase":"p.r360"`）、
  逐星亮度/大小抖动（`"r":"p.r"`、expr 内 `"p.r*3"` 子串替换）零成本可用。
- `p.r` 与 `p.r360` 用两路独立 salt，相互独立；数值精度 3 位小数。
- **不遮蔽外层同名宏参数**：use 显式传 `p.r` → 参数化覆盖（按需关闭随机）；
  不传 → 实例随机生效。既有「宏参数 p.r 当半径」的场景零破坏。
  `i/t/x/y/ang/col/row` 维持既有实例优先语义不变。
- 双路随机示例：`"r":"p.r"`（半径抖动）+ `"phase":"p.r360"`（相位抖动）互不相关。

### G4：fall.dir 任意向循环位移（v4-gap G4 探针证据：海浪无行波、鸟群无巡航）

```json
{"type":"path","x":0,"y":150,
 "d":"M-800,0 Q-700,-14 -600,0 Q-500,-14 -400,0 ...",
 "anim":{"type":"fall","dir":0,"speed":40}}      ← 波形整体向右平移循环（海浪行波）
```

- `fall` 新增 `dir`（屏幕数学角度，仅 fall 消费）：0=向右、**90=向下（缺省=历史行为逐位
  不变）**、180=向左、270=向上，解析期钳 [0,360]。匀速前进、越过回绕距离后跳回起点。
- 回绕距离：dir=90/270（垂直）=zoneH（历史不变）；其余方向=zone 对角线（保证元素完全
  穿出屏幕后才回绕，避免中途瞬移）。做无缝行波时波形须以回绕距离为周期（如上例 200px
  波峰间距 × 对角线取整）。
- 鸟群巡航=dir:0 或 45 + 组/repeat 错峰；气泡上浮=dir:270；斜向飘雪=dir:30。
- 与 fall 的全部既有护栏原样生效：marquee 互斥、arcR 拒绝、ease 拒绝（流动动画）、
  speed 钳 [10,300]、group.anim 白名单不含 fall。非 fall 动画写了 dir 不读（解析宽容）。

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
