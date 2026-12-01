# 手机 IMU 数值帧：页面侧算法库

> 订阅范式见 `lab-runtime.md` §9.03。本文件是**参考章节**，用
> `load_skill_section(name="aiui-dev", file="apis-phone-motion.md", section=序号或标题)` 按需读取。
> 把下面片段存进 AIUI 项目的 `assets/motion.js`，在 `index.ink` 里引入即可。

## 1. 数据契约（原生侧只保证这些，别假设更多）

`onMessage` 收到 `type === 'phoneMotion'` 的包：

```js
{
  type: 'phoneMotion', seq: 12, ts: 1730000000123, rateHz: 5,
  caps: { accelerometer: true, gyroscope: false, rotationVector: false },
  frames: [
    { t: 1730000000100, ax: 0.12, ay: -0.03, az: 9.81,
      hasGyro: false, hasRotation: false }
  ]
}
```

- `t` 是**墙钟毫秒**（由传感器事件 `timestamp` 换算），不是递增序号；按 `t` 差值算时间，
  **不要按帧数反推秒数**——省电模式 / sensorhub 批处理会让间隔抖动。
- 有陀螺仪且出过数据时才有 `gx/gy/gz`（`hasGyro: true`）；有旋转向量时才有 `qw/qx/qy/qz`
  （`hasRotation: true`，四元数 w,x,y,z）。缺的字段**不存在**，不是 0，别拿来算角度。
- `caps` 是本机能力探测结果；国产入门机常缺陀螺仪 / 旋转向量，页面要能在只有加速度时降级。
- 本版 1~20Hz（默认 5Hz）、**每包 1 帧最新值抽样**，不是完整波形。走路步频（1~2.5Hz）用默认 5Hz 就够；
  实时波形 / 快速甩动这类需要更高刷新率的场景把 `rateHz` 提到 20（约 50ms 一包）。

## 2. 收到帧之后的骨架

```js
function makeMotionEngine() {
  var mags = [];            // {t, m} 最近若干秒
  var MAX = 40;             // 5Hz × 8s
  return {
    push: function (frames) {
      for (var i = 0; i < frames.length; i++) {
        var f = frames[i];
        if (!f || typeof f.t !== 'number') continue;
        var m = Math.sqrt(f.ax * f.ax + f.ay * f.ay + f.az * f.az);
        mags.push({ t: f.t, m: m });
      }
      while (mags.length > MAX) mags.shift();
    },
    series: function () { return mags.slice(); }
  };
}
```

在页面里：`this._motion = this._motion || makeMotionEngine();`
`onFrames(frames, caps) { this._motion.push(frames); … }`。

## 3. 走路步频（峰值检测）

去重力基线后用「局部极大 + 不应期」计步。5Hz 下最小可分辨间隔 200ms，
所以 `REFRACTORY_MS` 取 250~300ms；**这决定了本版只能识别 ≤2.5Hz 的步频**（快跑会漏步）。

```js
function countSteps(series) {
  if (series.length < 5) return 0;
  var base = 0;
  for (var i = 0; i < series.length; i++) base += series[i].m;
  base /= series.length;                       // 近似重力基线 9.8
  var THRESH = 1.2, REFRACTORY_MS = 280, lastPeakT = -1e9, steps = 0;
  for (var j = 1; j < series.length - 1; j++) {
    var d = series[j].m - base;
    var isPeak = d > THRESH && d >= series[j - 1].m - base && d > series[j + 1].m - base;
    if (isPeak && series[j].t - lastPeakT >= REFRACTORY_MS) {
      steps++; lastPeakT = series[j].t;
    }
  }
  return steps;
}
```

要显示步数就自己累加 `countSteps` 的增量；**别把 `get_step_count`（开机累计）当本次会话步数**。

## 4. 摇一摇 / 静止

```js
function isShaking(series, windowMs) {
  var now = series.length ? series[series.length - 1].t : 0;
  var n = 0, strong = 0;
  for (var i = 0; i < series.length; i++) {
    if (now - series[i].t > (windowMs || 1500)) continue;
    n++;
    if (Math.abs(series[i].m - 9.8) > 6) strong++;
  }
  return n >= 4 && strong >= 2;
}

function isStill(series, windowMs) {
  var now = series.length ? series[series.length - 1].t : 0;
  var lo = 1e9, hi = -1e9, n = 0;
  for (var i = 0; i < series.length; i++) {
    if (now - series[i].t > (windowMs || 3000)) continue;
    n++; lo = Math.min(lo, series[i].m); hi = Math.max(hi, series[i].m);
  }
  return n >= 8 && (hi - lo) < 0.8;
}
```

阈值是起始值，不同机型握持姿势差异大；**给用户一个可校准的入口**，别把常量写成绝对真理。

## 5. 边界与排障

- 收不到帧：先 `control_phone_motion(action='status')` 看「收到帧 / 发出包 / 丢弃包」。
  收到帧在涨但丢弃包也在涨 ⇒ 两端投递链路问题；两者都不涨 ⇒ 传感器 / 保活问题。
- 戴眼镜时手机息屏：原生已为该订阅开息屏豁免，但 Android 9+ 后台传感器仍依赖前台服务
  与厂商电池白名单，国产 ROM 需要用户放行自启动。**这是 ROM 策略，不是页面代码能修的**。
- 页面 `onHide` 必须 `action='stop'`；租约 60 秒只是兜底，别指望它做正常退订。
- 长时间玩法周期性 `action:'start'` 续租（例如每 30 秒一次），否则会静默断流。
- ⚠️ 任何动作判定都要基于真实帧；数据不足 / caps 缺件时**如实显示不可用，绝不编造**。

## 6. 为什么算法放在这里

原生只推数值帧，识别逻辑全在页面：以后加「挥剑」「抬手」「放平检测」只需新写一个
`.ink` + `assets/motion.js`，**不用改 Kotlin、不用改 JS 桥、不用重新发版**。
反过来若让原生推「检测到走路」这种语义结论，每加一个玩法都得改 App 并重新装机。
