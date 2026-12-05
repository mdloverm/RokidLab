// RokidLink AIUI 宿主桥：
// 官方 @yodaos-pkg/ink（browser-integration）运行在 WebView 内，
// Java 侧解包 .aix 后经 https://ink.local/bundle.json 提供文件清单，
// 本模块负责 createInkView → openBundle → startRendering，
// 并把眼镜系统按键（含 Lab 蓝牙手柄转成的 KeyEvent）注入为 DOM 键盘事件，
// 同时支持 hostMessage 以 dispatchMessageEvent 方式驱动页面（onMessage 协议）。
//
// 【2026-11-17 runtime 升级 0.18.0 → 0.20.0】配套新增：
//   ① scriptExecution.timeoutMs   0.20 起默认 2000ms 同步执行上限，存量页面放宽到 5s
//   ② hostCapabilities.speech     页面 speechSynthesis → 眼镜端 TTS 播报（旧 TODO 正式补齐）
//   ③ hostCapabilities.permissions.request  geolocation/camera/microphone 由宿主裁决
//   ④ view.setAgentProvider       官方 tools.call 桥（页面 agent 可直调 Lab 工具）
//   ⑤ hostMessage 拦截 sourceStream / networkState / voiceWakeup  三类宿主级消息
//     （不经页面 realm，走既有 CMD_AIUI_MSG 下行，零协议改动；见各函数注释）
//
// 【2026-12-04 runtime 升级 0.20.0 → 0.21.1】配套新增：
//   ⑥ hostCapabilities.maps       navigator.maps 系统导航 → 手机端 open_navigation
//   ⑦ view.setTelemetryProvider   引擎性能批次 → logcat（诊断用，不进对话）
// 【2026-12-05 补接 reverseGeocode】：手机端新增 reverse_geocode 工具
//   （系统 Geocoder 优先 + 在线兜底），页面 geolocation.reverseGeocode 直连。
//   getCurrentPosition 仍不接：眼镜无定位源，页面定位走 Lab.callTool('get_location')。
import { createInkView } from './index.js';

const canvas = document.getElementById('ink-root');
const loading = document.getElementById('loading');
let view = null;
let openStarted = false;
/** 最近一次网络状态（view 未就绪时先记住，boot/stream finish 后补推） */
let lastNetworkState = null;
/** 0.20 流式加载句柄（startSourceStream 返回的 InkSourceStream） */
let streamHandle = null;

function notify(fn, ...args) {
  try {
    if (window.Android && typeof window.Android[fn] === 'function') {
      window.Android[fn](...args);
    }
  } catch (e) { /* ignore */ }
}

/** 宿主日志 → logcat（WebView 无远程调试，AIUI 链路排查全靠它） */
function log(msg) {
  try { console.log(msg); } catch (e) { /* ignore */ }
  try {
    if (window.Android && typeof window.Android.log === 'function') {
      window.Android.log(String(msg));
    }
  } catch (e) { /* ignore */ }
}

/** 归一化文件 map：'app.json' 与 '/app.json' 兼容，二进制 b64 → Uint8Array */
function toFiles(map) {
  const out = {};
  for (const k in map) {
    const v = map[k];
    if (!v) continue;
    const key = k.replace(/^\/+/, '');
    if (v && v.b64) {
      try {
        const bin = atob(v.b64);
        const arr = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
        out[key] = arr;
      } catch (e) {
        console.warn('[aiui-host] b64 fail:', key);
      }
    } else {
      out[key] = (typeof v === 'string') ? v : (v.text || '');
    }
  }
  return out;
}

/** 眼镜系统按键注入（action: 'down' | 'up'），code 与 AssistServer AiuiKeyMapper 键名一致 */
function key(code, action) {
  console.log('[aiui-host] key() code=' + code + ' action=' + action + ' view=' + !!view);
  if (!view) return;
  try {
    const type = action === 'up' ? 'keyup' : 'keydown';
    const ev = new KeyboardEvent(type, {
      code: code || 'Unidentified',
      key: code || 'Unidentified',
      bubbles: true,
      cancelable: true,
      view: window,
    });
    window.dispatchEvent(ev);
    console.log('[aiui-host] key dispatched ' + type + ' code=' + ev.code +
      ' defaultPrevented=' + ev.defaultPrevented);
  } catch (e) {
    console.warn('[aiui-host] key inject fail:', e);
  }
}

/** 手机侧经 CXR 下发的 host 消息 → dispatchMessageEvent（页面 onMessage 接收） */
function hostMessage(jsonOrPayload) {
  let payload;
  try {
    payload = (typeof jsonOrPayload === 'string') ? JSON.parse(jsonOrPayload) : jsonOrPayload;
  } catch (e) {
    console.warn('[aiui-host] hostMessage parse fail:', e);
    return;
  }
  // 诊断：确认 Java 侧确实把消息投进来了（toolResult 收不到时先看这一行有没有）
  log('[aiui-host] hostMessage type=' + (payload && payload.type) +
    ' cbId=' + (payload && payload.cbId) + ' viewReady=' + !!view);

  // ── 宿主级消息拦截（0.20 配套，0.19 起 dispatchMessageEvent 仍是页面通道，
  //    但这三类消息属于宿主自身职责，绝不能漏进页面 realm）──────────────
  if (payload && payload.type === 'sourceStream') {
    handleSourceStream(payload);
    return;
  }
  if (payload && payload.type === 'networkState') {
    pushNetworkState(!!payload.online);
    return;
  }
  if (payload && payload.type === 'voiceWakeup') {
    pushVoiceWakeup(payload.keyword);
    return;
  }

  // 工具调用结果：优先尝试兑现外层 window.Lab.callTool 的 Promise（若页面能访问到 Lab），
  // 同时把结果作为 onMessage 派发给 ink 页面。ink 沙箱内 Lab 不可见，页面必须靠 onMessage 接收。
  if (payload && payload.type === 'toolResult') {
    // 0.21 导航回调先认领（cbId 前缀 maps*），避免被 Lab 桥当未知 cbId 丢掉
    try { mapsResolveToolResult(payload); } catch (e) { /* ignore */ }
    // 0.21 逆地理编码回调同款认领（cbId 前缀 geo*）
    try { geocodeResolveToolResult(payload); } catch (e) { /* ignore */ }
    try {
      if (window.Lab && window.Lab.onToolResult) window.Lab.onToolResult(payload);
    } catch (e) { /* ignore */ }
  }
  if (!view) {
    log('[aiui-host] hostMessage dropped: view not ready');
    return;
  }
  try {
    view.dispatchMessageEvent(payload, 'rokidlab-host');
  } catch (e) {
    log('[aiui-host] hostMessage fail (engine may not support dispatchMessageEvent): ' + e);
  }
}

/**
 * 启动参数下发：手机端 open 命令携带的 launchParams，在页面渲染完成后作为首条消息投递。
 * 时序要求：必须在 view 就绪之后调用 —— hostMessage 首行 `if (!view) return`，
 * 早于此处调用会被静默丢弃（页面永远收不到启动参数）。
 */
function deliverLaunchParams(config) {
  const raw = config && config.launchParams;
  if (!raw) return;
  try {
    const params = (typeof raw === 'string') ? JSON.parse(raw) : raw;
    hostMessage({ type: 'launch', params });
    log('[aiui-host] launch params delivered: ' + raw);
  } catch (e) {
    log('[aiui-host] bad launch params: ' + e);
  }
}

/**
 * 视口高度链兜底 —— 手机端容器里 `html { height: 100% }` 会结算成 0，而且是**自锁**的
 * （实测：`window.innerHeight` 是 320，`html` 的 computed height 和 `100vh` 都是 0）。
 * `#ink-root` 的 `height: 100%` 跟着变 0；更要命的是 index.html 里 `html, body` 带
 * `overflow: hidden`，于是 canvas 被整个裁掉 —— **引擎画得再好也没用**：canvas 位图里
 * 明明有完整画面（`toDataURL` 能导出来），屏幕却是一块纯黑，而且连 `body{background:red}`
 * 都不显示（整页根本没被绘制）。logcat 全绿，因为引擎侧完全成功。
 *
 * 修法：按实测视口尺寸把 `html` / `body` 的高度钉成 px，canvas 回到 100%。
 * **只在真的塌陷时才动手** —— 眼镜端 WebView 就是整屏、从不塌陷，一次都不会触发，
 * 行为与改动前完全一致（两端共用这份资产，这个安全边界是刻意的）。
 */
let sizePatched = false;
// auto-height 布局下引擎会把 body 设为 height:auto、canvas 收缩到内容高，
// 此时 body.clientHeight=0 / canvas 高度≠视口高是**预期状态**，
// 绝不能让塌陷兜底把 canvas 钉回 100%×100%（那会毁掉 auto-height 布局）
let autoHeightMode = false;
function fixCollapsedViewport() {
  if (autoHeightMode) return;
  const vw = window.innerWidth | 0;
  const vh = window.innerHeight | 0;
  // 视口还没量出来（0），等 resize 再来一次，别把高度钉成 0
  if (!vw || !vh) return;
  const collapsed = document.body.clientHeight <= 0 || canvas.clientHeight <= 0;
  if (!collapsed && !sizePatched) return;
  document.documentElement.style.height = vh + 'px';
  document.body.style.height = vh + 'px';
  canvas.style.width = '100%';
  canvas.style.height = '100%';
  sizePatched = true;
}
window.addEventListener('resize', fixCollapsedViewport);

// ⚠️ 视口量不出来（vw/vh 为 0）时**不能只等 resize**——Chromium 在 WebView 里
// 首帧的 innerHeight 可能是 0，而 resize 未必还会再来，于是 canvas 一直 0 高
// ⇒ 表现为「黑屏，要手动按一下才出画面」（手动操作触发了 layout/resize 才补上）。
// ⇒ 补一个短周期轮询兜底：连续若干次都量不到就放弃，避免长期占用定时器。
(function pollViewport() {
  let tries = 0;
  const tick = function () {
    fixCollapsedViewport();
    if (sizePatched || autoHeightMode || ++tries >= 20) return;
    setTimeout(tick, 100);
  };
  tick();
})();

// ── 传感器桥（IMU）─────────────────────────────────────────────
// 官方 AIUI 页面用 W3C Generic Sensor API（new Gyroscope({frequency:60}).start()）
// 做头控。引擎经 hostCapabilities.handleRequest 通知宿主 start/stop（请求字段
// snake_case：{target_id, session_id, frequency}），宿主把读数以 CustomEvent
// 派发到 view.hostCapabilitiesTarget（detail 字段 camelCase：targetId/sessionId），
// 由 index.js #bindHostCapabilityEvents 转成 IPC 事件喂回页面沙箱。
// Android 侧链路：sensorStart/sensorStop（JavascriptInterface）→ SensorManager
// 监听 → pushSensor 回注本模块（路由到活动会话并派发 reading）。
const SENSOR_CAPS = ['gyroscope', 'accelerometer', 'absoluteOrientation', 'magnetometer'];
/** 能力名 → Android 桥类型码（AiuiLinkActivity.sensorStart/Stop 约定） */
const SENSOR_ANDROID_TYPE = {
  gyroscope: 0, accelerometer: 1, absoluteOrientation: 2, magnetometer: 3,
};
/** 活动会话：能力名 → {targetId, sessionId}（Java 推读数时按此路由） */
const sensorSessions = {};

function dispatchSensorEvent(cap, eventType, detail) {
  if (!view) return false;
  try {
    view.hostCapabilitiesTarget.dispatchEvent(
      new CustomEvent(cap + '.' + eventType, { detail })
    );
    return true;
  } catch (e) {
    log('[aiui-host] sensor event fail: ' + e);
    return false;
  }
}

function sensorControl(cap, method, request) {
  // 诊断：wasm 侧生成的请求原文（真机确认字段名用，保留）
  log('[aiui-host] sensor request: ' + JSON.stringify(request));
  // 字段名兼容：serde 侧可能发 snake_case（target_id）或 camelCase（targetId）
  const targetId = String((request && (request.target_id || request.targetId)) || '');
  const sessionId = String((request && (request.session_id || request.sessionId)) || '');
  const type = SENSOR_ANDROID_TYPE[cap];
  const bridgeReady = type != null && window.Android &&
    typeof window.Android.sensorStart === 'function';
  if (!bridgeReady) {
    // 桥不可用：发 error 让页面 onerror 降级（官方页面会回退方向键控制）
    dispatchSensorEvent(cap, 'error', {
      targetId: targetId, sessionId: sessionId,
      error: 'NotSupportedError', message: 'sensor bridge unavailable',
    });
    return;
  }
  if (method === 'start') {
    const freq = Number((request && request.frequency) || 60);
    sensorSessions[cap] = { targetId: targetId, sessionId: sessionId };
    const ok = window.Android.sensorStart(type, freq, targetId, sessionId);
    if (ok && targetId) {
      // activate 必须在 start 成功后发：页面侧 sensor.activated 依赖它；
      // targetId 为空时事件会被引擎 requireStringField 拒收，跳过等 reading 侧观察
      dispatchSensorEvent(cap, 'activate', { targetId: targetId, sessionId: sessionId });
      log('[aiui-host] sensor start ok: ' + cap + ' freq=' + freq +
        ' target=' + targetId + ' session=' + sessionId);
    } else if (!ok) {
      delete sensorSessions[cap];
      dispatchSensorEvent(cap, 'error', {
        targetId: targetId, sessionId: sessionId,
        error: 'NotReadableError', message: 'sensor not available',
      });
      log('[aiui-host] sensor start failed: ' + cap);
    } else {
      log('[aiui-host] sensor started but targetId empty, raw=' + JSON.stringify(request));
    }
  } else {
    window.Android.sensorStop(type, targetId, sessionId);
    delete sensorSessions[cap];
    log('[aiui-host] sensor stop: ' + cap);
  }
}

/** Java 侧传感器读数入口：路由到活动会话并派发 reading 事件（w 仅 absoluteOrientation 有效） */
function pushSensor(cap, x, y, z, w, ts) {
  const s = sensorSessions[cap];
  if (!s || !view) return;
  // targetId 为空时引擎会拒收事件（requireStringField），跳过避免刷错误日志
  if (!s.targetId) return;
  const detail = {
    targetId: s.targetId, sessionId: s.sessionId,
    timestamp: Number(ts) || 0,
    x: Number(x) || 0, y: Number(y) || 0, z: Number(z) || 0,
  };
  if (cap === 'absoluteOrientation') detail.w = Number(w) || 0;
  dispatchSensorEvent(cap, 'reading', detail);
}

// TODO(音乐无声)：ink 的 AudioPlayer/Sound 是 runtime 内建组件，官方原生宿主有
// 对应实现，Web 宿主（browser-integration）无默认 AudioPlayer 后端 → 页面播放无声。
// ✅【2026-10-05 已定位并修复，勿再按"缺后端"方向排查】
//   wasm 里的后端**齐全**（`__wbg_createAudioContext` / `__wbg_audioDecode` /
//   `"Web audio playback started for id="`）。真凶是宿主解包器把大音频**丢掉了**：
//   `AixBundleReader.MAX_BINARY_B64 = 1.5MB` ⇒ `assets/bgm.wav`(1.84MB) 被跳过
//   ⇒ wasm 打 `Web audio bundle lookup miss for src=`。
//   已改成音频走 8MB 上限（`MAX_AUDIO_B64`）。若又无声，先查 `skipped=` 是否为 0。
// ✅【2026-11-17 ink 0.20 补齐另一半】：页面 *TTS 播报*（speechSynthesis）此前同样
//   无后端，现在走 hostCapabilities.speech.speak → Android.speak → 眼镜端系统 TTS
//   （见下方 buildHostCapabilities / AiuiLinkActivity.ttsSpeak）。

// ── 0.20 配套：宿主权限裁决 ─────────────────────────────────────
// createInkView({ permissionRequests: true }) 后，页面请求未决权限时引擎回调
// hostCapabilities.permissions.request（InkHostPermissionRequest{targetId, permissions}），
// 宿主返回 [{name, granted}]。不挂这个钩子 = 一律拒绝（d.ts：No browser default）。
// 决策在 Java 侧（AiuiLinkActivity.decidePermissions）：microphone 放行（眼镜 ASR 本身
// 就在用麦克风），geolocation/camera 拒绝（眼镜无定位源，getCurrentPosition 拒绝 ——
// 但 geolocation.reverseGeocode 是坐标→地址查询，不经权限、已接通手机端工具；
// 相机走 CXR 拍照管线，页面级 capture 后端尚未接通）。本侧只负责异步桥接。
const permissionPending = new Map();
let permissionSeq = 0;

function requestHostPermissions(req) {
  return new Promise(function (resolve) {
    const targetId = String((req && (req.targetId || req.target_id)) || '');
    const perms = (req && req.permissions) || [];
    const cbId = 'perm' + (++permissionSeq) + '_' + Date.now();
    permissionPending.set(cbId, resolve);
    try {
      if (!window.Android || typeof window.Android.requestPermissions !== 'function') {
        throw new Error('perm bridge unavailable');
      }
      window.Android.requestPermissions(targetId, JSON.stringify(perms), cbId);
      log('[aiui-host] permission request: target=' + targetId + ' perms=' + JSON.stringify(perms));
    } catch (e) {
      log('[aiui-host] permission request fail (deny all): ' + e);
      permissionPending.delete(cbId);
      resolve(perms.map(function (p) { return { name: p, granted: false }; }));
    }
  });
}

/** Java 侧裁决结果回注：cbId → 兑现对应 Promise；未知 cbId 忽略 */
function permissionResult(cbId, decisionsJson) {
  const resolve = permissionPending.get(String(cbId || ''));
  if (!resolve) {
    log('[aiui-host] permissionResult: unknown cbId=' + cbId);
    return false;
  }
  permissionPending.delete(String(cbId || ''));
  let decisions = null;
  try { decisions = JSON.parse(decisionsJson); } catch (e) { /* fallthrough */ }
  resolve(Array.isArray(decisions) ? decisions : []);
  return true;
}

// ── 0.20 配套：Lab Agent 工具官方桥（setAgentProvider）────────────
// 官方协议：宿主 setAgentProvider 后，页面 agent 可经 capability 协议调用宿主能力。
// 我们只开放 tools.call：页面发 {operation:'tools.call', payload:{name, input}} →
// 复用既有 window.Lab.callTool → Android.callTool → CTRL_TOOL_CALL 上行链路。
// 价值：页面从此可以用**官方** modelContext/agent 协议调 Lab 工具，不再依赖
// 非标准的 window.Lab 回调桥（后者保留，向后兼容；0.18 旧页面不受影响）。
function setupAgentProvider(v) {
  if (!v || typeof v.setAgentProvider !== 'function') {
    log('[aiui-host] setAgentProvider unavailable, skip (legacy bridge still works)');
    return;
  }
  const snapshot = {
    capabilities: {
      operations: ['tools.call'],
      contentTypes: ['text'],
      toolListChanged: false,
    },
    context: {
      theme: 'dark',
      displayMode: 'fullscreen',
    },
  };
  v.setAgentProvider({
    connect: function (observer) {
      log('[aiui-host] agent provider connected');
      try { observer.update(snapshot); } catch (e) { /* ignore */ }
    },
    request: function (request, context) {
      const op = request && request.operation;
      log('[aiui-host] agent request op=' + op + ' id=' + (request && request.id));
      if (op === 'tools.call') {
        const p = (request && request.payload) || {};
        return window.Lab.callTool(String(p.name || ''), p.input || {})
          .then(function (result) {
            return { type: 'text', text: String(result == null ? '' : result) };
          })
          .catch(function (e) {
            log('[aiui-host] agent tools.call fail: ' + e);
            throw e;
          });
      }
      return Promise.reject(new Error('unsupported operation: ' + op));
    },
  }).then(function () {
    log('[aiui-host] agent provider registered');
  }).catch(function (e) {
    log('[aiui-host] setAgentProvider fail: ' + e);
  });
}

// ── 0.20 配套：网络状态推送 ─────────────────────────────────────
// 眼镜无直接网络，页面的 fetch 全部经蓝牙代理到手机。0.20 的
// dispatchConnectivityState({online, validated, type, ...}) 是官方快照通道
// （旧 dispatchConnectivityEvent 已废弃）。Java 侧在 AsrPushServer 链路
// 连接/断开时经 hostMessage(type=networkState) 通知到这里。
// view 未就绪时先记状态，boot / stream finish 后立即补推（消息不丢）。
function pushNetworkState(online) {
  lastNetworkState = !!online;
  if (!view) {
    log('[aiui-host] networkState cached (view not ready): online=' + online);
    return false;
  }
  try {
    if (typeof view.dispatchConnectivityState === 'function') {
      view.dispatchConnectivityState({
        online: !!online,
        validated: !!online,
        type: online ? 'bluetooth' : 'none',
        effectiveType: 'unknown',
      });
    } else if (typeof view.dispatchConnectivityEvent === 'function') {
      view.dispatchConnectivityEvent(online ? 'online' : 'offline');
    } else {
      return false;
    }
    log('[aiui-host] networkState pushed: online=' + online);
    return true;
  } catch (e) {
    log('[aiui-host] networkState push fail: ' + e);
    return false;
  }
}

// ── 0.20 配套：语音唤醒透传 ─────────────────────────────────────
// dispatchVoiceWakeup(keyword) 是官方唤醒事件通道：宿主在用户语音唤醒时通知页面
// （页面可做"抬头听"类交互动画）。眼镜端唤醒事件源（AssistServer 链路）目前未接，
// 先把通道铺好，Java 侧经 hostMessage(type=voiceWakeup) 触发即可。
function pushVoiceWakeup(keyword) {
  if (!view || typeof view.dispatchVoiceWakeup !== 'function') {
    log('[aiui-host] voiceWakeup dropped: view=' + !!view);
    return false;
  }
  try {
    const consumed = view.dispatchVoiceWakeup(String(keyword || ''), Date.now());
    log('[aiui-host] voiceWakeup keyword=' + keyword + ' consumed=' + consumed);
    return consumed;
  } catch (e) {
    log('[aiui-host] voiceWakeup fail: ' + e);
    return false;
  }
}

// ── 0.20 配套：单文件页面流式加载（打字机预览）───────────────────
// openSource/startSourceStream 是 0.20 新增的**单页源码**通道：宿主把 .ink 源码
// 分片 write 进去，引擎边收边渲染静态预览（不执行脚本），finish() 校验并激活。
// 场景：手机端 LLM 生成 AIUI 页面时**边生成边推**到眼镜，用户立刻看到页面成型，
// 不必等整包 .aix 打包推送（大 bundle 的 openBundle 慢问题也顺带绕开）。
//
// 下行协议（复用既有 CMD_AIUI_MSG → dispatchMessageToActive → hostMessage，零 Java 改动）：
//   {"type":"sourceStream","action":"start","appId":"...","sourceName":"app.js"}
//   {"type":"sourceStream","action":"write","chunk":"<源码片段>"}   ← 每片 ≤64KB（RFCOMM 帧上限）
//   {"type":"sourceStream","action":"finish"}                       ← 校验并激活
//   {"type":"sourceStream","action":"abort"}                        ← 取消（生成失败/用户打断）
// ⚠️ 只覆盖**单文件源码**页面；多文件 .aix 仍走 openBundle（流式接口不吃 bundle.json）。
let streamActive = false;

function buildStreamInkViewOptions(width, height) {
  return {
    width: width,
    height: height,
    layoutMode: 'width-constrained-auto-height',
    scaleFactor: 1,
    appFps: 30,
    surface: { type: 'html-canvas', canvas },
    hostCapabilities: buildHostCapabilities(),
    scriptExecution: { timeoutMs: 5000, instantWorkerTimeoutMs: 30000 },
    onContentSizeChanged: function (size) {
      // 与 boot() 同一套垂直居中逻辑（JS 显式 px，勿用 CSS 百分比，见 boot 内注释）
      try {
        const top = Math.max(0, Math.round((window.innerHeight - size.height) / 2));
        canvas.style.top = top + 'px';
        canvas.style.transform = 'none';
        log('[aiui-host] stream content size ' + JSON.stringify(size));
      } catch (e) { /* 布局失败不影响渲染 */ }
    },
  };
}

/** 激活一个刚创建的 view：按键/焦点/关闭钩子（boot 与 stream 两条路径共用） */
function activateView(v) {
  v.setInteractive(true);
  canvas.setAttribute('tabindex', '0');
  v.bindDomEvents({ canvas, keyboardTarget: window, focusTarget: canvas, syncFocus: true });
  v.setOnCloseRequested(function () {
    notify('closeRequested');
    return true;
  });
  v.setOnClosed(function () {
    view = null;
    streamActive = false;
    notify('closed');
  });
  setupAgentProvider(v);
}

async function handleSourceStream(payload) {
  const action = payload && payload.action;
  log('[aiui-host] sourceStream action=' + action);
  try {
    if (action === 'start') {
      if (streamHandle) {
        // 上一次流还没收尾就来新流：先 abort 旧的，防句柄泄漏
        try { streamHandle.abort(); } catch (e) { /* ignore */ }
        streamHandle = null;
      }
      if (view) {
        // bundle 页面在跑时收到流式开始：直接释放旧视图换流式页面
        try { view.destroy(); } catch (e) { /* ignore */ }
        view = null;
        openStarted = false; // 允许之后再次 boot 新 bundle
      }
      const width = canvas.clientWidth || window.innerWidth || 480;
      const height = canvas.clientHeight || window.innerHeight || 400;
      canvas.width = width;
      canvas.height = height;
      autoHeightMode = true;
      fixCollapsedViewport();
      const v = await createInkView(buildStreamInkViewOptions(width, height));
      view = v;
      activateView(v);
      attachTelemetry(v);
      streamHandle = v.startSourceStream(
        {
          appId: String(payload.appId || 'rokidlab.aiui.stream'),
          sourceName: String(payload.sourceName || 'app.js'),
        },
        null,
        { initialFocus: 'focus', initialTarget: '_blank', openBlurTimeoutMs: 5000 },
      );
      streamActive = true;
      v.startRendering();
      fixCollapsedViewport();
      canvas.focus();
      v.focus();
      // 流式预览阶段 loading 就该消失：引擎已经在渲染静态预览
      loading.style.display = 'none';
      if (lastNetworkState !== null) pushNetworkState(lastNetworkState);
      notify('ready');
      notify('streamStarted');
      log('[aiui-host] sourceStream started: appId=' + payload.appId);
    } else if (action === 'write') {
      if (!streamHandle || !streamActive) {
        log('[aiui-host] sourceStream write dropped: no active stream');
        return;
      }
      streamHandle.write(String(payload.chunk || ''));
    } else if (action === 'finish') {
      if (!streamHandle) {
        log('[aiui-host] sourceStream finish dropped: no stream');
        return;
      }
      view = streamHandle.finish(); // 校验 + 激活；非法源码会 throw
      streamHandle = null;
      streamActive = false;
      fixCollapsedViewport();
      canvas.focus();
      view.focus();
      log('[aiui-host] sourceStream finished (program active)');
      notify('streamFinished');
      deliverLaunchParams(payload);
    } else if (action === 'abort') {
      if (streamHandle) {
        try { streamHandle.abort(); } catch (e) { /* ignore */ }
        streamHandle = null;
      }
      streamActive = false;
      log('[aiui-host] sourceStream aborted');
      // 手机端明确取消：加载页给出提示（Java 侧看门狗 2s 后自动退出宿主）
      loading.textContent = '预览已取消';
      loading.style.display = 'block';
      notify('streamAborted');
    } else {
      log('[aiui-host] sourceStream unknown action: ' + action);
    }
  } catch (e) {
    streamHandle = null;
    streamActive = false;
    const msg = String((e && e.message) || e);
    log('[aiui-host] sourceStream fail: ' + msg);
    // 流式失败不能无声：加载页展示失败原因（源码校验失败/引擎异常都走这里），
    // 否则用户只看到黑屏或上一帧画面，不知道生成出了问题
    loading.textContent = '源码加载失败：' + msg;
    loading.style.display = 'block';
    notify('error', String((e && e.message) || e));
  }
}

// ── 0.20 配套：页面工具清单/执行（view.modelContext）──────────────
// 方向与 setAgentProvider 相反：页面**注册**工具，宿主可枚举/执行。
// 清单：Java 侧 dispatchPageToolsListToActive → pageTools(cbId) → 结果经
//       Android.pageToolResult(cbId, true, toolsJson) 上行手机端（AsrPushServer）。
// 执行：Java 侧 dispatchPageToolToActive → executePageTool(cbId, name, argsJson)
//       → modelContext.executeTool → 结果同路回传。手机端 call_page_tool/list_page_tools
//       工具是这两个入口的发起方（双端同源协议，勿单侧改动）。
// ⚠️ 手机预览宿主（AiuiWebHost）没有 pageToolResult 桥方法 ⇒ 全部调用静默降级
//    （typeof 防护），与手机预览"页面工具"能力缺失一致，不影响渲染。
function emitPageToolResult(cbId, ok, json) {
  try {
    if (window.Android && typeof window.Android.pageToolResult === 'function') {
      window.Android.pageToolResult(String(cbId || ''), !!ok, String(json == null ? '' : json));
      return true;
    }
  } catch (e) { /* ignore */ }
  log('[aiui-host] pageToolResult dropped (no bridge): cbId=' + cbId);
  return false;
}

// ── 0.20 配套：宿主调用提示浮层（2026-11-17 体验补齐 ④）──────────
// 手机 agent 经 call_page_tool/list_page_tools 驱动页面时，执行可能长达 20s+，
// 此前页面毫无动静、用户不知道发生了什么。用一个小 toast 浮层给即时反馈。
// （页面自身 UI 之外，随宿主生命周期走，不进 ink 场景树。）
let hostToastTimer = null;
function showHostToast(text) {
  let el = document.getElementById('hostToast');
  if (!el) {
    el = document.createElement('div');
    el.id = 'hostToast';
    el.style.cssText = 'position:fixed;left:50%;bottom:24px;transform:translateX(-50%);' +
      'max-width:80%;padding:6px 14px;border-radius:14px;' +
      'background:rgba(0,0,0,0.55);color:#9fdc9f;font-size:14px;' +
      'z-index:99999;pointer-events:none;transition:opacity .3s;opacity:0;';
    document.body.appendChild(el);
  }
  el.textContent = text;
  el.style.opacity = '1';
  if (hostToastTimer) clearTimeout(hostToastTimer);
  hostToastTimer = setTimeout(function () { el.style.opacity = '0'; }, 2600);
}

function pageTools(cbId) {
  if (!view || !view.modelContext || typeof view.modelContext.getTools !== 'function') {
    emitPageToolResult(cbId, false, 'modelContext unavailable');
    return;
  }
  view.modelContext.getTools().then(function (tools) {
    showHostToast('页面工具清单已读取（' + (tools || []).length + ' 个）');
    emitPageToolResult(cbId, true, JSON.stringify(tools || []));
  }).catch(function (e) {
    log('[aiui-host] pageTools fail: ' + e);
    emitPageToolResult(cbId, false, String((e && e.message) || e));
  });
}

/** 手机端发起的页面工具执行：cbId 对齐手机端等待表；找不到工具/执行失败都如实回传 */
function executePageTool(cbId, name, argsJson) {
  if (!view || !view.modelContext || typeof view.modelContext.executeTool !== 'function') {
    emitPageToolResult(cbId, false, 'modelContext unavailable');
    return;
  }
  let input = {};
  try { input = JSON.parse(argsJson || '{}') || {}; } catch (e) { input = {}; }
  showHostToast('正在执行页面工具：' + name);
  view.modelContext.getTools().then(function (tools) {
    const tool = (tools || []).find(function (t) { return t && t.name === name; });
    if (!tool) throw new Error('tool "' + name + '" not registered by page');
    return view.modelContext.executeTool(tool, input, { timeoutMs: 20000 });
  }).then(function (result) {
    emitPageToolResult(cbId, true, String(result == null ? '' : result));
  }).catch(function (e) {
    log('[aiui-host] executePageTool fail: ' + e);
    emitPageToolResult(cbId, false, String((e && e.message) || e));
  });
}

// ── 0.21 系统导航：navigator.maps → 手机 open_navigation ──────────
// 官方契约（index.d.ts InkHostMapsCapability）：注册时 5 个方法**全部必需**；
// navigate/reroute/end 返回 InkHostMapsSessionSnapshot，状态变更另经
// `maps.sessionchange` 事件推给引擎（builder 会校验 sessionId 归属）。
// Lab 侧语义降级：手机 open_navigation 是一次性「拉起地图 App + 定位目的地」，
// 没有真正的导航会话控制，因此这里维护一个本地会话账本：
//   - navigate 视为 starting→active（工具调用成功即 active）
//   - reroute 再次调工具，version++，状态 active
//   - end 只翻本地状态为 ended（无法让手机地图 App 退出，如实说明）
//   - getSession 返回当前快照；只有一条会话，targetId 不匹配即报错
// 失败时 error.reason 用官方枚举（service-unavailable / unsupported 等），
// 页面可据此显示"手机地图未安装"而不是静默成功。
const mapsSessions = new Map(); // targetId -> snapshot
let mapsSessionSeq = 0;

function mapsError(reason, message) {
  const err = new Error(message);
  err.reason = reason;
  return err;
}

function mapsSnapshot(req) {
  const key = String((req && req.targetId) || '');
  const s = mapsSessions.get(key);
  if (!s) throw mapsError('invalid-state', 'no active maps session for this target');
  return s;
}

function mapsDestination(req) {
  const d = (req && req.destination) || {};
  if (d.type === 'poi' && d.provider === 'amap' && d.id) {
    return { type: 'poi', provider: 'amap', id: String(d.id) };
  }
  if (d.type === 'address' && d.address) {
    return { type: 'address', address: String(d.address) };
  }
  throw mapsError('invalid-state', 'maps destination must be an address or amap POI');
}

/** 把官方 travelMode 映射到手机 open_navigation 的 mode 枚举 */
function mapsTravelModeToPhone(mode) {
  return mode === 'walking' ? 'walk' : mode === 'cycling' ? 'bike' : 'drive';
}

/**
 * 真正调用手机工具。不能复用 window.Lab.callTool —— 它是 IIFE 私有出口（见文件末尾），
 * 本模块在 IIFE 之外；这里单独做一个一次性 Promise 包装（导航是低频动作，无需共享 pending 表）。
 * 结果经 hostMessage({type:'toolResult'}) → window.Lab.onToolResult 回传，但那条路只认 IIFE 的
 * cbId；所以 maps 自己登记一个临时回调出口，见 mapsResolveToolResult。
 */
const mapsPending = new Map();
let mapsCbSeq = 0;
function mapsResolveToolResult(payload) {
  const entry = mapsPending.get(payload && payload.cbId);
  if (!entry) return false;
  mapsPending.delete(entry.cbId);
  clearTimeout(entry.timer);
  if (payload.ok) entry.resolve(payload.result);
  else entry.reject(new Error(payload.error || 'open_navigation failed'));
  return true;
}
function mapsInvokeTool(destination, travelMode) {
  const args = { mode: mapsTravelModeToPhone(travelMode) };
  if (destination.type === 'address') args.destination = destination.address;
  else args.destination = destination.id;
  return new Promise(function (resolve, reject) {
    if (!window.Android || typeof window.Android.callTool !== 'function') {
      reject(new Error('tool bridge unavailable'));
      return;
    }
    const cbId = 'maps' + (++mapsCbSeq) + '_' + Date.now();
    const timer = setTimeout(function () {
      mapsPending.delete(cbId);
      reject(new Error('open_navigation timed out'));
    }, 20000);
    mapsPending.set(cbId, { cbId: cbId, resolve: resolve, reject: reject, timer: timer });
    try {
      window.Android.callTool('open_navigation', JSON.stringify(args), cbId);
    } catch (e) {
      mapsPending.delete(cbId);
      clearTimeout(timer);
      reject(e);
    }
  });
}

/** 推 sessionchange 事件给引擎；事件 detail 必须带 targetId + snapshot */
function mapsPushEvent(snapshot) {
  if (!view || !view.hostCapabilitiesTarget) return;
  try {
    view.hostCapabilitiesTarget.dispatchEvent(new CustomEvent('maps.sessionchange', {
      detail: { targetId: snapshot.targetId, snapshot: snapshot },
    }));
  } catch (e) {
    log('[aiui-host] maps event fail: ' + e);
  }
}

// ── 0.21 配套：geolocation.reverseGeocode（坐标 → 地址）──────────
// 官方契约：钩子须 resolve 为地址对象或 null；字段全部 string|null（index.js
// serializeGeocodeAddressResponse 逐字段校验）。抛错时 error.code 只认
// UNAVAILABLE / TIMEOUT，其余会被引擎归为 PROVIDER_ERROR。
// Lab 侧实现：手机端 reverse_geocode 工具（系统 Geocoder 优先 + 在线兜底），
// 走与 maps 同款的 callTool + cbId 一次性通道（回调经 hostMessage(toolResult)
// → geocodeResolveToolResult 认领，见消息拦截处的登记）。
const geocodePending = new Map();
let geocodeCbSeq = 0;

function geocodeError(code, message) {
  const err = new Error(message);
  err.code = code;
  return err;
}

function geocodeResolveToolResult(payload) {
  const entry = geocodePending.get(payload && payload.cbId);
  if (!entry) return false;
  geocodePending.delete(entry.cbId);
  clearTimeout(entry.timer);
  if (payload.ok) entry.resolve(payload.result);
  else entry.reject(geocodeError('UNAVAILABLE', payload.error || 'reverse_geocode failed'));
  return true;
}

/** 工具结果 JSON → 官方地址对象；无任何有效字段返回 null（引擎约定 null = 查不到） */
function geocodeNormalizeAddress(raw) {
  let r = raw;
  if (typeof r === 'string') {
    try { r = JSON.parse(r); } catch (e) { return null; }
  }
  if (!r || typeof r !== 'object') return null;
  const FIELDS = ['formattedAddress', 'country', 'countryCode', 'region', 'city',
    'district', 'street', 'streetNumber', 'postalCode'];
  const out = {};
  let any = false;
  for (const name of FIELDS) {
    const v = r[name];
    const ok = typeof v === 'string' && v.trim();
    out[name] = ok ? v : null;
    if (ok) any = true;
  }
  return any ? out : null;
}

/** 坐标 → 地址：手机端 reverse_geocode 工具的一次性 Promise 包装（同 mapsInvokeTool 手法） */
function geocodeInvokeTool(latitude, longitude) {
  return new Promise(function (resolve, reject) {
    if (!window.Android || typeof window.Android.callTool !== 'function') {
      reject(geocodeError('UNAVAILABLE', 'tool bridge unavailable'));
      return;
    }
    const cbId = 'geo' + (++geocodeCbSeq) + '_' + Date.now();
    const timer = setTimeout(function () {
      geocodePending.delete(cbId);
      reject(geocodeError('TIMEOUT', 'reverse_geocode timed out'));
    }, 15000);
    geocodePending.set(cbId, { cbId: cbId, resolve: resolve, reject: reject, timer: timer });
    try {
      window.Android.callTool(
        'reverse_geocode',
        JSON.stringify({ latitude: latitude, longitude: longitude, format: 'json' }),
        cbId,
      );
    } catch (e) {
      geocodePending.delete(cbId);
      clearTimeout(timer);
      reject(geocodeError('UNAVAILABLE', String(e)));
    }
  });
}

function buildGeolocationCapability() {
  return {
    // 请求坐标字段防御性读取：官方 d.ts 未内联本仓库，按 latitude/longitude
    // 直传为主，兼容 coords/position 包裹（页面侧序列化形态万一多包一层）。
    reverseGeocode: async function (req) {
      const q = req || {};
      const lat = Number(q.latitude != null ? q.latitude :
        (q.coords && q.coords.latitude != null ? q.coords.latitude :
          (q.position && q.position.coords && q.position.coords.latitude)));
      const lon = Number(q.longitude != null ? q.longitude :
        (q.coords && q.coords.longitude != null ? q.coords.longitude :
          (q.position && q.position.coords && q.position.coords.longitude)));
      if (!isFinite(lat) || !isFinite(lon) ||
        lat < -90 || lat > 90 || lon < -180 || lon > 180) {
        throw geocodeError('UNAVAILABLE', 'reverseGeocode requires valid latitude/longitude');
      }
      return geocodeNormalizeAddress(await geocodeInvokeTool(lat, lon));
    },
  };
}

function buildMapsCapability() {
  return {
    getCapabilities: function () {
      // 工具桥不可用时如实报 unsupported，页面应降级到 Lab.callTool 或普通链接
      const ready = !!(window.Android && typeof window.Android.callTool === 'function');
      return { supported: ready, travelModes: ['walking', 'cycling', 'driving'] };
    },
    navigate: async function (req) {
      const destination = mapsDestination(req);
      const travelMode = req && req.travelMode;
      const key = String((req && req.targetId) || '');
      if (!key) throw mapsError('invalid-state', 'maps navigate requires targetId');
      const existing = mapsSessions.get(key);
      if (existing && existing.state !== 'ended') {
        throw mapsError('invalid-state', 'only one active maps session per target is supported');
      }
      // sessionId 必须用引擎在 request 里给的：index.js 的 owners.set(targetId, request.sessionId)
      // 是事件归属的唯一依据，宿主自造 id 会让 maps.sessionchange 被静默丢弃。
      const snapshot = {
        targetId: key,
        sessionId: String((req && req.sessionId) || ('maps-' + (++mapsSessionSeq) + '-' + Date.now())),
        version: 1,
        state: 'starting',
        destination: destination,
        travelMode: travelMode,
        endReason: null,
        error: null,
      };
      mapsSessions.set(key, snapshot);
      try {
        await mapsInvokeTool(destination, travelMode);
        snapshot.state = 'active';
        snapshot.version = 2;
      } catch (e) {
        snapshot.state = 'ended';
        snapshot.version = 2;
        snapshot.endReason = 'error';
        snapshot.error = { reason: 'service-unavailable', message: String((e && e.message) || e) };
      }
      mapsPushEvent(snapshot);
      if (snapshot.state === 'ended') throw mapsError('service-unavailable',
        snapshot.error.message);
      return snapshot;
    },
    reroute: async function (req) {
      const snapshot = mapsSnapshot(req);
      if (snapshot.state !== 'active' && snapshot.state !== 'rerouting') {
        throw mapsError('invalid-state', 'maps session is not active');
      }
      const destination = mapsDestination(req);
      const travelMode = (req && req.travelMode) || snapshot.travelMode;
      snapshot.state = 'rerouting';
      snapshot.version += 1;
      mapsPushEvent(snapshot);
      try {
        await mapsInvokeTool(destination, travelMode);
        snapshot.destination = destination;
        snapshot.travelMode = travelMode;
        snapshot.state = 'active';
        snapshot.version += 1;
      } catch (e) {
        // reroute 失败保留原路线（官方契约：failed reroute keeps previous route）
        snapshot.state = 'active';
        snapshot.version += 1;
      }
      mapsPushEvent(snapshot);
      return snapshot;
    },
    end: function (req) {
      const snapshot = mapsSnapshot(req);
      if (snapshot.state === 'ended') return snapshot; // 幂等
      snapshot.state = 'ending';
      snapshot.version += 1;
      mapsPushEvent(snapshot);
      snapshot.state = 'ended';
      snapshot.endReason = 'requested';
      snapshot.version += 1;
      // 终态保留在账本里：官方 getSession 应能查到已结束会话；新 navigate 走
      // 「同 target 已有会话」分支拒绝，页面需先 end 后再开新的（与官方单会话约束一致）。
      mapsPushEvent(snapshot);
      return snapshot;
    },
    getSession: function (req) { return mapsSnapshot(req); },
    onCloseRequested: function () { mapsSessions.clear(); },
    onDestroy: function () { mapsSessions.clear(); },
  };
}

// ── 传感器 hostCapabilities + TTS + permissions ────────────────
/** hostCapabilities：四传感器 + speech + permissions + maps（0.21） */
function buildHostCapabilities() {
  const caps = {};
  for (const cap of SENSOR_CAPS) {
    caps[cap] = {
      start: function (req) { sensorControl(cap, 'start', req); },
      stop: function (req) { sensorControl(cap, 'stop', req); },
    };
  }
  // 0.20 speech 钩子：页面 speechSynthesis.speak → 眼镜端系统 TTS。
  // speak 为 fire-and-forget（void|Promise<void>），'immediate' 由 Java 侧 QUEUE_FLUSH 实现。
  caps.speech = {
    speak: function (req) {
      if (!window.Android || typeof window.Android.speak !== 'function') {
        throw new Error('tts bridge unavailable');
      }
      window.Android.speak(
        String((req && req.text) || ''),
        String((req && req.lang) || 'zh-CN'),
        Number((req && req.rate) || 1),
        Number((req && req.pitch) || 1),
        Number((req && req.volume) || 1),
        String((req && req.mode) || 'enqueue'),
      );
    },
    cancelSpeak: function () {
      try {
        if (window.Android && typeof window.Android.cancelSpeak === 'function') {
          window.Android.cancelSpeak();
        }
      } catch (e) { /* ignore */ }
    },
  };
  // 0.20 permissions 钩子：宿主裁决（无钩子 = 全拒，见 d.ts "No browser default"）
  caps.permissions = {
    request: function (req) { return requestHostPermissions(req); },
  };
  // 0.21 系统导航：页面 navigator.maps.* → 手机 open_navigation 工具
  caps.maps = buildMapsCapability();
  // 0.21 逆地理编码：页面 geolocation.reverseGeocode → 手机 reverse_geocode 工具
  // （getCurrentPosition 仍不接：眼镜无定位源，页面的定位一律走 Lab.callTool('get_location')）
  caps.geolocation = buildGeolocationCapability();
  return caps;
}

/** 0.21 遥测：把引擎性能批次打进 logcat，供真机诊断；不进对话、不上报外部服务 */
function attachTelemetry(v) {
  if (!v || typeof v.setTelemetryProvider !== 'function') return;
  try {
    v.setTelemetryProvider({
      onBatch: function (batch) {
        try {
          log('[aiui-telemetry] ' + JSON.stringify(batch));
        } catch (e) { /* 批次不可序列化时丢弃，绝不让遥测打断渲染 */ }
      },
    });
  } catch (e) {
    log('[aiui-host] telemetry provider unavailable: ' + e);
  }
}

/** Java 侧解包完成后调用 */
async function boot(config) {
  if (openStarted) return;
  openStarted = true;
  const width = (config && config.width) || canvas.clientWidth || 640;
  const height = (config && config.height) || canvas.clientHeight || 400;
  canvas.width = width;
  canvas.height = height;
  autoHeightMode = true;
  fixCollapsedViewport();
  try {
    const opts = buildStreamInkViewOptions(width, height);
    // 0.20 起每个实例默认 2000ms 同步 JS 执行上限：存量页面里长帧循环/大 JSON
    // 解析有被掐风险，放宽到 5s（instantWorker 上限保持默认 30s 不动）。
    opts.onContentSizeChanged = function (size) {
      log('[aiui-host] content size ' + JSON.stringify(size));
      // JS 显式垂直居中（px）：新 Chromium 把 abspos 的 top:50% 按 auto→0px 解析
      // （旧版才相对视口解析），CSS 百分比定位在两代 WebView 间行为不一致，
      // 必须用 innerHeight 与内容高的显式像素计算——两端（手机/眼镜）统一走这里。
      // 语义：**窗口 = 整个屏幕**，页面是窗口里居中的内容（窗口本身已由
      // FLAG_FULLSCREEN 铺满整屏，见 AiuiLinkActivity.onCreate）。
      try {
        const top = Math.max(0, Math.round((window.innerHeight - size.height) / 2));
        canvas.style.top = top + 'px';
        canvas.style.transform = 'none';
        // 这里**不要**加边缘遮罩 / clip-path / 负边距（都试过并否决）：
        // 会改变 AIUI 的可见尺寸（480x360 -> 478x358），违反"保持原有尺寸"硬要求；
        // 且遮罩必须逐页跟随内容宽高同步，页面尺寸一变就错位。
        //
        // 【2026-10-04】卡片上下那两条横贯 480px 的亮线**不在本层**，已定位为
        // Chromium 给「获得焦点的 canvas」画的**默认焦点环**：
        // `getComputedStyle(canvas).outline` = `rgb(229,151,0) auto 1px`，
        // 与截图中线色 `rgb(229,151,0)` 逐通道吻合、位置正在盒外 1px。
        // 已由 index.html 的 `#ink-root { outline: none }` 消除。
        // 本层（JS/CSS/页面）无需再为它做任何补偿。
        log('[aiui-host] center canvas: top=' + top + 'px (innerH=' + window.innerHeight + ')');

      } catch (e) { /* 布局失败不影响渲染 */ }
    };
    view = await createInkView(opts);
    activateView(view);
    attachTelemetry(view);
    // 0.20 新增：宿主代页面向系统要权限（geolocation/camera/microphone）
    // d.ts: "Ask the host to decide undecided capture/location permissions"
    // —— permissionChecks 保持默认 false（不强制校验 manifest 声明，行为与 0.18 一致）。
    view.setOnOpenRequested && view.setOnOpenRequested(function (req) {
      // 0.20 把 window.open() 回调拆成 url/query/fragment/rawUrl：宿主只放行
      // https://ink.local 语义的打开请求由 WebView 导航护栏兜底（Java 侧
      // shouldOverrideUrlLoading 拦外部导航），这里只记录诊断。
      log('[aiui-host] open requested: ' + JSON.stringify(req));
    });

    const resp = await fetch((config && config.bundleUrl) || 'bundle.json');
    const json = await resp.json();
    const files = toFiles(json.files || {});
    view.openBundle({
      appId: json.appId || (config && config.appId) || 'rokidlab.aiui',
      files,
      initialPage: json.initialPage || (config && config.initialPage) || null,
      // 全屏独立场景 = _blank；开局即 focus，让元素级焦点系统从一开始就激活，
      // 否则方向键 keydown 虽被 dispatchInput 送入引擎却不驱动焦点移动。
      hostOptions: {
        initialFocus: 'focus',
        initialTarget: '_blank',
        openBlurTimeoutMs: 5000,
      },
    });
    view.startRendering();
    // 引擎起渲染后再兜一次：万一它按自己的逻辑把 canvas 的 CSS 盒重写成百分比，
    // 高度链会再次塌回 0（塌陷是自我锁死的，重写一次就复现一次）。
    fixCollapsedViewport();
    // 双保险：DOM focus 经 syncFocus → view.focus()；再显式补一次引擎 focus。
    canvas.focus();
    view.focus();
    // boot 前收到的网络状态在这里补推（消息先于 view 到达的场景，见 pushNetworkState）
    if (lastNetworkState !== null) pushNetworkState(lastNetworkState);
    // ⚠️ loading 必须**等startRendering 之后**再隐藏（2026-10-05 改）。
    // 原先在 boot() 开头就`display:none` ⇒ 音频 bundle 变大后 openBundle 变慢，
    // 那段时间里屏幕上什么都不剩⇒ 表现为「黑屏，要手动按一下才出画面」。
    // 放在这里= 引擎已接管渲染，loading 只覆盖真正的加载期。
    loading.style.display = 'none';
    log('[aiui-host] view focused');
    notify('ready');
    deliverLaunchParams(config);
  } catch (e) {
    log('[aiui-host] boot fail: ' + String((e && e.message) || e));
    notify('error', String((e && e.message) || e));
  }
}

/**
 * Lab 工具口：AIUI 页面调用手机端工具的唯一入口。
 *
 * ⚠️ 页面侧用的是**回调式**注入桥（lab-page-bridge，见 lab-runtime.md §9.0）：
 * 正确写法是 globalThis.Lab.callTool('control_music', { action: 'play', ... }, function (结果, 错误) { … })。
 * 注意：ink 0.18 上页面 realm 的 `setInterval` / `setTimeout` 与异步 `setData` 已实测可用（帧循环没问题）；
 * 但 `fetch(...).then` / `await` 的 Promise 结算未验证，且工具结果本来就只能由 onMessage 同步派发
 * ⇒ **不要照抄 Promise 写法**。旧注释的「本宿主无事件循环」是 ink 0.13 结论，2026-11-07 已修正。
 * 工具名为注册表实际名字（音乐是 `control_music`，没有 `play_song`/`stop_music`）。
 *
 * 0.20 起页面还有**官方** tools.call 通道（setAgentProvider，见上方）——两者最终都走
 * Android.callTool 同一条上行链路，页面按自身运行环境任选其一。
 *
 * 无 bridge 时（官方 Sys_AIUI_Start / AgentStore 渲染环境）callTool 会回调报错，
 * 页面必须判错降级，不能让整个页面挂掉。
 */
(function () {
  let seq = 0;
  const pending = new Map();

  function callTool(name, args) {
    return new Promise(function (resolve, reject) {
      if (!window.Android || typeof window.Android.callTool !== 'function') {
        reject(new Error('tool bridge unavailable'));
        return;
      }
      const cbId = 'cb' + (++seq) + '_' + Date.now();
      // 浏览器侧超时略大于手机端 ToolGateway 的 15s，让手机端的错误信息有机会回传
      const timer = setTimeout(function () {
        pending.delete(cbId);
        reject(new Error('tool "' + name + '" timed out'));
      }, 20000);
      pending.set(cbId, { resolve: resolve, reject: reject, timer: timer });
      try {
        window.Android.callTool(name, JSON.stringify(args || {}), cbId);
      } catch (e) {
        clearTimeout(timer);
        pending.delete(cbId);
        reject(e);
      }
    });
  }

  /** 当前可调用工具清单：[{name, description}]（能力发现，随手机端注册变化） */
  function listTools() {
    return callTool('list_tools', {}).then(function (raw) {
      const parsed = (typeof raw === 'string') ? JSON.parse(raw) : raw;
      return (parsed && parsed.tools) || [];
    });
  }

  /** 由 hostMessage 调用：兑现对应 Promise。返回 true 表示已被消费。 */
  function onToolResult(payload) {
    const entry = pending.get(payload.cbId);
    if (!entry) return false;
    clearTimeout(entry.timer);
    pending.delete(payload.cbId);
    if (payload.ok) entry.resolve(payload.result);
    else entry.reject(new Error(payload.error || 'tool failed'));
    return true;
  }

  window.Lab = { callTool: callTool, listTools: listTools, onToolResult: onToolResult };
})();

window.__aiuiHost = {
  key, hostMessage, boot, pushSensor,
  // 0.20 配套新增出口（Java 侧 evaluateJavascript 调用）
  permissionResult,
  pushNetworkState,
  pushVoiceWakeup,
  pageTools,
  executePageTool,
};
notify('hostReady');
