# Lab 宿主运行须知（开发前必读）

本文是 RokidLab 自托管 AIUI 宿主的硬性约束；与官方 SKILL.md 冲突时以本文为准。官方参考文件缺失的细节按本文件推理，禁止编造。

## 0. 开发必读顺序

1. 本须知全文已在 load_skill 返回中，优先级最高。
2. 写代码前用 load_skill_section(name="aiui-dev", section=…) 读官方章节，不要凭印象写 SFC：写 .ink 读 framework.md 的 SFC 章节，按键/生命周期查 events.md，组件查 components.md，样式查 wxss.md，API 先查 apis.md 索引再进对应域（wx.* → apis-wx.md），交付前过一遍 checklist.md。
3. 快照基于官方 main（2026-12-04，ink v0.21.1，双端共用 assets/ink）。可用：`<streamdown>`/`<table>`/`<video>` 流式渲染、自定义组件、OPFS、流式 fetch、Web Audio、Widgets、Agent Workers（app.json 用 `agentWorkers`，**`workers` 已废弃**）、TS 入口（`.ts`/`.js` 二选一）、`navigator.maps`（§9.01）。⚠️ 用 0.16+ API 在老固件眼镜可能渲染不出，拿不准用基础档（0.14）。⚠️ 官方**超前**于本 runtime：`navigator.geolocation` 未配置（见 §9.01）；`geolocation.reverseGeocode` 未接，坐标反查走工具口。API 存疑以本文为准。
4. ⚠️ **同步覆盖边界（改技能前必读）**：官方文件（SKILL.md / checklist.md / framework / components / wxss / design-system-green / apis*）会被官方同步**整文件覆盖**（SkillFetcher.OFFICIAL_AIUI_DEV_FILES），**Lab 特有规则只准写在本文**（LOCAL_COMPANION_SKILL_FILES 管辖、同步天然保留，冲突以本文为准）——需要改官方行为时写在本文并声明覆盖，**禁止直接改官方文件**（改了会在下次同步时静默丢失）。由此派生两条无条件规则，不依赖官方文件是否提及：
   - 用户明确说"彩色/全彩/带颜色" ⇒ 直接按 §2.4 走（页面写全彩 + open_aiui_app(target=phone,color=true)，两步缺一不可）；
   - 彩色项目交付自检 ⇒ §8 的彩色项。

## 1. 运行链路与规模上限

1. save_code_file 写项目文件（app.json + pages/index/index.ink，可加页；新页面必须登记进 app.json 的 pages 路由）。
2. open_aiui_app 打开（target=phone 在手机上演示，target=glasses 送到眼镜）；stop_aiui_app 关闭；list_my_aiui_apps 查历史。
   - **手机上先看不用装**：刚写完的项目直接 open_aiui_app(target=phone, appName=项目名) 就会就地打包并浮出演示卡片 —— 改一版看一眼只要几秒，确认满意了再 install_aiui_project 送到眼镜。
   - install_aiui_project 只负责打包推送到眼镜（只推不自动开）。
3. **改已有项目**先 read_code_file 读回真源码（只传 project 返回清单，带 file 读全文），只改受影响处后同名覆盖写回再重装。禁止凭印象整页重编。
   - **源码只有一份，在 Lab 共享盘**（2026-12-19 起）：容器内 `/mnt/lab/aiui_projects/<项目>/`（宿主＝下载/Lab/aiui_projects，用户在文件管理器改的就是这份）。文件工具（save_code_file/read_code_file/edit_text_file）与 run_shell 直改的是同一份；改完仍须 install_aiui_project 重新打包才送到眼镜。
4. **多页面项目**：结构固定 `app.json` + `pages/<页面名>/<页面名>.ink`；app.json 的 `pages` 数组列全页面路径、第一个是首页，**增删页面/改页面名后必须同步 pages 数组**（否则眼镜渲染层找不到入口报错）。⚠️ **不要写页面跳转调用**：`Lab.callTool('open_aiui_page', ...)` 这个工具**不存在**（调了必报 unknown tool）——Lab 工具面没有页面跳转工具；需要多视图时用**单页内状态切换**（同一 .ink 里用变量控制显示哪块），不要依赖 `window.location` 或编造跳转工具名。生成顺序：先写 app.json 填满 pages，再逐页写 .ink，最后 install_aiui_project 打包。

### 单次输出硬上限（★大文件出错根因）

- 一次 save_code_file **只写一个文件**，content ≤ 8000 字符（≈300 行）。写不下就**拆页面**分多次写，一次一个、写完再写下个。
- **截断信号**：save_code_file 报「参数不是合法 JSON」＝被 max_tokens 截断 → 拆更小的文件或页面，**不要原样重试**。

## 2. 图形界面与配色约束（游戏/棋盘/列表必读）★

### 2.1 单色绿光波导：只有绿通道亮度可见（最高频翻车点）★仅单色绿屏适用
- ⚠️ **本节只适用于默认的单色绿屏项目**；用户明确要彩色时**跳过本节**，走 §2.4 全彩路径，不要拿绿色阶梯去写「彩色」项目。
- 眼镜屏是**单色绿通道**（官方 design-system-green.md：基色 `#40ff5e`，background `#000000`）。**亮度即信息**：红/蓝/洋红/橙紫几乎不可见；深蓝灰（`#0d1117`/`#161d2b`/`#2b3446`）≈ 黑 ≈ 不可见。
- ⇒ 别用「深底 + 亮字 + 彩色块」的常规暗色主题分区。用**绿通道亮度分层**：结构线 24–48%、正文 72%、数值/选中 100%（`#40ff5e`）、背景 `#000000`。
- 实测事故（2048）：背景 `#0d1117` + 瓦片 `#2b3446`，眼镜上只剩数字可见，整个棋盘消失。

### 2.2 视口：宽 480，高按 ≤400 设计
- 两宿主实测不一致：自托管 AiuiLinkActivity 报 480x640；AssistServer 宿主 `wx.getWindowInfo()` 返回 **480×400**。
- ⇒ 宽固定 **480**、高按 **≤400** 设计（两宿主都放得下）；别照搬手机端 750/640。

### 2.3 网格/棋盘/列表用 `<view>`+`<text>`，不要用 `<canvas>` 画界面
- **界面一律 DOM 布局**，不要用 `<canvas>`：尺寸不合会被裁、文字要自己算坐标、单色屏下彩色全退化成亮度。（canvas **能画**且会上屏，真要用必须把尺寸写成 `width`/`height` **属性**，缺省仅 300×150。）
- ⇒ 棋盘/网格/列表：
  - `.board { display: grid; grid-template-columns: 72px 72px 72px 72px; grid-template-rows: 72px 72px 72px 72px; gap: 6px; }`，16 个 `<view>` 作**直接子节点**（顺序即行列，不要嵌套 4 个 row）。
  - 每格：`<view class="{{ c00 }}"><text class="num">{{ v00 }}</text></view>`；`data` 里为每格声明 `cNN`（class 串）与 `vNN`（文字）两字段，onLoad 里先初始化。
  - 配色靠 class，用官方透明度阶梯（**仅单色绿屏**；彩色项目改用 §2.4 的全彩 token）：空 `rgba(64,255,94,.06)` → `.24` → `.48` → `.72` → 最大 `#40ff5e`（如 2048 瓦片）；一格一个 class，**不要用 style 内联绑定**。
  - 刷新：全部格子一次 `setData`（32 个字段无压力）；状态变化既可按键驱动，也可 `setInterval` 帧循环 + 异步 `setData` 自动刷新（ink 0.18 真机复测已证实，见 §9.0）；**页面工具调用仍须回调式**。

### 2.4 彩色显示（yodaos-sprite-full）★仅手机预览可用
- 眼镜屏是**单色绿光波导**，物理上没有彩色通道，**永远不支持彩色**；彩色只对手机预览有意义。
- **默认绝不写 app.json 的 theme 字段**（打包时也会强制剥离，保眼镜安全）。
- **只有用户明确说出"彩色/全彩/带颜色"时**才做彩色版：
  1. 页面按全彩配色写（深底亮字、彩色 token 都可以，不再受 §2.1 绿通道约束）；
  2. 打开用 open_aiui_app(**target=phone, color=true**)——打包自动注入 `"theme":"yodaos-sprite-full"`，只进手机包。
- ⚠️ **两步缺一不可**：`color=true` 只改包级 theme 字段，**救不了已经写绿的页面 CSS**。生成/修改阶段就要把每个页面的颜色写成全彩；对已按 §2.1 写过的绿色项目做彩色版，必须逐页重写配色后再开，只补 `color=true` 是无效的。
- 全彩配色参考（手机预览，深色底；色彩只起语义/分区作用，状态仍需文字或图标冗余）：
  - 背景 `#0d1220`，卡片/分区面 `#1a2233`，边框 `#2b3a55`；
  - 正文 `#e8eef7`，次要文字 `#9fb0c7`；
  - 语义色：成功/主色 `#34d17b`、警示 `#f5a623`、危险 `#ef5350`、信息 `#4da3ff`、强调 `#b57bff`；
  - 选中/高亮＝主色底 + 深色字（`#0d1220`），**不要再沿用 `rgba(64,255,94,…)` 绿色阶梯**。
- 同一个项目推眼镜时颜色会退化为绿通道亮度、效果不可控（深蓝灰≈黑）。要上眼镜必须按 §2.1 绿色规范重写配色，并提醒用户彩色版上眼镜会走样。

## 3. 渲染宿主差异（自托管 AiuiLinkActivity）

- 本宿主只渲染全屏页（会话卡不可用）。
- 输入唯一可靠通道 = Page 级 onKeyDown/onKeyUp；bindfocus/触摸/悬停/拖拽不可靠。
- 官方环境有默认行为（Backspace 返回、↑↓ 滚动、Enter 激活），自托管没有、页面全包；键处理首行 `event.preventDefault()`。
- 文字是第一反馈通道；任何按键后必须 setData 刷新文字/高亮/计分。
- 传感器（2026-10-09 起两端宿主都可用）：页面用 W3C Generic Sensor API（`new Gyroscope()` / `new AbsoluteOrientationSensor()` / Accelerometer / Magnetometer），眼镜端数据源是眼镜本地 IMU，**手机预览（AiuiWebHost）自动改用手机的 IMU**（旋转向量带磁力计融合，比眼镜 6 轴更稳）——同一份页面代码两端都跑，无需区分。
  ⚠️ 上面这句「**无需区分**」**只对宿主侧能力成立**（传感器 / 画布 / 按键 / 音频这一层）；
  **工具口不是** —— 工具永远在手机执行，而「作用于哪端」要另判，见 §9 的端归属表。


## 4. 按键输入契约（⚠️ 全部宿主统一：手机全屏预览 = 眼镜手柄，同一套）

**唯一正确写法**（两种宿主都这样收）：

```js
// Page 对象上定义 onKeyDown（不是 onKey，不是 @keydown，不是 window 事件）
onKeyDown(e) {
  e.preventDefault();
  switch (e.code) {            // 读 e.code 字符串，不是 e.keyCode / e.which 数字
    case 'ArrowUp':   this.move(0, -1); break;
    case 'ArrowDown': this.move(0, 1); break;
    case 'ArrowLeft': this.move(-1, 0); break;
    case 'ArrowRight': this.move(1, 0); break;
    case 'Enter': case 'KeyZ': this.confirm(); break;
    case 'Backspace': case 'Escape': this.exit(); break;
  }
},
```

🚫 **禁止的反面写法**（引擎不派发这些事件，写了页面永远收不到按键）：
- `onKey(e)` / `onkeydown` / `@keydown` / `window.addEventListener('keydown', …)` —— 本引擎只认 Page 级 `onKeyDown`/`onKeyUp`；
- 读 `e.keyCode` / `e.which` / `e.key` 数字键码（19/20/21/22…）—— 契约是 **`e.code` 字符串**（`'ArrowUp'`、`'Enter'`、`'KeyZ'`…），`keyCode` 恒为 0/undefined。

键值映射：↑↓←→→`ArrowUp/Down/Left/Right`；Select/Start→`Enter`；A/B/C→`KeyZ/KeyX/KeyC`；X/Y/Z→`KeyA/KeyS/KeyD`；L/R→`KeyQ/KeyW`；眼镜 BACK/Esc→`Backspace`/`Escape`；镜腿物理键→`GlobalHook`。

### 4.1 眼镜实机按键契约（2026-12-07 抓 `AiuiLink` 日志核对，别凭猜测写）

| 手势 | 实际派发顺序 | 语义 |
|---|---|---|
| 轻触一次 | `GlobalHook`（有时同义发 `Enter`） | 确认 / 进入 |
| 轻触两次 | `GlobalHook` ×2 → 约 300ms 后补一个 `Backspace` | 返回上一层 |
| 触摸条滑动 | **先 `GlobalHook`**，+85~130ms 后接 `ArrowUp/Down/Left/Right` | 选择 / 滚动 |

1. **`GlobalHook` = 手指接触触摸条，不等于点击**：滑动开头也会发一个。把它无条件当确认，就会出现「滑一下反而进了详情」。**正解：收到 `Arrow*` 时立刻撤销尚未执行的单击**（`clearTimeout` 单击定时器 + 清掉双击基准时间）。
2. **`Backspace` 只出现在双击末尾**，不是每次操作的附赠键。它是「返回」主信号，无条件吞掉＝双击返回永久失效（已踩）。
3. **`GlobalHook` 才是触控确认源**；只认 `Enter` 在真机上「按了没反应」（手机预览走 Enter，别只信手机）。
4. 双击会连发 `GlobalHook`×2 ⇒ 确认必须带 **300~400ms 时间窗**：窗内第二次＝双击（返回），否则延时执行单击；双击处理过之后 700ms 内的 `Backspace` 要忽略，否则连退两层。

```js
onKeyUp(e) {
  e.preventDefault && e.preventDefault();
  var k = e.code;
  if (k === 'Backspace') {                     // 双击收尾 / 系统返回
    if (Date.now() - (this._lastDoubleAt || 0) > 700) this.backOrExit();
    return true;
  }
  if (k === 'GlobalHook' || k === 'Enter' || k === 'KeyZ') this.confirmWithWindow();
  return true;
},
onKeyDown(e) {                                 // 滑动 → 撤销待执行的单击
  if (/^Arrow/.test(e.code || '')) { clearTimeout(this._singleTimer); this.lastClickAt = 0; }
},
```

> 宿主 `AiuiLinkActivity` 另有逃生逻辑：**1.5s 内两次 `KEYCODE_BACK` 直接 `finish()`**（在注入页面之前判定，页面拦不住）。真机上莫名退回桌面先怀疑这里。

## 5. 手柄语义标准

- 十字=导航/移动；Enter：菜单=确认、游戏=暂停。
- KeyZ(主确认)最顺手、KeyX(取消)次之、KeyC(道具)第三；KeyA/S/D 扩展位；KeyQ/W 肩键=翻页。
- 每页都能退出：保留「退出/返回」项，首页处理 Backspace。
- 需输入文字时做「字母宫格」（方向+Enter 选中）；眼镜没有输入法。
- 操作项 ≤ 10、层级 ≤ 2；长按=重复（keydown 置位 + keyup 复位）。

## 6. 页面硬性规范（保存前自检，缺一块会被拒收）

1. `<script def>` 页面级 JSON 配置（navigationBarTitleText）。
2. `<script setup>` 唯一逻辑区，export default 页面对象（data/onLoad/onShow/方法/setData）；**方法平铺顶层，禁 `methods:{}`**（ink 不认，this.xxx() 抛 TypeError 整页占位）。**禁 `onReady`**（不派发）。禁裸 `<script>`。
2b. **落盘拒收（save_code_file）：①`this.xxx()` 调用的方法都须顶层定义**（漏 enter/back 抛 TypeError、单击没反应）；②**禁 `new Date()`**（wasm 时钟假，真实时间走 `get_current_time` 解析回执；间隔用 `Date.now()`）
3. `<page>` 根标签，禁止 `<template>`。
4. `<style>` class 样式。
5. 用到的每键在 onKeyDown/onKeyUp 都处理；每键动作即时反馈（setData 刷新文字）。
6. **按键 API 自检**：页面里不得出现 `onKey(`、`e.keyCode`、`e.which`、`addEventListener('keydown'` 任何一处；只允许 `onKeyDown`/`onKeyUp` + `e.code`（见 §4）。

## 7. 视觉与防鬼影

### 7.0 `<page>` 根元素**必须**显式定尺寸 + 纯黑底（与官方对齐的硬约束）

**每个页面的 `<style>` 里第一条规则必须是 `page`，且必须同时写 `width` / `height` / `background-color: #000000FF`。**

为什么：
- `<page>` 是 ink 的根元素，**不写样式就继承引擎内置默认值**。实测引擎日志会打出
  `App Show color: white; padding: 0 3px; background: green` —— 即默认带白色文字 + 绿色背景 + 左右 3px 内边距。
  这层默认背景会跟着页面尺寸走，落在 canvas 位图边缘。
- **官方每个页面都写了这条规则**，一个不落（反编译 `builtin.rokid.ride.aix` 实测）：
  ```css
  page, .scr { width: 450px; height: 206px; background-color: #000000FF; }
  page        { overflow: hidden; position: relative; }
  ```
  官方 `page` 宽 **450px < 视口**，左右各留 15px 黑边⇒ 最外圈天然落在纯黑区。

正确写法（把 450/206 换成你自己的尺寸，但 `page` 必须显式写、且宽度留边）：
```css
page { width: 450px; height: 360px; background-color: #000000FF; overflow: hidden; position: relative; }
.screen { display: flex; align-items: center; justify-content: center; width: 450px; height: 360px; background-color: #000000; box-sizing: border-box; }
```
- 尺寸建议：内容区用 **≤ 470px 宽**（视口 480，留 ≥5px 边距），高度按内容自定。
- 与 §2.4 彩色版**不冲突**：`page` 是根容器、必须纯黑不透明，页面内部的卡片/分区仍可用 §2.4 的彩色 token 自由配色。
- 这条规则同时解决手机端预览与眼镜端表现不一致的问题（两端共用同一份 ink 源码）。

> 历史归因纠错：亮线根因是宿主窗口没铺满屏（已用 `FLAG_FULLSCREEN` 修），不是缺 `page` 样式；本规则仍须遵守以对齐官方。⚠️ 必须显式写 `width`/`height`，别写 `height:100%`（眼镜屏 480x640，与官方 `fillxwrap` 不符）。

## 7.1 配色
- 背景用 `#000000`（透明底）：光波导对大面积高亮内容会产生光学鬼影（右上角倒置虚影），低亮度页面可显著抑制；**不要大面积铺 24% 以上的绿色填充**（泛光并遮蔽内容，官方 luminance rules 明令禁止）。
- 避免纯白全屏闪烁与超大纯白字体；正文用 72% 绿。

## 8. 交付纪律

- **禁止用 HTML 冒充 AIUI 应用**：眼镜引擎解析不了 HTML，交出去就是黑屏——页面必须写 .ink SFC 四块结构（`<script def>` + `<script setup>` + `<page>` + `<style>`，硬性规范见 §6）。
- **写完必须 open_aiui_app(target="phone") 就地演示自检**：页面真的渲染出来（非黑屏/空白/JS 报错）才算交付，眼镜版另说「要装到眼镜上吗」。单 `.ink` 建议 ≤150 行，游戏/复杂页面把逻辑拆成多文件分多次写（§1 单次输出硬上限）；音频提前调度用 `AudioContext.start(time)`，打击音效/倒计时滴答才用 Web Audio 合成。
- **任务中途失败/用户叫停时删残缺**：用 delete_file 删掉已落盘的残缺文件（整个项目：project 传项目名、path 留空），不许留只有 app.json 没有页面的半个项目。
- 只通过 save_code_file 落盘；回复 ≤ 3 句、纯文本、无代码围栏、无源码转述。
- 用户只说「做个支持手柄的 XX」时直接套官方模板/设计规范产出，不必再询问。
- 彩色项目交付自检（官方 checklist 不含此项，随同步会丢，故钉在本文）：**每页 CSS 已按 §2.4 全彩 token 重写** + open_aiui_app(target=phone,color=true) 两步都做了才算完成；对旧绿色项目做彩色版必须逐页重写配色，**只补 color=true 不算合格**。

## 9. 调用端侧工具（Lab 工具口）

页面可调用端侧绝大部分工具（音乐/天气/搜索/提醒/设备信息等），这是页面与外部世界交互的唯一通道——不要在页面里 fetch 外网。

### 9.00 ★ 端能力归属：**四类，不是"手机端/眼镜端"两类**（2026-10-09 补，2026-11-12 补第 ④ 类）

⚠️ **页面只有这一个调用口，没有第二种通道**。所谓"双端调用"**不是两条通道**，而是**同一个调用口 + 不同工具组合**。四类要分清：

| 类别 | 例子 | **实际跑在哪** |
| --- | --- | --- |
| ① **宿主侧能力** | IMU 传感器、画布、按键/触摸、音频播放 | **跟着页面所在的宿主走**：眼镜页用眼镜 IMU；手机预览用手机 IMU |
| ② **普通工具**（`Lab.callTool` 的绝大多数） | 位置/天气/音乐/文件/搜索/提醒/知识库… | **永远在手机执行** |
| ③ **眼镜专属工具**（下表 20 个） | 眼镜状态/应用/文件/相机/麦克风/头姿/歌词/投屏 | 执行体仍在**手机**，**动作代理到眼镜**；眼镜离线即失败（`stop_aiui_app` 除外，见下） |
| ④ **手机 IMU 下行流**（`control_phone_motion`，见 §9.03） | 手机加速度 / 陀螺 / 四元数数值帧 | 采样在**手机**，经 hostMessage 推给页面所在宿主 —— **眼镜页也能拿手机数据** |

**三条推论（务必记住）**：
1. **页面里不存在"调用眼镜端能力"这种调用方式** ——"双端"只是工具选择不同。
2. ⚠️ **眼镜页面调 `get_location`，拿到的也是手机的 GPS**（没有"眼镜侧定位工具"）。
   所以**不要**写「手机预览读手机 GPS、推到眼镜后读眼镜定位」这类话 —— 两端拿的都是手机的位置。
3. ⚠️ **④ 是①的唯一例外**：`sensorStart` 永远读页面所在宿主的传感器，想要「眼镜看画面 + 手机当输入」只能用 ④ 订阅（§9.03）。别把这两类写混。

**③ 眼镜专属工具全清单（20 个，页面同样可调）**：
- 眼镜状态/应用/文件（7）：`get_glasses_status`、`list_glasses_apps`、`launch_glasses_app`、`manage_glasses_app`、`list_glasses_files`、`read_glasses_file`、`download_glasses_file`
- 眼镜 AIUI 应用（4）：`install_aiui_project`、`list_my_aiui_apps`、`pull_official_aiui`、`stop_aiui_app`
- 头部姿态（4）：`get_head_pose`、`get_motion_history`、`set_motion_rule`、`remove_motion_rule`
- 眼镜麦克风（1）：`listen_ambient`　· 眼镜摄像头（1）：`look_at_view`
- 眼镜歌词/TTS（2）：`show_lyrics`、`stop_tts`
- 眼镜投屏（1）：`screen_mirror_glasses`（action=start/stop/status，把**眼镜画面投到手机**；
  ⚠️ 与 `screen_mirror` **方向相反**——那个是把**手机**画面投到眼镜）
- ⚠️ `stop_aiui_app` 是表中唯一 `requiresGlasses=false` 的：它关的是**手机侧发起的 AIUI 演示会话**，
  眼镜离线时 `target=phone` 仍可用（手机预览宿主同样要能关）——所以代码里 `GLASSES_REQUIRED_TOOLS`
  是 19 个，本表按"语义归属眼镜"列 20 个。两者都不是 bug，别互相"对账"改来改去。

⇒ **想让页面用眼镜的相机/麦克风/头姿，就调上面这些工具**（很多页面压根没想到它们可用）。
⚠️ 判"能不能用"看 `Lab.listTools()` 的**实时清单**，不要按"我在哪端"来分支 —— 双端差异不该渗进每个页面。

### 9.01 ⚠️ 页面取位置：**`navigator.geolocation` 在本宿主上必失败**（2026-10-09 补）

- **不要写 `navigator.geolocation`**（`getCurrentPosition` / `watchPosition`）。
  自托管宿主**没有实现**这个宿主能力：`ink/host.js` 的 `buildHostCapabilities()` 只挂了 4 个传感器钩子，
  两端 JS 桥也只有 `callTool` / `sensorStart` / `sensorStop` / `log`。
  调用会抛 `Host capability geolocation.getCurrentPosition is not configured on Web host`，
  回落成错误码 2，页面文案就成了"暂时拿不到位置" —— 而**位置其实是拿得到的**。
- ✅ **唯一正确写法**：走工具口 —— `globalThis.Lab.callTool('get_location', {}, cb)`。
- ✅ **拿到结果必须解析进主数据字段**：`get_location` 返回的是**一句人话**
  （`当前位置：地址（纬度 x，经度 y，精度 ±n 米，来源 gps）`），要把它落进页面真正显示的字段；
  ⚠️ **只 setData 到一个底部提示行 = 用户仍看到"拿不到位置"**（踩过：主界面数值全由 applyFix 填，
  回退只写了 note，结果 GPS 早在手里而屏幕上仍是空的）。
- ⚠️ **"实时"的限制不在定时器**：ink 0.18 上 `setInterval` 与异步 `setData` 均可用（见 §9.0），
  用定时器刷新界面是成立的；但**页面工具调用限 30 次/分钟**，靠定时器反复调 `get_location`
  会很快耗尽额度 ⇒ 高频刷新用本地时钟/上次结果推进，工具调用按需触发，别拿定时器当轮询器。
- ✅ **导航（ink 0.21.1 起）**：`navigator.maps` 已接（`hostCapabilities.maps` → 手机 `open_navigation`）。先 `await navigator.maps.getCapabilities()`，`supported=true` 时 `await navigator.maps.navigate({destination, travelMode})`；destination 用 `{type:'address',address:'杭州东站'}`（amap POI 无数据源，别用）。真机会**拉起手机地图 App**，不是眼镜内导航；`session.end()` 只翻本地会话状态，无法退出手机地图。`reroute` 失败保留原路线。失败时 `error.reason` 为 `service-unavailable`（手机无地图 App / 桥不可用），此时降级到 `Lab.callTool('open_navigation', {destination})`。反向地理（`geolocation.reverseGeocode`）未接。
- 📌 `navigator.geolocation` 仍**未配置**（与 maps 不同），取位置继续走工具口；官方 `apis.md` 指向 `./geo/geolocation.md` 的旧链已随本次同步改写为 `./apis-geo-geolocation.md`。

### 9.01b 命名模板片段（ink 0.21 新增，流式加载可用）
- `openSource`/`startSourceStream` 的输入都是 Source：初始化之后可跟 `<template for="name">…</template>` 局部更新，**同一 `appId`**、每个完整更新到达即提交。手机端 `sourceStream` 分片通道已就绪，工具口不变。
- 片段里不能含脚本/样式/远程 include；可复用已有页面的绑定与组件。片段失败不回滚已提交更新——写之前确认标记名唯一。

### 9.02 工具清单与开放边界

**不开放的只有 8 个**：`open_aiui_app`（页面打开自己＝自指递归）、`list_sessions` / `read_session` / `session_trace`（会读到用户的全部会话与完整事件流，页面是第三方制品不该能批量枚举导出）、`research_subtask`（只读子代理）/ `execute_subtask`（**write 型子代理**，能写本机状态——比 research_subtask 更危险，2026-10-02 加入）、`dispatch_role_task` / `dispatch_write_role_task`（多角色派活：一次调用会再发起若干次模型调用，页面侧看不到过程也无法取消）。调它们只会收到明确的拒绝文案，**别把它当成工具名写错**（以 `list_tools` 实时清单为准）。
⚠️ `shell` 域与 `screen` 域是**带闸门开放**（2026-10-01 起）：能调用，但**每一次都会先向用户弹确认**，用户同意才执行、问不到用户（眼镜/手机都无确认通道）直接拒。页面里调用它们**不会**立刻执行——回调会等到用户点头或超时拒绝；⚠️ 超时可能较长（等用户确认），不要在页面里连续重试刷确认框。
　· **`shell` 域全部 16 个**：`run_shell`、`install_packages`、`restore_container`、`snapshot_container`、`save_script`、`list_scripts`、`run_script`、`delete_script`、`start_web_preview`、`stop_web_preview`、`list_runs`、`read_run_output`、`write_run_input`、`stop_run`、`ffmpeg_convert`、`ffmpeg_probe`
　　（2026-10-23 审计修：曾写"14 个"漏了 `ffmpeg_convert`/`ffmpeg_probe`。⚠️ 数字会随新增工具继续漂，**判据以 `list_tools` 实时清单为准**，本文数字只是快照。）
　· **`screen` 域全部 5 个**：`read_screen`、`tap_screen`、`swipe_screen`、`press_key`、`type_text`
　　（按域表述而非逐个点名，是为了以后新增工具时不会再漂——逐个列举的那一版已经漏过6 个。）
　　⚠️ `delete_knowledge_doc`、`manage_glasses_app` 是**确认闸门 BLOCK 级**工具：它们出现在清单里，但页面路径必然被拒（不可恢复的操作只对对话中本人在场开放）。不确定现在能调什么，调 `list_tools` 拿一份实时清单。

### 9.03 页面订阅手机 IMU 数值帧（2026-11-12 新增，§9.00 第 ④ 类）

想让**眼镜上的页面**用手机 IMU（走路、摇一摇、静止判定），`sensorStart` 不行——它读的是页面所在宿主的传感器。唯一正确写法是订阅 `control_phone_motion`，数据以 `onMessage` 推送。工具是回调式，**禁止 `await` / `.then`**（见 §9.0）。

```js
// onLoad：订阅（owner 自己定，start/stop 必须用同一个）；实时波形把 rateHz 改 20
globalThis.Lab.callTool('control_phone_motion', {action:'start', rateHz:5, owner:'game'}, function (r, e) { if (e) this.setData({note:String(e)}); });
// onMessage：先转工具结果，再收数值帧
onMessage(e) {
  var m = (e && e.data) ? e.data : e;
  if (typeof m === 'string') { try { m = JSON.parse(m); } catch (err) { return; } }
  if (globalThis.Lab && globalThis.Lab.onHostMessage(e)) return;
  if (m && m.type === 'phoneMotion') this.onFrames(m.frames, m.caps);
}
// onHide：必须退订
globalThis.Lab.callTool('control_phone_motion', {action:'stop', owner:'game'}, function () {});
```

帧字段：`{t:墙钟ms, ax,ay,az, hasGyro, gx,gy,gz?, hasRotation, qw,qx,qy,qz?}`；包里的 `caps` 逐项报有无传感器，**缺的字段不要当 0 读数用**。`rateHz` 支持 1~20：默认 5Hz ⇒ 每 200ms 一包（`rateHz=1` 时每秒一包），要实时波形 / 快速手势就用 20Hz（约 50ms 一包）；每包 1 帧最新值抽样、不是完整波形。租约 60 秒，忘记退订会自动停；长时间使用要周期性 `action:'start'` 续租。

⚠️ 戴眼镜时手机多在口袋里息屏：宿主已给该订阅开息屏豁免，但仍依赖手机保活 / 电池白名单放行。收不到帧时先调 `action:'status'` 看「收到帧 / 发出包 / 丢弃包」计数，**别编造动作判定**。走路步频、摇一摇、静止的可复用算法见 `apis-phone-motion.md`（用 `load_skill_section` 读）。

### 9.04 眼镜 IMU 数值帧流：`control_head_motion`（2026-11-27）

眼镜 IMU 有两条路，按页面**跑在哪个宿主**选：

| 页面宿主 | 推荐做法 | 说明 |
|---|---|---|
| 眼镜（AiuiLinkActivity） | `new Accelerometer() / Gyroscope() / AbsoluteOrientationSensor()` | 宿主传感器，延迟最低（约 20Hz），不需要工具 |
| 手机（手机预览 / 手机侧页面） | `control_head_motion` | 跨宿主拿眼镜 IMU，走 CXR 帧流 |

```js
// onLoad：订阅（owner 自定，start/stop 必须一致）
globalThis.Lab.callTool('control_head_motion', {action:'start', rateHz:20, owner:'dualimu'}, function (r, e) { if (e) this.setData({note:String(e)}); });
onMessage(e) {
  var m = (e && e.data) ? e.data : e;
  if (typeof m === 'string') { try { m = JSON.parse(m); } catch (err) { return; } }
  if (globalThis.Lab && globalThis.Lab.onHostMessage(e)) return;
  if (m && m.type === 'headMotion') this.onFrames(m.frames);
}
// onHide：必须退订
globalThis.Lab.callTool('control_head_motion', {action:'stop', owner:'dualimu'}, function () {});
```

帧字段与 `phoneMotion` 完全同形：`{t, ax,ay,az, hasGyro, gx,gy,gz, hasRotation, qw,qx,qy,qz}`（四元数 `qw,qx,qy,qz` 可直接用 `apis-device` 里的欧拉角公式）。一包可能带 1~4 帧；默认 10Hz，最高 20Hz。**上游是眼镜端 HeadImuService：亮屏 20Hz / 息屏 5Hz 批量上行**，页面侧不可能超过上游。租约 60 秒；`stop` 后上游流按头动规则 / 摇头息屏状态决定是否保留，不会被误关。收不到帧先 `action:'status'` 看计数与眼镜在线状态，**不要编造姿态数值**。

⚠️ 页面跑在眼镜上时优先用传感器：同时再用 `control_head_motion` 等于把同一份数据画两遍，白占 CXR 带宽。

### 9.0 ⚠️ 宿主差异：定时器与工具调用（2026-11-07 ink 0.18 真机复测修正）
**官方宿主（assistserver / AiuiInkRenderEngine）定时器完全可用**：官方《闪电战机》实机以 `setInterval` 驱动弹幕主循环、数十处 `setTimeout`（aix 实包解析验证）。**Canvas 2D（`getContext('2d')`）+ `setInterval` 帧循环就是官方实时游戏的标准范式**（见 §9.0.1）。

**Lab 自托管宿主（AiuiLinkActivity，内置 ink 0.18.0）**：2026-11-07 推 `ink-loop-probe.aix` 三态探针真机复测——
- ✅ `setInterval` 回调**确实执行**，且回调里的**异步 `setData` 会触发重绘**：屏幕上 `LIVE`/`MS` 静置自涨，不需要按键；`setTimeout` 亦生效（按 Enter 重新 arm 后 WAIT→FIRED）；`Gyroscope.reading` 转动有值、静止归零。
- ✅ 帧循环可用：`setInterval(tick, 33)` + `canvas` 逐帧重绘，`onHide` 里 `clearInterval` 防重复 tick（FPS 类页面四版实跑）。
- ⚠️ **仍未单独确证**：`Promise.resolve().then` / `requestAnimationFrame` 在页面 realm 的结算，以及 **`fetch(...).then` / `await` 的 Promise 结算**。探针只证明「定时器这一条通路通了」，**不等于**工具桥可以改成 Promise 版。
- 🚨 **因此工具调用规则不变，仍必须回调式**（旧的「零执行」论据已被证伪，但结论独立成立）：
  工具桥上行是 fire-and-forget `fetch(__lab/tool_call?...)`，下行结果只能由宿主 `dispatchHostMessage` → 页面 `onMessage` → `globalThis.Lab.onHostMessage(e)` **同步派发**；页面 realm 没有已验证的 `await`/`.then` 结算路径，赌它会挂起且零报错。
  - ✅ 唯一正确写法：`globalThis.Lab.callTool(名字, 参数对象, function (结果, 错误) { … })`
  - ❌ 禁止 `await globalThis.Lab.callTool(...)` / `.then(...)` / `Promise.all` —— 未验证，页面会卡死。
  - 必须写 `globalThis.Lab` 或 `window.Lab`（裸 `Lab` 在页面 realm 不可用）。
  - 页面**必须**在 `onMessage` 里调 `globalThis.Lab.onHostMessage(e)`，否则永远收不到结果。
- 📌 「定时器零执行」是 ink 0.13 旧结论；0.18 已复测可用，别套用。

**手机预览（AiuiDemoActivity）**：同款 wasm ink 跑在 WebView，定时器可用（未单独复测）；可用 `open_aiui_app(target=phone)` 装 `ink-loop-probe.aix` 跑三态判据。

### 9.0.1 官方实时游戏范式（《闪电战机》实包解析）
- 主循环 `setInterval(tick, FRAME_MS)`，`onHide` 时 `clearInterval`。渲染用 `<canvas>` + 2d context 逐帧重绘；`setData` 只管 UI 状态，不放帧循环（Lab 宿主放帧循环也能重绘，见 §9.0）。
- 结构：单页可到 144KB + 逻辑拆 `assets/*.js`——运行时无体积上限，§1 的 8000 字符是生成可靠性软规则。
- 输入 `onKeyDown`/长按 + `absolute-orientation`；音频走 Web Audio（mp3/wav/ogg 放 assets）。

### 9.1 onMessage：既要转发工具结果，也要**执行启动参数**（两件都必须写）
```js
onMessage(e) {
  var m = (e && e.data) ? e.data : e;
  if (globalThis.Lab && globalThis.Lab.onHostMessage(e)) return;   // 工具结果，桥已消费
  if (m && m.type === 'launch') this.onLaunch(m.params || {});     // 启动参数是**对象**，勿 JSON.parse
}
```
**启动参数＝用户在语音里表达的意图，必须据此执行动作**（只显示、不执行 = 不合格）：
```js
onLaunch(p) {
  this._song = p.songName || '';               // 记住，后续按键复用
  if (this._song) this.playSong(this._song);   // 立刻播放，别让用户再按一次
}
```
键名与 `open_aiui_app` 的 params 对应：音乐 `songName`、搜索 `keyword`、城市 `city`。
- ⚠️ **别让启动动作被互斥标志挡掉**：`onLoad` 已发起的取数会把 `_loading` 占住，`onMessage` 里的启动动作（自动播放等）就被静默丢弃 → **各动作用独立标志**（实测踩过）。

### 9.2 调用范式
```js
// 发起后结果由 onMessage → Lab.onHostMessage 同步派发；回调里刷新界面
// （不要 await / .then；也不要用 setTimeout 做工具调用的重试或超时——超时保护在宿主/手机侧）
globalThis.Lab.callTool('control_music', { action: 'play', songName: '西厢' }, function (res, err) {
  self.setData({ tip: err ? ('失败: ' + err) : String(res).substring(0, 30) });
});
```
- 工具名**逐字照抄**，写错只会收到 `unknown tool: xxx`。**按端归类**（见 §9.00）：
  · **手机侧（结果来自手机）**：`control_music` `get_now_playing` `get_weather` `get_location` `search_web` `fetch_webpage` `get_current_time` `calculate` `search_knowledge_base` `save_summary_txt` `show_image` `get_phone_status`
  · **眼镜侧（动作落到眼镜，眼镜离线即失败）**：`get_glasses_status` `list_glasses_apps` `launch_glasses_app` `list_glasses_files` `read_glasses_file` `download_glasses_file` `look_at_view` `listen_ambient` `get_head_pose` `set_motion_rule` `show_lyrics` `stop_tts` `manage_timer`
  不确定就先 `globalThis.Lab.listTools(function (tools, err) { … })`（它给的是**当前可调的权威清单**，含上面没列到的工具）。
  📌 `listTools` 给出的是**当前页面可调的权威清单**——工具开关（设置页/开发者页）随时会变，**它才是唯一准确的来源**，本行只给常用范例。
- 参数名按常规直觉（songName/keyword/city），但**必填参数不能省**：`control_music` 必须传 `{action:'play',songName:'…'}`（传 `{}` 会失败）；结果都是字符串，自己 `JSON.parse`。
- **一次只发起一个调用**（通道串行，并发会超时）；**失败不要自动重试**（会绕过去重，造成重复拨号等副作用）。
- 界面刷新一律由**按键事件**驱动；每次调用都要有 loading 文案（往返 1~3 秒，最长 15 秒）。
- 启动参数经 onMessage 投递一次，**onLoad 里拿不到**（要在 onMessage 里处理，见 9.1）。

### 9.3 音乐播放器取数
`control_music` 只回纯文本、不含封面歌词；素材必须再调 `get_now_playing`（JSON 文本）：
`{"playing":true,"title":"西厢","artist":"后弦","album":"九公主","durationMs":240000,"positionMs":12345,"cover":"https://…","lyrics":[{"timeMs":0,"text":"…"}]}`
- **一次取数、本地推进**：拿 `positionMs` 用 `Date.now()` 差值自己算当前行；**页面每分钟仅 30 次调用额度，轮询几十秒即耗尽、之后全被拒**（现象：歌在放但封面歌词空白）。
- **别拿 `playing` 当闸门**：`control_music` 后立刻取数已为 true；false 即无曲目，显示「未在播放」。
- `cover` 给 `<image src="{{ cover }}"></image>`，空则隐藏该节点。
