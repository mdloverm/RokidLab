/*
 * Lab 的 dsh 插件 web 宿主运行时（2026-11-21）。
 *
 * dsh 插件 client 的协议（从 dsh-desktop-pet@0.2.0 / dsh-posterflow-ai@0.1.3 /
 * dsh-better-sidebar@0.32.1 三个真实包核对）：
 *   window.__ModuleLoader__.load({ id, factory: (require) => { … return {inject, apply} } })
 *   - factory 的 require 提供 react / react/jsx-runtime / react-dom / @deepseek-ai/* 宿主模块；
 *   - apply(ctx) 里 ctx.slots.inject(name, () => ctx.slots.register(def, Component)) 注册槽位；
 *     侧栏插件注册 `sidebar.panellist`（入口行）+ `main`（面板）等；
 *   - ctx.locale.register(ns, {zh, en}) 注册字典；ctx.settingsScope.bind({namespace})
 *     绑定设置作用域（getSnapshot / subscribe / set / unset）。
 *
 * Lab 宿主补齐的服务面：
 *   - react / react-dom：官方 UMD（assets 同目录）；react/jsx-runtime 本地垫片；
 *   - slots：槽位注册表，sidebar.* / main 渲染进 #root（panellist 行 → 点开 main 面板）；
 *   - locale：插件自带字典 + 设备语言；t() 缺键回退键名；
 *   - settingsScope：经 window.LabHost（Android JS Bridge）持久化到 SharedPreferences；
 *   - 其余 @deepseek-ai/* 宿主模块：可调用 stub（链式 + 注册簿捕获），吃下插件对
 *     桌面宿主专有服务（sidebarRight / conversation / modules …）的探测而不崩。
 *     ⚠️ stub 只是防崩垫片：每个都带 __dshEvidence=UNVERIFIED，并经 __dshDebug().stubEvidence
 *     上报（A0 证据纪律），不能当作 DSH 服务行为已验证。
 *
 * 2026-12-16（P1 客户端翻译扩面）：DSH Client API 的 8 个服务在 Lab 里分四档——
 *   - 真服务：slots / locale / theme / commands / tools / projection / settingsScope /
 *     configForms / **timer**（新增，6 个 helper 全实现）/ **layout**（新增，最小真实现）；
 *   - 降级（DEGRADED）：sessions —— 只有 Lab 扩展的只读 `list` store（Kotlin 灌入），
 *     契约的 8 个方法（retain/using/retainInfo/refreshProjections/search/fork/scope/binding）
 *     全部明确 reject；
 *   - 明确拒绝（UNSUPPORTED）：uiWorkspace / workspaces —— Lab 无工作区体系，任何成员
 *     访问得到「调用即 reject 的拒绝函数」，不再假装成功；
 *   - 未知 stub（UNVERIFIED）：其余任何未实现的桌面/宿主服务。
 * 事件：可真实发出 slots/changed（槽位变更）与 theme/change（Kotlin 派发的 CustomEvent 桥）；
 * locale/change（Lab 切语言会重建 WebView）与 connection/reset（Lab 无远端连接）没有触发
 * 时机，不伪造。
 */
(function () {
	"use strict";

	var bridge = window.LabHost || null;
	// overlay 模式（2026-11-22）：?mode=overlay 时宿主只渲染非 sidebar/main 槽——
	// 这正是"可点击桌宠插件"（dsh-codex-pet / deepseek-harness-pets 实测同款）的挂载形态：
	// 插件往页面挂 position:fixed 的宠物 div 自绘 + 自处理点击/拖拽，宿主只需提供
	// 透明全屏画布 + 触摸矩形上报（Android 侧按矩形决定事件给插件还是穿透到聊天页）。
	var OVERLAY_MODE = /(^|[?&])mode=overlay(&|$)/.test(location.search);
	// 配置模式（2026-12-15）：?mode=config 时只渲染插件的设置/配置槽（settings.*），
	// 供侧栏「点插件 → 配置页」使用（对齐 dsh 每个插件都有配置页面）。
	var CONFIG_MODE = /(^|[?&])mode=config(&|$)/.test(location.search);
	// 配置页宿主态（2026-12-15 重设计）：配置页跟随 Lab 当前主题——Kotlin 侧注入
	// 完整 --dsw-* 令牌（含内置冰蓝/丝绒）并在 theme/change 里给出 colorScheme；
	// 这里据此切 body[data-ds-dark-theme]（插件 CSS 的深/浅分支）与 color-scheme，
	// 不再无条件按 dsh 深色控制台渲染。
	if (CONFIG_MODE) {
		try {
			document.documentElement.classList.add("dsh-config-mode");
		} catch (e) { /*lab*/ }
		try {
			var applyConfigScheme = function (scheme) {
				var dark = scheme === "dark";
				try { document.documentElement.style.colorScheme = dark ? "dark" : "light"; } catch (e0) { /*lab*/ }
				if (!document.body) return;
				if (dark) document.body.setAttribute("data-ds-dark-theme", "");
				else document.body.removeAttribute("data-ds-dark-theme");
			};
			applyConfigScheme("light");
			document.addEventListener("theme/change", function (ev) {
				try {
					applyConfigScheme(ev && ev.detail && ev.detail.colorScheme);
				} catch (e1) { /*lab*/ }
			});
		} catch (e) { /*lab*/ }
		// 配置页问号说明（2026-12-16）：手机 WebView 没有 hover，插件的 tip-layer 只在
		// pointerover 显示、pointerdown 就隐藏，点问号永远看不到气泡。这里在捕获阶段补一条
		// click 兜底：只认问号元素 `.dsh-pet-cfg__q`（其余 `[data-tip]` 挂在保存按钮/头像格上，
		// 不能拦），点中时复用同 class（.pet-cfg-tip，插件 CSS 已定义外观）的气泡，按触发元素
		// 矩形摆位并夹回视口；点空白/滚动/4 秒后收起；阻止冒泡避免折叠卡标题被一起打开。
		try {
			var tapTipEl = null;
			var tapTipTimer = 0;
			var findTipTrigger = function (node) {
				var t = node;
				while (t && t !== document) {
					try {
						if (t.getAttribute && t.getAttribute("data-tip") &&
							t.classList && t.classList.contains("dsh-pet-cfg__q")) return t;
					} catch (e2) { /*lab*/ }
					t = t.parentNode;
				}
				return null;
			};
			var hideTapTip = function () {
				if (tapTipTimer) { clearTimeout(tapTipTimer); tapTipTimer = 0; }
				try { if (tapTipEl) tapTipEl.classList.remove("is-on"); } catch (e3) { /*lab*/ }
			};
			var showTapTip = function (trigger) {
				var text = "";
				try { text = trigger.getAttribute("data-tip") || ""; } catch (e4) { /*lab*/ }
				if (!text) return;
				if (!tapTipEl || tapTipEl.parentNode !== document.body) {
					var exist = document.querySelector(".pet-cfg-tip");
					if (exist) {
						tapTipEl = exist;
					} else {
						tapTipEl = document.createElement("div");
						tapTipEl.setAttribute("class", "pet-cfg-tip");
						tapTipEl.setAttribute("role", "tooltip");
						document.body.appendChild(tapTipEl);
					}
				}
				tapTipEl.textContent = text;
				tapTipEl.classList.remove("is-on");
				// 先归零量真实宽高，再按触发元素矩形摆位（优先下方，放不下翻到上方，再夹回视口）
				tapTipEl.style.left = "0px";
				tapTipEl.style.top = "0px";
				var w = tapTipEl.offsetWidth, h = tapTipEl.offsetHeight;
				var vw = window.innerWidth || document.documentElement.clientWidth || 360;
				var vh = window.innerHeight || document.documentElement.clientHeight || 640;
				var r = trigger.getBoundingClientRect();
				var x = r.left + r.width / 2 - w / 2;
				var y = r.bottom + 8;
				if (y + h > vh - 8) y = r.top - h - 8;
				if (y < 8) y = 8;
				if (x + w > vw - 8) x = vw - w - 8;
				if (x < 8) x = 8;
				tapTipEl.style.left = x + "px";
				tapTipEl.style.top = y + "px";
				tapTipEl.classList.add("is-on");
				if (tapTipTimer) clearTimeout(tapTipTimer);
				tapTipTimer = setTimeout(hideTapTip, 4000);
			};
			document.addEventListener("click", function (ev) {
				var trigger = findTipTrigger(ev.target);
				if (!trigger) { hideTapTip(); return; }
				try { ev.preventDefault(); ev.stopPropagation(); } catch (e5) { /*lab*/ }
				showTapTip(trigger);
			}, true);
			document.addEventListener("pointerdown", hideTapTip, true);
			document.addEventListener("scroll", hideTapTip, true);
		} catch (e) { /*lab*/ }
	}
	// B2（2026-11-24）：seat 模式——?seat=<槽名> 时只渲染槽名精确命中的注册条目。
	// 这是 Compose seat 桥的渲染半边：Compose 侧按占位信息把 WebView 挂进具名 seat
	// （conversation.input.dock 等），本页只画那一个洞的内容，其余槽不渲染。
	var SEAT_NAME = (function () {
		try {
			var m = location.search.match(/(^|[?&])seat=([^&]+)/);
			return m ? decodeURIComponent(m[2]) : null;
		} catch (e) { /*lab*/ return null; }
	})();
	/**
	 * 阶段 B（2026-11-25）：桌宠宿主端 fetch 垫片。
	 *
	 * 背景：dsh-pet 客户端 `fetch("/dsh-pet-7340/config")` 是**根相对路径**，在 file:// 页面
	 * 会解析成 `file:///dsh-pet-7340/config` 直接失败。宿主端跑在 127.0.0.1:<port>（proot
	 * 与宿主共享网络栈），Kotlin 把端口拼进 URL 传进来；这里把匹配 `/<插件>-<id>/` 的
	 * 相对请求改写成 `http://127.0.0.1:<port>/...`。
	 *
	 * 边界：① 端口缺失（宿主未装/启动失败）→ **不改写**，插件照旧失败可诊断，绝不伪冒数据；
	 * ② 幂等：window 全局 flag 守卫（host.js 顶层只跑一次，但 reload/复用以防重复包装）；
	 * ③ 只拦 `^/dsh-<name>-<digits>/` 形态（dsh 插件路由前缀），其他请求原样透传——
	 *    不做「所有相对路径都改写」这种会误伤插件自身资源加载的宽规则。
	 */
	var PROXY_PORT = (function () {
		try {
			var m = location.search.match(/(^|[?&])proxyPort=(\d{2,5})/);
			return m ? parseInt(m[2], 10) : null;
		} catch (e) { return null; }
	})();
	// ★ 2026-12-13 修复：安装条件从「有 proot 端口」放宽为「有 bridge 或 有端口」。
	//
	// 旧实现的整块 fetch 垫片（含下面三个**完全不碰 proot** 的接桥端点）都包在
	// `PROXY_PORT != null` 里，于是：
	//   - 有皮肤（jsPath）：Kotlin 侧 canLoad 要求端口就绪才 loadUrl ⇒ 垫片总能装上，能用；
	//   - 无皮肤、回落侧栏插件（skinId == null ⇒ proxyPort == null）：
	//     页面照常加载，但垫片**永不安装** ⇒ 右键菜单的余额/对话/碎碎念 100% 静默失效。
	// 而这三个端点的实现全在 Kotlin 侧（LabHost.queryBalanceJson / chatJson），
	// 与 proot 端口毫无关系 —— 端口只是"其余 dsh 请求要不要改写 URL"的条件。
	// 分界点很清楚：**路由改写**看端口，**能力接桥**看 bridge。
	if (!window.__dshHostProxyInstalled && (PROXY_PORT != null || bridge)) {
		window.__dshHostProxyInstalled = true;
		var nativeFetch = window.fetch ? window.fetch.bind(window) : null;
		// 端口缺失时为 null：dsh 原生请求原样透传（不改写），接桥端点照常接管。
		// 端口可延迟下发（2026-12-14 启动提速）：宿主页在 proot 启动期间就预载，宿主端口
		// 就绪后由 Kotlin 执行 `window.__labProxyPort = <port>` 再注入 client；所有路径
		// 必须**调用时**读端口，不能沿用页面加载时的静态快照。
		function labProxyBase() {
			var p = (typeof window.__labProxyPort === "number") ? window.__labProxyPort : PROXY_PORT;
			return (p !== null && p !== undefined && p > 0) ? "http://127.0.0.1:" + p : null;
		}

		// ── 异步桥（2026-12-14 真机「操作非常卡」修复）──────────────────────
		// JavaBridge 方法在 WebView **JS 线程上同步执行**：阻塞的 dshFetch / queryBalanceJson /
		// chatJson 会把整个页面冻结到 HTTP 返回——插件 /state 是 1s 长轮询（?since=&timeout=1000）
		// 且循环不断 ⇒ JS 线程几乎连续冻结 1s，rAF/事件/React 渲染全部停摆（操作卡、动画慢、
		// 显示慢）；余额/对话更久。Kotlin 侧新增 *Async(…, reqId)：后台线程做完后
		// evaluateJavascript 回调 window.__labBridgeDone(reqId, json)，这里用 Promise 接。
		// 老宿主/测试 bridge 没有异步方法时才退回同步实现（行为不变）。
		var labBridgeSeq = 0;
		var labBridgePending = {};
		window.__labBridgeDone = function (id, raw) {
			var cb = labBridgePending[id];
			if (!cb) return;
			delete labBridgePending[id];
			try { cb(raw); } catch (e) { /* 回调异常静默：不影响页面 */ }
		};
		/**
		 * 调 Kotlin 侧异步桥方法，返回 Promise<string>（原始 JSON 串）。
		 * @param asyncName dshFetchAsync | queryBalanceJsonAsync | chatJsonAsync
		 * @param syncArgs 同步退回时的位置参数（与 Kotlin 同步方法签名一致，不含 reqId）
		 */
		function labBridgeAsync(asyncName, syncArgs) {
			return new Promise(function (resolve, reject) {
				if (!bridge) { reject(new Error("[dsh-host] no bridge")); return; }
				var fn = null, syncFn = null;
				try {
					if (asyncName === "dshFetchAsync") {
						fn = bridge.dshFetchAsync || null;
						syncFn = function () { return bridge.dshFetch(syncArgs[0], syncArgs[1], syncArgs[2]); };
					} else if (asyncName === "queryBalanceJsonAsync") {
						fn = bridge.queryBalanceJsonAsync || null;
						syncFn = function () { return bridge.queryBalanceJson(); };
					} else if (asyncName === "chatJsonAsync") {
						fn = bridge.chatJsonAsync || null;
						syncFn = function () { return bridge.chatJson(syncArgs[0]); };
					}
				} catch (e) { fn = null; }
				if (typeof fn === "function") {
					var id = "lab" + (++labBridgeSeq);
					labBridgePending[id] = function (raw) { resolve(String(raw)); };
					try {
						if (asyncName === "dshFetchAsync") bridge.dshFetchAsync(syncArgs[0], syncArgs[1], syncArgs[2], id);
						else if (asyncName === "queryBalanceJsonAsync") bridge.queryBalanceJsonAsync(id);
						else bridge.chatJsonAsync(syncArgs[0], id);
					} catch (e) { delete labBridgePending[id]; reject(e); }
					return;
				}
				// 老宿主端（无 *Async）：退回同步方法，保持兼容
				try {
					if (!syncFn || typeof syncFn !== "function") throw new Error("[dsh-host] no bridge for " + asyncName);
					resolve(String(syncFn()));
				} catch (e) { reject(e); }
			});
		}
		/** bridge 是否具备任一给定方法（异步或同步）。 */
		function labHasBridge(/* names... */) {
			if (!bridge) return false;
			for (var i = 0; i < arguments.length; i++) {
				try { if (typeof bridge[arguments[i]] === "function") return true; } catch (e) { }
			}
			return false;
		}

		// ── 桌宠右键菜单接桥（2026-11-25）：/state.balance + /chat + /whisper ──
		// 独立宿主端 standalone.js 的 ctx 是空壳（llm.stream 抛「独立模式未接入模型」、
		// credentials.resolve 空），菜单三个功能天然不可用。这里在 fetch 垫片里把它们
		// 接管到 Lab bridge（queryBalanceJson/chatJson），key 与模型留在 Kotlin 主进程。
		// 🚨 不伪冒其余叶子：/state 仍先请求原生响应，只在它之上「归并覆盖」balance
		//    与 say；原生失败时降级为只含 Lab 数据的 state（workStatus/anim 等缺席，诚实）。
		var BALANCE_TTL_MS = 30000; // client 每秒轮询 /state，绝不每秒打余额 API
		// P2-E：失败不进 30s TTL，否则刚配好 key 仍显示 30s 前的失败；
		// 但也不能每秒打爆 API —— 失败后短退避，到期立刻重试。
		var BALANCE_FAIL_RETRY_MS = 3000;
		if (!window.__labDshBalance) window.__labDshBalance = { counter: 0, data: null, at: 0, failAt: 0 };
		if (!window.__labDshSay) window.__labDshSay = {};
		if (typeof window.__labDshCounter !== "number") window.__labDshCounter = 0;
		function labNextCounter() { return ++window.__labDshCounter; }
		function labPetId(url) {
			try {
				var m = String(url).match(/[?&]pet=([^&]+)/);
				return m ? decodeURIComponent(m[1]) : "lab";
			} catch (e) { return "lab"; }
		}
		function labFailBalance(reason) {
			return { ok: false, provider: "lab", reason: reason || "fetch-error" };
		}
		function labResp(json) {
			return { ok: true, json: function () { return Promise.resolve(json); } };
		}
		function labCallChatAsync(reqJson) {
			if (!labHasBridge("chatJson", "chatJsonAsync")) {
				return Promise.resolve({ ok: false, reason: "config-error" });
			}
			return labBridgeAsync("chatJsonAsync", [reqJson]).then(function (raw) {
				try {
					var o = JSON.parse(String(raw));
					return o && typeof o === "object" ? o : { ok: false, reason: "generate-error" };
				} catch (e) { return { ok: false, reason: "generate-error" }; }
			}, function () { return { ok: false, reason: "generate-error" }; });
		}
		function labQueueSay(petId, reply) {
			window.__labDshSay[petId || "lab"] = {
				counter: labNextCounter(),
				data: { text: String(reply) }
			};
		}
		function labHandleState(raw, rewritten, init) {
			var cache = window.__labDshBalance;
			var now = Date.now();
			var needRefresh = (!cache.data || (now - cache.at) > BALANCE_TTL_MS) &&
				(now - (cache.failAt || 0)) > BALANCE_FAIL_RETRY_MS;
			var balancePromise;
			if (needRefresh && labHasBridge("queryBalanceJson", "queryBalanceJsonAsync")) {
				balancePromise = labBridgeAsync("queryBalanceJsonAsync", []).then(function (raw) {
					try {
						var parsed = JSON.parse(String(raw));
						return parsed && typeof parsed === "object" ? parsed : labFailBalance("fetch-error");
					} catch (e) { return labFailBalance("fetch-error"); }
				}, function () { return labFailBalance("fetch-error"); });
			} else {
				balancePromise = Promise.resolve(cache.data || labFailBalance("unsupported"));
			}
			return balancePromise.then(function (balanceData) {
				if (needRefresh) {
					var ok = balanceData && balanceData.ok !== false;
					if (ok) {
						cache.data = balanceData;
						cache.at = Date.now();
						cache.failAt = 0;
					} else {
						// 失败只记退避时间戳，不污染成功缓存；下一次轮询到点立刻重试。
						cache.failAt = Date.now();
					}
					// counter 仍推进，保证 UI 能观察到本轮查询已发生。
					cache.counter = labNextCounter();
				}
				function merge(nativeJson) {
					var json = nativeJson && typeof nativeJson === "object" ? nativeJson : {};
					json.sections = json.sections && typeof json.sections === "object" ? json.sections : {};
					json.pets = json.pets && typeof json.pets === "object" ? json.pets : {};
					json.sections.balance = { counter: cache.counter, data: balanceData };
					var says = window.__labDshSay;
					for (var pid in says) {
						if (!Object.prototype.hasOwnProperty.call(says, pid)) continue;
						if (!json.pets[pid] || typeof json.pets[pid] !== "object") json.pets[pid] = {};
						json.pets[pid].say = says[pid];
					}
					return json;
				}
			// 有端口时 /state 与 /config 必须走同一条原生代理：standalone 0.4.x 的
			// Origin 门禁是路由分发前的全局闸，publicRead 也拦；浏览器 fetch 带
			// Origin: null ⇒ 必 403，这里静默 merge(null) 会丢掉全部原生叶子。
			var nativePromise;
			var proxyBase = labProxyBase();
			if (proxyBase != null && labHasBridge("dshFetch", "dshFetchAsync")) {
				nativePromise = labHandleProxy(raw, init).then(function (res) {
					return res && res.json ? res.json() : null;
				});
			} else if (nativeFetch && proxyBase != null) {
				// 老宿主端没有 dshFetch 时保留原路径（向后兼容），不伪冒数据。
				nativePromise = nativeFetch(rewritten, init).then(function (res) {
					return res && res.json ? res.json() : null;
				});
			} else {
				// 端口缺失（无皮肤的侧栏插件路径）：原生 /state 不可达，
				// 直接用只含 Lab 数据的 state —— 与"原生请求失败"降级同一条路径。
				nativePromise = Promise.resolve(null);
			}
			return nativePromise.then(
				function (j) { return labResp(merge(j)); },
				function () { return labResp(merge(null)); }
			);
			});
		}
		function labHandleChat(rewritten, input, init, whisper) {
			var petId = labPetId(typeof input === "string" ? input : (input && input.url) || "");
			var text = "";
			if (!whisper && init && init.body) {
				try { text = String(JSON.parse(init.body).text || ""); } catch (e) { }
			}
			return labCallChatAsync(JSON.stringify({ text: text, whisper: whisper === true })).then(function (r) {
				if (!r || r.ok !== true) {
					return labResp({ ok: false, reason: (r && r.reason) || "generate-error" });
				}
				labQueueSay(petId, r.reply || "");
				return labResp({ ok: true });
			});
		}

		// ── 原生代理（2026-12-13）：绕过 standalone 0.4.x 的 Origin 门禁 ──
		//
		// 🚨 真机现场（dsh-pet@0.4.13）：`[dsh-pet] 配置加载失败 Error: config HTTP 403`，
		// 宿主端日志显示 403 = "不允许跨站请求"。根因在 standalone.js 的 authorize()：
		//     const fileOrigin = allowFileOrigin && (origin === "null" || ...);
		//     if (!fileOrigin && (origin !== void 0 && origin !== "http://"+host || ...)) 403
		// 我们是 file:// 页面，Chromium 给跨源请求强制加 `Origin: null`，而 config 路由
		// 用的是默认 `allowFileOrigin = false` ⇒ 永远过不去。注意 config 本身其实是
		// publicRead（GET 且匹配 /^\/dsh-pet-\d+\//），**本该放行**——是 Origin 门禁先把它拦了。
		// 浏览器里改不掉 Origin（forbidden header），所以只能不过浏览器：转给 Kotlin 用
		// HttpURLConnection 直连回环 —— 原生请求不带 Origin / Sec-Fetch-*，两步都能过。
		// 顺带的好处：图片（/pic /thumb /font）与 JSON 走同一条通道，不再受 CORS 影响。
		function labBase64ToBytes(b64) {
			var bin = atob(b64 || "");
			var bytes = new Uint8Array(bin.length);
			for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
			return bytes;
		}
		function labHandleProxy(raw, init) {
			var method = (init && init.method) || "GET";
			var body = (init && typeof init.body === "string") ? init.body : "";
			var proxyBase = labProxyBase();
			if (proxyBase == null) {
				return Promise.reject(new Error("[dsh-host] proxy port not ready"));
			}
			// 必须异步：同步 bridge.dshFetch 会把 JS 线程冻结到 HTTP 返回（/state 长轮询 1s）。
			return labBridgeAsync("dshFetchAsync", [proxyBase + raw, method, body]).then(function (rawOut) {
				var out;
				try {
					out = JSON.parse(String(rawOut));
				} catch (e) {
					throw new Error("[dsh-host] proxy failed: " + e);
				}
				if (!out || out.ok !== true) {
					throw new Error("[dsh-host] " + ((out && out.error) || "proxy error"));
				}
				var headers = { "content-type": out.contentType || "application/octet-stream" };
				return new Response(labBase64ToBytes(out.bodyBase64), {
					status: out.status || 200,
					headers: headers
				});
			});
		}

		/**
		 * 通用化 AI 请求判定（2026-12-13）：不预知名，按语义路由。
		 *
		 * 硬编码 /chat /whisper 只对 dsh-pet 系列生效——其他桌宠插件可能命名为 /prompt /generate
		 * /react 等。统一规则：只要是 POST 请求，method 不是 GET/HEAD/OPTIONS，且请求体含 text /
		 * prompt / message 字段（模型生成回复的典型形态），就路由到 chatJson 桥接端点。
		 *
		 * whisper 特判：body 里带 whisper:true / speak:true → 走碎碎念分支。
		 * GET /state 单独处理（余额归并），其余一律不拦截（保持原生/代理链路）。
		 */
		function isAiGeneratePost(raw, init) {
			if (!init) return false;
			var method = (init.method || "GET").toUpperCase();
			if (method === "GET" || method === "HEAD" || method === "OPTIONS") return false;
			var body = typeof init.body === "string" ? init.body : "";
			// 空 body 也可能是 AI 请求（dsh-pet 的 /whisper 就是 POST + 空 body，URL 本身=语义）
			if (!body) {
				// URL 端点名暗示 AI 语义：whisper/prompt/generate/speak/chat 等
				var pathMatch = raw.match(/^\/dsh-[^/]+-[0-9]+\/([^/?#]+)/);
				var ep = pathMatch ? pathMatch[1].toLowerCase() : "";
				var urlAiEndpoints = ["whisper", "prompt", "generate", "speak", "chat", "react", "action", "reply", "respond"];
				if (ep && urlAiEndpoints.indexOf(ep) >= 0) return true;
				// 或者 URL 查询串带 whisper=1 / speak=1
				if (/(?:^|[?&])whisper(?:=1|=true|=yes)?(?:[&]|$)/i.test(raw)) return true;
				if (/(?:^|[?&])speak(?:=1|=true|=yes)?(?:[&]|$)/i.test(raw)) return true;
				return false;
			}
			var parsed;
			try { parsed = JSON.parse(body); } catch (e) { return false; }
			if (!parsed || typeof parsed !== "object") return false;
			// 典型生成回复字段：text / prompt / message（不区分大小写，trim 后非空）
			var keys = ["text", "prompt", "message", "query", "input"];
			for (var i = 0; i < keys.length; i++) {
				var v = parsed[keys[i]];
				if (typeof v === "string" && v.trim().length > 0) return true;
			}
			return false;
		}
		function isWhisperRequest(raw, init) {
			var body = init && typeof init.body === "string" ? init.body : "";
			// 1) body 明确标 whisper:true / speak:true
			if (body) {
				try {
					var p = JSON.parse(body);
					if (p && (p.whisper === true || p.speak === true)) return true;
				} catch (e) { }
			}
			// 2) URL 端点名本身就是 whisper/speak
			var pathMatch = raw.match(/^\/dsh-[^/]+-[0-9]+\/([^/?#]+)/);
			var ep = pathMatch ? pathMatch[1].toLowerCase() : "";
			if (ep === "whisper" || ep === "speak") return true;
			// 3) URL 查询串带 whisper=1 / speak=1
			if (/(?:^|[?&])whisper(?:=1|=true|=yes)?(?:[&]|$)/i.test(raw)) return true;
			if (/(?:^|[?&])speak(?:=1|=true|=yes)?(?:[&]|$)/i.test(raw)) return true;
			return false;
		}

		window.fetch = function (input, init) {
			var raw = typeof input === "string" ? input : (input && input.url) || "";
			var isDsh = /^\/dsh-[^/]+-[0-9]+\//.test(raw);
			var hostProxyBase = labProxyBase();
			// AI 相关端点只在有 bridge 时拦截；无 bridge 一律透传原生（fail-closed，不伪冒）。
			// ⚠️ 这些分支**不要求 hostProxyBase**：实现全在 Kotlin 侧，
			// 与 proot 端口无关（无皮肤的侧栏插件路径也能用）。
			if (isDsh && labHasBridge("chatJson", "chatJsonAsync")) {
				// ① 硬编码 /state（余额归并 + say 回灌）——只有 dsh-pet 系列调这个端点，通用模式未出现过。
				if (/^\/dsh-[^/]+-[0-9]+\/state(?:[?&#]|$)/.test(raw)) {
					return labHandleState(raw, hostProxyBase == null ? raw : hostProxyBase + raw, init);
				}
				// ② 通用化 AI 生成路由：按 method+body 字段判定，不硬编码端点名。
				if (isAiGeneratePost(raw, init)) {
					var whisper = isWhisperRequest(raw, init);
					return labHandleChat(hostProxyBase == null ? raw : hostProxyBase + raw, input, init, whisper);
				}
			}
			// 其余 dsh 请求：有端口就交给原生代理（不带 Origin，绕开 0.4.x 门禁）。
			// 无端口 ⇒ 原样透传，插件照旧失败但可诊断（不伪冒数据）。
			if (isDsh && hostProxyBase != null && labHasBridge("dshFetch", "dshFetchAsync")) {
				return labHandleProxy(raw, init);
			}
			var rewritten = (isDsh && hostProxyBase != null) ? hostProxyBase + raw : raw;
			if (rewritten === raw) {
				return nativeFetch
					? nativeFetch(input, init)
					: Promise.reject(new Error("[dsh-host] no native fetch"));
			}
			var next = typeof input === "string" ? rewritten : new Request(rewritten, input);
			return nativeFetch
				? nativeFetch(next, init)
				: Promise.reject(new Error("[dsh-host] no native fetch"));
		};
	}
	var LANG = "zh";
	var FALLBACK_TEXT = "This plugin registered no renderable panel.";
	var BACK_LABEL = "Back";
	var CONFIG_EMPTY_TEXT = "This plugin has no configurable settings.";
	try {
		if (bridge) {
			if (String(bridge.lang() || "").indexOf("en") === 0) LANG = "en";
			FALLBACK_TEXT = String(bridge.pluginFallbackText() || FALLBACK_TEXT);
			BACK_LABEL = String(bridge.pluginBackLabel() || BACK_LABEL);
			if (typeof bridge.pluginConfigEmptyText === "function") {
				CONFIG_EMPTY_TEXT = String(bridge.pluginConfigEmptyText() || CONFIG_EMPTY_TEXT);
			}
		}
	} catch (e) { /* bridge 缺席时用英文兜底 */ }

	// ── locale ────────────────────────────────────────────────
	var dictionaries = {}; // ns → {zh:{…}, en:{…}}
	var localeSnapshot = { lang: LANG, locale: LANG, t: function (key) { return locale.t(key); } };
	var localeListeners = []; // locale.subscribe：字典变更通知（dsh-better-sidebar 的 lazy 集成用）
	function notifyLocale() {
		localeListeners.slice().forEach(function (l) { try { l(); } catch (e) { } });
	}
	/**
	 * 可调用 locale（2026-11-25 真机兼容性修正）：dsh-pet 系插件期望
	 * `ctx.locale.bind(NS)` 得到 t(key)——即 locale 本体是 (ns, key) 函数。
	 * 函数体保持 (ns, key) 签名；对象 API（register/t/subscribe/getSnapshot）
	 * 全部挂在函数属性上，老插件（对象用法）与内部引用不受影响。
	 */
	var locale = function (ns, key) { return locale.t(key, ns); };
	/**
	 * ⚠️ 必须自定义 bind（2026-11-25 真机修正）：locale 是函数后，`locale.bind(NS)`
	 * 会命中 Function.prototype.bind（它绑 this、不绑首参），dsh-pet 系插件写的是
	 * `const t = ctx.locale.bind(NS)`，真 dsh 的 bind 是柯里化——返回 (key)=>译文。
	 * 不覆盖则 t(key) 变成 locale(key, undefined) → 返回 undefined → 调用方 .replace 崩。
	 */
	locale.bind = function (ns) {
		return function (key) { return locale.t(key, ns); };
	};
	locale.register = function (ns, dict) {
		dictionaries[ns] = dict || {};
		notifyLocale();
		return Promise.resolve();
	};
	/** 快照 store 形状（dsh-better-sidebar attachLocale(ctx.locale) 后探测 getSnapshot().active）。 */
	locale.getSnapshot = function () { return localeSnapshot; };
	/** 字典变更订阅（返回退订函数）；插件常用它做懒重译。 */
	locale.subscribe = function (cb) {
		if (typeof cb !== "function") return function () { };
		localeListeners.push(cb);
		return function () {
			var i = localeListeners.indexOf(cb);
			if (i >= 0) localeListeners.splice(i, 1);
		};
	};
	/** 插件 t()：先查指定 ns（槽位 def.locale），再全局扫（插件常把公共键并进自己 ns）。 */
	locale.t = function (key, ns) {
		var order = [];
		if (ns && dictionaries[ns]) order.push(dictionaries[ns]);
		for (var n in dictionaries) if (dictionaries[n] !== order[0]) order.push(dictionaries[n]);
		for (var i = 0; i < order.length; i++) {
			var d = order[i];
			var v = (d[LANG] && d[LANG][key] !== undefined) ? d[LANG][key]
				: (d[LANG === "zh" ? "en" : "zh"] || {})[key];
			if (v !== undefined) return v;
		}
		return key;
	};

	// ── settingsScope（经 Android Bridge 持久化）────────────────
	var settingsCache = {};
	function readSettings(ns) {
		if (settingsCache[ns] === undefined) {
			var raw = null;
			try { raw = bridge ? bridge.getSetting(String(ns)) : null; } catch (e) { }
			try { settingsCache[ns] = raw ? JSON.parse(raw) : {}; } catch (e) { settingsCache[ns] = {}; }
			if (!settingsCache[ns] || typeof settingsCache[ns] !== "object") settingsCache[ns] = {};
		}
		return settingsCache[ns];
	}
	var scopeListeners = [];
	function notifyScope() {
		scopeListeners.slice().forEach(function (l) { try { l(); } catch (e) { } });
	}
	var settingsScope = {
		bind: function (opts) {
			var ns = (opts && opts.namespace) ? String(opts.namespace) : "default";
			return {
				namespace: ns,
				getSnapshot: function () {
					return { status: "ready", writable: true, value: readSettings(ns), user: readSettings(ns) };
				},
				subscribe: function (cb) {
					scopeListeners.push(cb);
					return function () {
						var i = scopeListeners.indexOf(cb);
						if (i >= 0) scopeListeners.splice(i, 1);
					};
				},
				set: function (field, value) {
					readSettings(ns)[field] = value;
					try {
						if (bridge) bridge.setSetting(ns, String(field), JSON.stringify(value === undefined ? null : value));
					} catch (e) { }
					notifyScope();
					// dsh-desktop-pet 协议：petAction 是宠物导入请求（importFolder / importPetdex）。
					// Lab 没有文件夹选择器和 Petdex 通道，宿主若不回应，卡片的 importing 状态会
					// 永远挂起；按约定回写 importResult{ok:false,code:"no-folder-picker"} 让状态收敛
					// （卡片把这个 code 翻译成"请手动复制宠物文件夹"的提示）。
					if (field === "petAction" && value && typeof value === "object" && value.requestId) {
						setTimeout(function () {
							var doc = readSettings(ns);
							doc.importResult = { ok: false, code: "no-folder-picker", requestId: value.requestId, petId: null };
							try {
								if (bridge) bridge.setSetting(ns, "importResult", JSON.stringify(doc.importResult));
							} catch (e2) { }
							delete doc.petAction;
							try { if (bridge) bridge.unsetSetting(ns, "petAction"); } catch (e2) { }
							notifyScope();
						}, 0);
					}
					// 2026-12-16 真机修复：官方 ConfigForm.set 契约解析为 boolean（成功 true）。
					// 返回 undefined 会让 dsh-theme-eva 等插件判定写入失败并把内存态回滚——
					// 真机上「开关点了没反应 / 皮肤选项弹回原值」（prefs 其实已落盘）根因在此。
					return Promise.resolve(true);
				},
				unset: function (field) {
					delete readSettings(ns)[field];
					try { if (bridge) bridge.unsetSetting(ns, String(field)); } catch (e) { }
					notifyScope();
					return Promise.resolve(true);
				}
			};
		}
	};

	// ── 槽位注册表 ────────────────────────────────────────────
	var registry = []; // { def, Component }
	var activePluginId = null; // 当前插件 id（load 时设，槽位上报带出去）
	var lastSlotsJson = ""; // 上报去重：内容没变不重复跨桥
	/** B2：槽位注册面全量上报（report-all）。scheduleRender 是所有注册表变更
	 *  （register / dispose / 重载回收 / load 失败）的唯一汇聚点，挂在这里保证
	 *  任何变更路径都会触发一次上报；内容去重防跨桥刷屏。 */
	// whileServed 的观察者表（C：settings 槽驱动的 served 判定，见 configFormsService）
	var servedWatchers = []; // { namespaces: [], register, off }
	function notifySlots() {
		var names = [];
		var meta = {};
		for (var i = 0; i < registry.length; i++) {
			var r = registry[i];
			var n = slotName(r);
			names.push(n);
			// 第十二批（2026-11-24）：带参声明的槽要上报声明元信息。
			// 目前只有 conversation.chat.markdown.fence 需要（它声明"接管哪种语言的代码块"）——
			// Lab 无法执行插件的判断函数，只能读静态声明；没声明语言就一个块都不接管（fail-closed）。
			if (n === "conversation.chat.markdown.fence" && r.def) {
				var langs = [];
				var one = r.def.language || r.def.lang;
				if (typeof one === "string" && one.trim()) langs.push(one.trim());
				if (Array.isArray(r.def.languages)) {
					r.def.languages.forEach(function (v) {
						if (typeof v === "string" && v.trim()) langs.push(v.trim());
					});
				}
				if (langs.length) meta[n] = { languages: langs };
			}
		}
		var json = JSON.stringify({ pluginId: activePluginId || "", slots: names, slotMeta: meta });
		if (json === lastSlotsJson) return;
		lastSlotsJson = json;
		// slots/changed（P1，2026-12-16）：DSH Client EVENT_API 的官方事件名。与 report-all 同一
		// 去重点（槽位确实变了才发），插件可经 ctx.on('slots/changed') 收——不再只有 Kotlin 台账。
		try {
			if (typeof window.__dshEmitEvent === "function") {
				window.__dshEmitEvent("slots/changed", { slots: names, slotMeta: meta });
			}
		} catch (e) { /*lab*/ }
		if (!bridge || typeof bridge.onSlotsChanged !== "function") return;
		try { bridge.onSlotsChanged(json); } catch (e) { /*lab*/ }
		// 槽位变了 ⇒ settings 槽的有无可能变了 ⇒ whileServed 重新求值
		syncServedWatchers();
	}
	var slots = {
		register: function (def, Component) {
			registry.push({ def: def || {}, Component: Component });
			scheduleRender();
			var entry = registry[registry.length - 1];
			return {
				dispose: function () {
					var i = registry.indexOf(entry);
					if (i >= 0) registry.splice(i, 1);
					scheduleRender();
				}
			};
		},
		/**
		 * dsh 语义：factory 在槽位可用时调用完成注册。
		 * 两种形态都兼容（2026-11-25 真机修正）：
		 * ① 普通函数 `() => ctx.slots.register(def, C)` —— 返回句柄；
		 * ② generator `function* () { yield ctx.slots.register(...) }`（dsh-pet 系）
		 *    —— 调用 generator 只产对象不执行 body，必须迭代驱动，yield 出的
		 *    注册句柄全部收集为 disposer，卸载时统一回收。
		 */
		inject: function (name, factory) {
			var disposers = [];
			try {
				var result = factory();
				if (result && typeof result.next === "function") {
					var step;
					while (!(step = result.next()).done) {
						var v = step.value;
						if (v && typeof v.dispose === "function") disposers.push(v);
					}
				} else if (result && typeof result.dispose === "function") {
					disposers.push(result);
				}
			} catch (e) { hostError("slots.inject(" + name + ")", e); }
			return {
				dispose: function () {
					disposers.slice().forEach(function (d) { try { d.dispose(); } catch (e) { } });
				}
			};
		}
	};

	// ── 宿主服务 stub（桌面专有服务的替身）──────────────────────
	var stubs = {}; // name → stub
	// C1（2026-11-24）：服务面台账——本 WebView 里插件「提供了什么 / 取用了什么 / 哪些落到了
	// stub」。report-all 上报给 Kotlin（DshServiceBus 与 PluginServiceRegistry 合并成同一
	// 诊断视图）。此前两套服务面互不知情，诊断口只能看到半边。
	var providedServiceNames = {};  // name → true（ctx.provide 成功发布）
	var consumedServiceNames = {};  // name → true（ctx.get / ctx.inject 真实命中）
	var stubServiceNames = {};      // name → true（未知服务 → 防崩垫片）
	// P1（2026-12-16）：明确拒绝的服务（Lab 体系里根本没有这个东西，不是「没验证」）。
	// 与 stub 的区别：stub 是「不知道、先兜住不崩」，拒绝是「知道 DSH 有、Lab 明确不给」。
	var refusedServiceNames = {};   // name → true（UNSUPPORTED）
	var lastServicesJson = "";
	function notifyServices() {
		if (!bridge || typeof bridge.onServicesChanged !== "function") return;
		var json = JSON.stringify({
			pluginId: activePluginId || "",
			provided: Object.keys(providedServiceNames),
			consumed: Object.keys(consumedServiceNames),
			stubs: Object.keys(stubServiceNames),
			// DSH Client API 明确拒绝的服务（Kotlin 台账 Kind.UNSUPPORTED）
			unsupported: Object.keys(refusedServiceNames)
		});
		if (json === lastServicesJson) return;
		lastServicesJson = json;
		try { bridge.onServicesChanged(json); } catch (e) { /*lab*/ }
	}
	var stubEvidence = []; // [{ name, level, source, note }]
	/** [level] 默认 UNVERIFIED；Lab 已知但只做了降级实现的服务传 "DEGRADED"（见 sessions）。 */
	function recordStubEvidence(name, note, level) {
		var rec = {
			name: String(name),
			level: level || "UNVERIFIED",
			source: level === "DEGRADED" ? "lab-host-degraded" : "lab-host-stub",
			note: note || "No DSH runtime probe; Lab placeholder only, behaviour unverified."
		};
		stubEvidence.push(rec);
		stubServiceNames[String(name)] = true;
		notifyServices();
		try {
			console.warn("[dsh-host][" + rec.level + "] service " + rec.name + ": " + rec.note);
		} catch (e) { /* console 缺席不影响插件 */ }
		return rec;
	}

	// ── 明确拒绝的客户端服务（P1，2026-12-16）────────────────────
	// DSH Client API 目录（api-catalog.ts SERVICE_API）里 Lab **根本没有承载物**的服务：
	// 不是「没实现」，是「Lab 的体系里不存在这个东西」。返回「拒绝代理」——访问任何成员
	// 得到同一个拒绝函数，调用它返回 rejected Promise（并带 __dshUnsupported = true）。
	// 旧实现让这些服务落到「万能可调用 stub」：调用假装成功、返回链式 stub，插件以为
	// 工作区建好了 / 会话打开了，实际什么都没发生——属于静默假成功，必须停掉。
	var REFUSED_SERVICES = {
		uiWorkspace: "Lab 没有工作区 / 多会话视图（会话 UI 在 Compose 层，WebView 插件拿不到工作区数据）",
		workspaces: "Lab 没有工作区注册表（DSH 的 Workspace = 本地磁盘目录 + 会话分组）"
	};
	var refusedEvidence = []; // [{ name, level, source, note }]
	var refusedStubs = {};    // name → 拒绝代理
	function baseServiceName(name) {
		return String(name).replace(/^(ctx\.|module:)/, "");
	}
	function refusedServiceFor(name, reason) {
		var key = String(name);
		if (refusedStubs[key]) return refusedStubs[key];
		var rec = {
			name: key,
			level: "UNSUPPORTED",
			source: "lab-host-refused",
			note: reason || "not supported in Lab"
		};
		refusedEvidence.push(rec);
		refusedServiceNames[key] = true;
		notifyServices();
		try {
			console.warn("[dsh-host][UNSUPPORTED] service " + key + ": " + rec.note);
		} catch (e) { /* console 缺席不影响插件 */ }
		function refuse() {
			return Promise.reject(new Error(
				"[dsh-host] service '" + key + "' is not available in Lab: " + rec.note));
		}
		var proxy = new Proxy(refuse, {
			get: function (t, prop) {
				if (typeof prop === "symbol" || prop === "then") return undefined;
				if (prop === "__dshUnsupported") return true;
				if (prop === "__dshEvidence") return rec;
				return proxy; // 任意成员（方法）都是同一个拒绝函数
			}
		});
		refusedStubs[key] = proxy;
		return proxy;
	}

	// sessions 契约（api-catalog SERVICE_API "sessions"）的 8 个方法名：Lab 只有 `list` 只读面
	// （Lab 自己的扩展，契约里没有），契约 8 个方法全部明确 reject
	// （未列名的属性保持 undefined，不改成「看起来存在」的函数）。
	var SESSIONS_DENIED_METHODS = ["retain", "using", "retainInfo", "refreshProjections", "search", "fork", "scope", "binding"];

	function hasComponentish(o) {
		return ["component", "Component", "render", "view", "content", "body"].some(function (k) {
			return typeof o[k] === "function";
		});
	}
	function serviceStubFor(name) {
		// ① 明确拒绝表（uiWorkspace / workspaces）：先于一切 stub 判定
		var rawName = baseServiceName(name);
		if (Object.prototype.hasOwnProperty.call(REFUSED_SERVICES, rawName)) {
			return refusedServiceFor(rawName, REFUSED_SERVICES[rawName]);
		}
		// sessions 特例（2026-11-22，实测自 dsh-codex-pet 的 agent 状态消费）：
		// 插件经 require/inject("sessions").list（或 ctx.sessions.list）拿快照 store，
		// 消费字段 ids/byId[].running/pendingInteraction + jobsBySession[].status——
		// 宿主把 Lab 的 AI 状态（发送中/失败）灌进这个 store，插件宠物即对 AI 轮次
		// 播 working/failed/waiting/得意 动画（dsh 桌面同源机制）。
		// 2026-12-16（P1）：整服务从「UNVERIFIED stub」改标 **DEGRADED**——list 读面是
		// Lab 真灌的（Kotlin 轮询）；契约的 8 个方法（retain/using/search/fork…）Lab
		// 没有，一律返回**明确 reject** 的函数，不再给万能 stub 假装成功。
		var shortName = String(name);
		if (shortName === "sessions" || /(^|\.)sessions$/.test(shortName)) {
			if (!stubs["sessions"]) {
				var sessionsEvidence = recordStubEvidence(
					"sessions",
					"Lab fills a read-only `list` store only (running/pendingInteraction/jobsBySession); " +
					"other DSH sessions methods (retain/using/search/fork/scope/binding) reject in Lab.",
					"DEGRADED"
				);
				var denySession = function (method) {
					return function () {
						return Promise.reject(new Error(
							"[dsh-host] sessions." + method + " is not supported in Lab (only sessions.list, read-only)"));
					};
				};
				stubs["sessions"] = new Proxy(function () {}, {
					get: function (t, prop) {
						if (typeof prop === "symbol") return undefined;
						if (prop === "__dshEvidence") return sessionsEvidence;
						if (prop === "__dshDegraded") return true;
						if (prop === "list") return window.__dshSessionsStore;
						if (SESSIONS_DENIED_METHODS.indexOf(String(prop)) >= 0) return denySession(String(prop));
						return undefined;
					}
				});
			}
			return stubs["sessions"];
		}
		if (stubs[name]) return stubs[name];
		var evidence = recordStubEvidence(name);
		var captured = [];
		var fn = function () {
			for (var i = 0; i < arguments.length; i++) {
				var a = arguments[i];
				if (a && typeof a === "object" && hasComponentish(a)) captured.push(a);
			}
			scheduleRender();
			return fn;
		};
		// 语义默认面（真机插件对桌面宿主服务的形状探测，实测自 dsh-better-sidebar）：
		// - getSnapshot()：稳定空快照（useSyncExternalStore 要求引用稳定）；
		// - subscribe()：返回退订函数；
		// - 数组方法：guide().map(...) 这类列表消费不炸。
		// 2026-12-15 真机修正：dsh-pet 配置页对 shortcuts.catalog 调
		// getSnapshot().find(...)（期望数组），纯对象快照会抛 find is not a function。
		// 用空数组兼作快照：数组方法齐全，byId/items/list/status 挂在数组上保持兼容。
		var snapshot = [];
		snapshot.byId = {};
		snapshot.items = snapshot;
		snapshot.list = snapshot;
		snapshot.status = "ready";
		snapshot.writable = false;
		fn.getSnapshot = function () { return snapshot; };
		fn.subscribe = function (cb) { return function () { }; };
		["map", "filter", "forEach", "find", "findIndex", "some", "every", "reduce", "slice", "concat"]
			.forEach(function (m) {
				fn[m] = function (cb) {
					var arr = captured.slice();
					return arr[m](cb);
				};
			});
		var proxy = new Proxy(fn, {
			get: function (t, prop) {
				if (typeof prop === "symbol" || prop === "then") return undefined;
				if (prop === "__dshCaptured") return captured;
				if (prop === "__dshEvidence") return evidence;
				if (t[prop] === undefined) t[prop] = fn; // 其余方法/属性都是同一个可捕获 stub
				return t[prop];
			}
		});
		stubs[name] = proxy;
		return proxy;
	}

	// ── 真服务：ctx.theme（C2，2026-11-24）──────────────────────
	// 官方契约（ui-theme/src/client/index.ts）：getTheme / setTheme / register /
	// overrideTokens / exportInspectTokens，disposer 语义由返回函数承担。
	// 🚨 真相源只在 Kotlin（DshThemeTokens.Registry）：本处**只转发**，不做内存版——
	// 否则插件读到的主题会与用户看到的主题各说各话（双真相）。无 bridge = 服务缺席
	// （返回 undefined 由调用方判定），绝不伪造空注册表。
	var themeService = (function () {
		function hasBridge() {
			return !!bridge && typeof bridge.themeGet === "function";
		}
		function fail(where, msg) {
			hostError("theme." + where, new Error(String(msg)));
			throw new Error(String(msg));
		}
		// 配置模式（2026-12-16 真机修复）：theme 服务沙箱化。dsh-theme-eva 这类主题 client
		// 在 apply/mount 时会 register 自己的 token 主题并 setTheme 预览——若转发到 Kotlin
		// 全局 registry，打开配置页就会改整个 App 的主题令牌（且页面销毁不回收，下次再 register
		// 撞 "already registered" 死循环刷屏）。配置页只需要页面内自洽：登记本地主题表、
		// getTheme 合并本地偏好，让插件自己的自愈/预览逻辑跑通，不写全局。
		var localThemes = {}; // CONFIG_MODE：页面内虚拟主题 id
		var localPref = null;
		return {
			getTheme: function () {
				if (!hasBridge()) return undefined;
				try {
					var raw = bridge.themeGet();
					var snap = raw ? JSON.parse(String(raw)) : undefined;
					if (CONFIG_MODE && snap) {
						var ids = Object.prototype.toString.call(snap.themes) === "[object Array]" ? snap.themes.slice() : [];
						for (var lid in localThemes) {
							if (localThemes.hasOwnProperty(lid) && ids.indexOf(lid) < 0) ids.push(lid);
						}
						snap.themes = ids;
						if (localPref !== null) snap.preference = localPref;
					}
					return snap;
				} catch (e) { /*lab*/ return undefined; }
			},
			setTheme: function (id) {
				if (CONFIG_MODE) {
					// 页面内切换预览主题（不写全局 registry）；未知 id 仍按官方语义抛错
					var sid = String(id);
					if (sid !== "system" && !localThemes[sid]) fail("setTheme", "theme \"" + sid + "\" is not registered");
					localPref = sid;
					return;
				}
				if (!hasBridge()) fail("setTheme", "theme service unavailable");
				var err = null;
				try { err = bridge.themeSet(String(id)); } catch (e) { err = (e && e.message) || String(e); }
				if (err) fail("setTheme", err);
			},
			register: function (definition) {
				if (CONFIG_MODE) {
					var defId = String((definition && definition.id) || "");
					if (!defId) fail("register", "theme id is required");
					if (defId === "system") fail("register", "\"system\" is a preference, not a registrable theme id");
					localThemes[defId] = true;
					return function () {
						delete localThemes[defId];
						if (localPref === defId) localPref = null;
					};
				}
				if (!hasBridge()) fail("register", "theme service unavailable");
				var handle = null, err = null;
				try {
					var r = String(bridge.themeRegister(JSON.stringify(definition || {})));
					var parsed = JSON.parse(r);
					handle = parsed && parsed.handle;
					err = parsed && parsed.error;
				} catch (e) { err = (e && e.message) || String(e); }
				if (err || !handle) fail("register", err || "register rejected");
				return function () { try { bridge.themeDispose(handle); } catch (e) { /*lab*/ } };
			},
			overrideTokens: function (source, tokens) {
				// 配置页只负责编辑设置（2026-12-15）：主题 client 在 apply/mount 时无条件
				// 调 overrideTokens 注册全局层；配置 WebView 里放行会把 token 写进 Kotlin
				// 全局 registry（打开配置页就改了整个 App 配色，且页面销毁不会 dispose）。
				// 这里返回空 disposer，保持官方返回契约但不产生全局副作用。
				if (CONFIG_MODE) return function () { };
				if (!hasBridge()) fail("overrideTokens", "theme service unavailable");
				var handle = null, err = null;
				try {
					var r = String(bridge.themeOverride(String(source), JSON.stringify(tokens || {})));
					var parsed = JSON.parse(r);
					handle = parsed && parsed.handle;
					err = parsed && parsed.error;
				} catch (e) { err = (e && e.message) || String(e); }
				if (err || !handle) fail("overrideTokens", err || "override rejected");
				return function () { try { bridge.themeDispose(handle); } catch (e) { /*lab*/ } };
			},
			exportInspectTokens: function () {
				if (!hasBridge()) return [];
				try {
					var raw = bridge.themeInspect();
					return raw ? JSON.parse(String(raw)) : [];
				} catch (e) { /*lab*/ return []; }
			}
		};
	})();

	// ── 真服务：ctx.configForms（C2，2026-11-24）────────────────
	// 官方契约（ui-settings/src/client/config-form.ts）：get(entryId) → ConfigForm
	// （getSnapshot / subscribe / set / unset），whileServed(namespaces, register) 在
	// 某 namespace 被 Host 服务时才注册、不再被服务就回收，describe() 是镜像读面。
	// Lab 的持久化真相源是 SharedPreferences（经 settingsScope），所以 get 直接复用
	// settingsScope.bind 的同一份实现——不另写一套。
	// ⚠️ Lab 没有"Host 服务哪些 namespace"的清单（官方靠 describe 镜像的 namespaces 列表）。
	// Lab 的可判定替代判据：**本页注册了 settings.* 槽 ⇔ 这些设置页有地方展示** ——
	// 官方 whileServed 的动机正是"没有 owner 组合进来就别显示这个页面"，
	// 而 Lab 里"有 owner"就等于"有个设置槽在渲染它"。槽位台账（registry）是现成真值。
	// 因此本实现会在槽位变更时**重新求值**：插件先注册槽再 whileServed、或重载后槽位变了，
	// 都能正确进入/退出（不再需要"恒被服务"这个弱化）。
	function settingsSlotsPresent() {
		for (var i = 0; i < registry.length; i++) {
			if (slotName(registry[i]).indexOf("settings.") === 0) return true;
		}
		return false;
	}
	function syncServedWatchers() {
		var served = settingsSlotsPresent();
		servedWatchers.slice().forEach(function (w) {
			if (served && w.off === null) {
				var map = {};
				w.namespaces.forEach(function (n) { map[n] = true; });
				try { w.off = w.register(map) || function () { }; }
				catch (e) { hostError("configForms.whileServed", e); w.off = function () { }; }
			} else if (!served && w.off !== null) {
				var off = w.off;
				w.off = null;
				try { if (typeof off === "function") off(); else if (off && off.dispose) off.dispose(); }
				catch (e2) { /*lab*/ }
			}
		});
	}
	var configFormsService = {
		get: function (entryId) {
			return settingsScope.bind({ namespace: String(entryId) });
		},
		whileServed: function (namespaces, register) {
			var w = {
				namespaces: (namespaces || []).map(String),
				register: register,
				off: null
			};
			servedWatchers.push(w);
			// 立即求值一次（此刻 settings 槽可能已经注册过了——多数插件先注册槽再 whileServed）
			syncServedWatchers();
			return function () {
				var i = servedWatchers.indexOf(w);
				if (i >= 0) servedWatchers.splice(i, 1);
				if (w.off !== null) {
					var off = w.off;
					w.off = null;
					try { if (typeof off === "function") off(); else if (off && off.dispose) off.dispose(); }
					catch (e) { /*lab*/ }
				}
			};
		},
		/** 镜像读面：Lab 无 describe 镜像，返回空目录（插件探测到空即不展示设置卡片）。 */
		describe: function () {
			return {
				getSnapshot: function () { return { status: "ready", view: { namespaces: [] } }; },
				subscribe: function () { return function () { }; },
				ensure: function () { return Promise.resolve(); }
			};
		},
		/** 共享开发者工具偏好：Lab 无此设置项 ⇒ 稳定快照 enabled=false（不假装开启）。 */
		developerTools: {
			enabled: createSnapshotStore(false)
		}
	};

	// ── 真服务：ctx.commands（C3，2026-11-24）──────────────────
	// 官方契约（ui-commands contract.ts）：register(contribution) → disposer，
	// contribution = { name（无前导斜杠，跨贡献唯一）, label(), description(), available(session), ui }。
	// Lab 落地范围：注册面 + 台账上报（Kotlin DshCommandLedger），**不消费 ui: CommandUiSpec**
	// （Lab 没有官方那套 popup/argued-enter 规格，伪造空 spec = 假装能渲染）。
	var commandsService = (function () {
		// C3（2026-11-24）：条目带 ui 字段（官方 CommandUiSpec）。
		// 官方两种 kind（ui-commands/src/client/contract.ts:87）：
		//   action      { kind:'action', run(session) }        —— 裸调用跑客户端回调（纯客户端执行）
		//   popupSelect { kind:'popupSelect', options(session, signal), onSelect(option, session) }
		// 这是**官方真实执行通路**，比 Lab 的 command/execute 约定更权威 —— 优先走它。
		var registered = []; // { name, label, description, uiKind }
		var lastCommandsJson = "";
		function notifyCommands() {
			if (!bridge || typeof bridge.onCommandsChanged !== "function") return;
			var json = JSON.stringify({ pluginId: activePluginId || "", commands: registered });
			if (json === lastCommandsJson) return;
			lastCommandsJson = json;
			try { bridge.onCommandsChanged(json); } catch (e) { /*lab*/ }
		}
		function safeCall(fn, fallback) {
			if (typeof fn !== "function") return fallback;
			try { return String(fn()); } catch (e) { /*lab*/ return fallback; }
		}
		function findEntry(name) {
			for (var i = 0; i < registered.length; i++) {
				if (registered[i].name === name) return registered[i];
			}
			return null;
		}
		return {
			register: function (contribution) {
				var c = contribution || {};
				var name = String(c.name || "").replace(/^\/+/, "").trim();
				if (!name) {
					hostError("commands.register", new Error("command name is required"));
					return function () { };
				}
				var ui = c.ui || {};
				var entry = {
					name: name,
					label: safeCall(c.label, name),
					description: safeCall(c.description, ""),
					// 上报给 Kotlin 只带 kind（函数不可序列化）：菜单据此决定
					// 「点了直接执行」还是「先拉选项再弹选择」
					uiKind: (ui.kind === "action" || ui.kind === "popupSelect") ? ui.kind : "",
					_ui: ui
				};
				registered.push(entry);
				notifyCommands();
				return function () {
					var i = registered.indexOf(entry);
					if (i >= 0) registered.splice(i, 1);
					notifyCommands();
				};
			},
			/** 官方 decorate/dismiss/popupFor 是 Host 命令的 UI 装饰面——Lab 无此层，明确缺席。 */
			decorate: function () { return function () { }; },
			dismiss: function () { },
			list: function () { return registered.slice(); },
			/** 内部：派发时按 name 取条目（含 _ui 函数，不外泄到上报 JSON）。 */
			__find: findEntry
		};
	})();

	/**
	 * 预取插件命令的 UI 规格（官方 CommandUiSpec.kind）。
	 * 返回 `{"kind":"action"|"popupSelect"|""}`：
	 * - action → Kotlin 直接 `__dshRunCommand(name, "")`；
	 * - popupSelect → Kotlin 先 `__dshRequestOptions` 拉选项，弹出选择器；
	 * - "" → 插件没给 ui spec，走 Lab 的 command/execute 约定。
	 */
	window.__dshPrepareCommand = function (name) {
		var entry = commandsService.__find(String(name));
		var ui = entry && entry._ui;
		if (!ui) return JSON.stringify({ kind: "" });
		if (ui.kind === "action") return JSON.stringify({ kind: "action" });
		if (ui.kind === "popupSelect") return JSON.stringify({ kind: "popupSelect" });
		return JSON.stringify({ kind: "" });
	};

	/**
	 * popupSelect 的选项（官方 `options(session, signal): Promise<SelectOption[]>`）。
	 *
	 * ⚠️ 跨桥不能传回调函数，所以结果**经 bridge 回传**：
	 * `__dshRequestOptions(name, requestId)` → 异步 → `bridge.onCommandOptions(requestId, json)`。
	 * Kotlin 侧 DshCommandDispatch 持 pending 表，按 requestId 找回 UI 回调。
	 * 插件抛错 / Promise reject / 非 Promise → 一律回空列表（UI 显示"无可用选项"，不挂起）。
	 */
	window.__dshRequestOptions = function (name, requestId) {
		var entry = commandsService.__find(String(name));
		var ui = entry && entry._ui;
		var settled = false;
		function finish(list) {
			if (settled) return;
			settled = true;
			var out = [];
			(list || []).forEach(function (o) {
				if (!o) return;
				out.push({
					id: String(o.id === undefined ? o.value : o.id),
					label: String(o.label === undefined ? o.id : o.label),
					description: String(o.description || o.hint || "")
				});
			});
			var json = JSON.stringify({ options: out });
			try {
				if (bridge && typeof bridge.onCommandOptions === "function") {
					bridge.onCommandOptions(String(requestId), json);
				}
			} catch (e) { /*lab*/ }
		}
		if (!ui || typeof ui.options !== "function") { finish([]); return; }
		try {
			var p = ui.options({ sessionId: "lab" }, { aborted: false });
			if (p && typeof p.then === "function") {
				p.then(finish)["catch"](function () { finish([]); });
			} else {
				finish([]);
			}
		} catch (e) { /*lab*/ finish([]); }
	};

	/**
	 * 执行插件命令（官方 CommandUiSpec 优先，Lab 约定回落）。
	 * @param name 命令名（无前导斜杠）
	 * @param optionId popupSelect 选中项 id（action / 无选项时传空串）
	 * @returns 处理者数量：>0 = 已执行；0 = 无处理者（Kotlin 回落填输入框）
	 *
	 * 顺序很重要：ui spec 是官方契约 ⇒ 先试；没有 ui spec 的插件才走
	 * Lab 的 `command/execute` 事件约定（两个都真做了事才算执行成功）。
	 */
	window.__dshRunCommand = function (name, optionId) {
		var entry = commandsService.__find(String(name));
		var ui = entry && entry._ui;
		if (ui && ui.kind === "action" && typeof ui.run === "function") {
			try { ui.run({ sessionId: "lab" }); return 1; } catch (e) {
				hostError("command.action:" + name, e);
				return 0;
			}
		}
		// 🚨 popupSelect 但没选中项：**不回落**事件约定。插件已明确声明 ui kind，
		// 用错参数调它只会得到"看起来执行了其实没执行"；调用方应先拉 options 再带 id 进来。
		if (ui && ui.kind === "popupSelect") {
			if (!optionId) return 0;
			if (typeof ui.onSelect !== "function") return 0;
			try {
				ui.onSelect({ id: optionId, value: optionId, label: optionId }, { sessionId: "lab" });
				return 1;
			} catch (e2) {
				hostError("command.select:" + name, e2);
				return 0;
			}
		}
		// 回落：只对**没有 ui spec** 的插件生效（Lab 命名空间事件约定，见 DshCommandDispatch KDoc）
		return window.__dshEmitEvent("command/execute", { name: String(name), source: "lab-slash-menu" });
	};

	// ── 真服务：宿主工具桥（阶段 D 落地，2026-11-25）──────────────
	// 官方对应物：DSH 里插件跑在 Host 进程内，直接 import 工具即可。Lab 的插件在
	// WebView 沙箱，所以给一个**同步**门面（桥实现见 ToolBridge KDoc：worker + 25s 预算）。
	//
	// 🚨 能力由包声明决定，不由调用方决定：插件没在 package.json 写
	// `dsh.capabilities`，这里返回的工具集为空、调用一律失败。Lab 侧两道闸门
	// （PageScope + DshCapabilityGuard）照旧，桥只是入口。
	//
	// 返回值：解析好的对象 {ok, result?, error?, timeout?}——插件不必自己 JSON.parse。
	// 失败**不抛异常**（WebView 里抛异常会打断插件渲染），而是 ok:false，调用方自己判。
	var toolsService = {
		/** 列出本插件被授权的工具：[{name, description}]。空数组 = 未声明能力。 */
		list: function () {
			if (!bridge || typeof bridge.listTools !== "function") return [];
			try {
				var raw = bridge.listTools();
				var parsed = JSON.parse(String(raw || "{\"tools\":[]}"));
				return (parsed && parsed.tools) || [];
			} catch (e) { return []; }
		},
		/**
		 * 调用宿主工具。args 传对象（不必先 stringify）。
		 * @returns {{ok: boolean, result?: string, error?: string, timeout?: boolean}}
		 */
		call: function (name, args) {
			if (!bridge || typeof bridge.callTool !== "function") {
				return { ok: false, error: "tool bridge unavailable" };
			}
			var payload;
			try { payload = JSON.stringify(args || {}); }
			catch (e) { return { ok: false, error: "args is not JSON-serializable" }; }
			try {
				var raw = bridge.callTool(String(name), payload);
				var parsed = JSON.parse(String(raw || "{\"ok\":false,\"error\":\"empty response\"}"));
				return parsed && typeof parsed === "object" ? parsed : { ok: false, error: "bad bridge response" };
			} catch (e2) {
				return { ok: false, error: "bridge error: " + (e2 && e2.message ? e2.message : e2) };
			}
		},
		/** 本插件是否拿到了任何工具（未声明能力 = false，插件可据此降级而不是硬调）。 */
		available: function () {
			return toolsService.list().length > 0;
		}
	};

	// ── require 垫片 ──────────────────────────────────────────
	var REACT = window.React;
	var REACT_DOM = window.ReactDOM;
	var REACT_ELEMENT = Symbol.for("react.element");
	/** 自动 jsx-runtime 垫片：复用 createElement 的 key/ref 语义。 */
	function jsx(type, config, maybeKey) {
		var props = Object.assign({}, config);
		delete props.__source;
		delete props.__self;
		if (maybeKey !== undefined && maybeKey !== null && props.key === undefined) props.key = maybeKey;
		return REACT.createElement(type, props);
	}
	var jsxs = jsx;
	/**
	 * sessions 快照 store（dsh 形状，2026-11-22）：插件宠物消费 ids/byId[].running/
	 * pendingInteraction + jobsBySession[].status 推导 agent 状态（working/failed/
	 * waiting/得意）。Lab 状态由 Kotlin 侧 bridge.getLabAgentState() 轮询灌入（下方）。
	 */
	var sessionsStore = createSnapshotStore({
		byId: {}, ids: [], items: [], list: [], length: 0, jobsBySession: {},
		status: "ready", writable: false
	});
	window.__dshSessionsStore = sessionsStore;
	/** 快照 store：dsh 客户端 createSnapshotStore 的等价物（useSyncExternalStore 数据源）。 */
	function createSnapshotStore(initial) {
		var state = initial;
		var subs = [];
		var cache = { sel: null, val: initial };
		return {
			getSnapshot: function () { return state; },
			subscribe: function (cb) {
				subs.push(cb);
				return function () {
					var i = subs.indexOf(cb);
					if (i >= 0) subs.splice(i, 1);
				};
			},
			set: function (next) {
				state = typeof next === "function" ? next(state) : next;
				subs.slice().forEach(function (s) { try { s(); } catch (e) { } });
			},
			/** 带选择器缓存的读取（host 渲染 hooks 用，保证 useSyncExternalStore 快照稳定） */
			__read: function (sel) {
				if (cache.sel !== sel) { cache.sel = sel; cache.val = sel(state); }
				else {
					var v = sel(state);
					if (v !== cache.val) cache.val = v;
				}
				return cache.val;
			}
		};
	}
	/** dsh UI 基础组件包替身：Icon* → 占位图标；Input → 原生 input；其余 → 透传 div。 */
	function uiPrimitives() {
		var cache = {};
		return new Proxy({}, {
			get: function (t, prop) {
				if (typeof prop !== "string") return undefined;
				if (t[prop]) return t[prop];
				var comp;
				if (prop === "Input") {
					comp = function (props) {
						return jsx("input", {
							className: props && props.className,
							placeholder: props && props.placeholder,
							value: props && props.value,
							autoFocus: props && props.autoFocus,
							onChange: props && props.onChange,
							onKeyDown: props && props.onKeyDown
						});
					};
				} else if (/^Icon/.test(prop)) {
					comp = function (props) {
						return jsx("span", {
							className: props && props.className,
							"data-dsh-icon": prop,
							style: { display: "inline-block", width: "1em", height: "1em" }
						});
					};
				} else {
					comp = function (props) { return jsx("div", props); };
				}
				t[prop] = comp;
				return comp;
			}
		});
	}
	var MODULES = {
		"react": REACT,
		"react/jsx-runtime": { jsx: jsx, jsxs: jsxs, Fragment: REACT.Fragment },
		"react-dom": REACT_DOM,
		"react-dom/client": { createRoot: REACT_DOM.createRoot, hydrateRoot: REACT_DOM.hydrateRoot },
		"react-dom/server": { renderToString: function () { return ""; } },
		"clsx": function () {
			var out = "";
			for (var i = 0; i < arguments.length; i++) {
				var a = arguments[i];
				if (!a) continue;
				if (typeof a === "string" || typeof a === "number") out += (out ? " " : "") + a;
				else if (Array.isArray(a)) out += (out && a.length ? " " : "") + MODULES.clsx.apply(null, a);
				else if (typeof a === "object") for (var k in a) if (a[k]) out += (out ? " " : "") + k;
			}
			return out;
		},
		"@deepseek-ai/dsh-client-runtime/client": { createSnapshotStore: createSnapshotStore },
		"@deepseek-ai/dsh-client-ui-primitives": uiPrimitives(),
		"@deepseek-ai/dsh-client-locale": {
			register: locale.register,
			subscribe: locale.subscribe,
			// 快照 store 形状（dsh-better-sidebar 的 localeService?.getSnapshot 探测）：
			// 稳定引用 + 当前语言，译键仍走 t()
			getSnapshot: function () { return localeSnapshot; },
			t: function (key, ns) { return locale.t(key, ns); }
		}
	};
	// ── dsh ctx 三个 AI 座位（阶段 C，2026-11-25）────────────────────
	// 官方契约：agentDefaultModel.currentSelection() 同步；credentials.resolve(ref) → Promise；
	// llm.stream(options) → AsyncIterable<StreamChunk>。三者都转发到 LabHost bridge（Kotlin 侧
	// [DshCtxServiceBridge]），key/配置留在主进程。无 bridge / 方法缺失 → fail-closed：
	// currentSelection 给 unknown、resolve 给 undefined、stream 给 error finish，绝不伪冒模型输出。
	var labAiServices = (function () {
		function can(name) { return !!(bridge && typeof bridge[name] === "function"); }
		function selection() {
			if (!can("currentSelectionJson")) return { provider: "lab", model: "unknown" };
			try { return JSON.parse(bridge.currentSelectionJson()); }
			catch (e) { return { provider: "lab", model: "unknown" }; }
		}
		function resolve(ref) {
			return Promise.resolve().then(function () {
				if (!can("resolveCredentialJson")) return undefined;
				try { return JSON.parse(bridge.resolveCredentialJson(String(ref))) || undefined; }
				catch (e) { return undefined; }
			});
		}
		function errorChunks(code, message) {
			return [{
				type: "finish",
				reason: { kind: "error", failure: { code: code, message: message } }
			}];
		}
		function stream(options) {
			// 收束式：bridge 一次拿到完整 chunk 数组，包装成 async iterator 逐条 yield。
			// 不在调用时抓、在首次 next() 才抓——避免插件只构造不消费时白跑一次模型。
			var chunks = null, index = 0;
			function ensure() {
				if (chunks !== null) return;
				if (!can("llmStreamJson")) {
					chunks = errorChunks("bridge-unavailable", "llm bridge not injected");
					return;
				}
				try {
					var parsed = JSON.parse(bridge.llmStreamJson(JSON.stringify(options || {})));
					chunks = Array.isArray(parsed) ? parsed : errorChunks("bad-response", "llm bridge returned non-array");
				} catch (e) {
					chunks = errorChunks("bridge-error", String((e && e.message) || e));
				}
			}
			return {
				next: function () {
					ensure();
					if (index < chunks.length) return Promise.resolve({ value: chunks[index++], done: false });
					return Promise.resolve({ value: undefined, done: true });
				},
				[Symbol.iterator]: function () { return this; },
				[Symbol.asyncIterator]: function () { return this; }
			};
		}
		var llm = {
			stream: stream,
			/** 官方辅助面：只暴露当前配置的 provider/model，不伪造整份目录。 */
			listProviders: function () {
				var s = selection();
				return [{ id: s.provider, name: s.provider }];
			},
			listModels: function () {
				var s = selection();
				return Promise.resolve([{ provider: s.provider, id: s.model, name: s.model }]);
			},
			resolveModelInfo: function (provider, model) {
				return Promise.resolve({ provider: provider, id: model, name: model });
			}
		};
		var services = {
			agentDefaultModel: {
				currentSelection: selection,
				/** 选择权在 Lab 的 AI 设置页；插件调用不生效但也不炸。 */
				saveSelection: function () { return Promise.resolve(); }
			},
			credentials: {
				resolve: resolve,
				/** 描述不含明文（官方 describe 契约）——只回 source 标签。 */
				describe: function () { return Promise.resolve({ source: "lab" }); }
			},
			llm: llm
		};
		/** ctx.get("llm") / ctx.inject(["credentials"]) 的解析：短名 + 官方命名空间名。 */
		services.resolveName = function (name) {
			var n = String(name);
			if (services[n] !== undefined && n !== "resolveName") return services[n];
			if (n === "@deepseek-ai/dsh-llm") return services.llm;
			if (n === "@deepseek-ai/dsh-credentials") return services.credentials;
			if (n === "@deepseek-ai/dsh-agent-default-model") return services.agentDefaultModel;
			return undefined;
		};
		return services;
	})();

	function requireShim(name) {
		if (MODULES[name] !== undefined) return MODULES[name];
		// 官方 AI 服务模块名 → Lab 真门面（插件 require 而非 ctx 取用时同样生效）
		if (name === "@deepseek-ai/dsh-llm" || name === "llm") return labAiServices.llm;
		if (name === "@deepseek-ai/dsh-credentials" || name === "credentials") return labAiServices.credentials;
		if (name === "@deepseek-ai/dsh-agent-default-model" || name === "agentDefaultModel") {
			return labAiServices.agentDefaultModel;
		}
		// 未知 @deepseek-ai/* / dsh-client-* / 其它宿主模块 → 服务 stub
		return serviceStubFor("module:" + name);
	}

	// ── timer 服务（P1，2026-12-16）：真实现，归插件 fiber 的定时 ─────────────
	// 官方契约（cordis-client-runner api-catalog SERVICE_API "timer"，随 runtime 混入 ctx）：
	//   timeout(cb, delay) → disposer；timeout(delay) → Promise（dispose 时 reject）；
	//   interval(cb, delay) → disposer；interval(delay) → AsyncIterableIterator；
	//   throttle(cb, delay, noTrailing?) → fn & {dispose}；debounce(cb, delay) → fn & {dispose}。
	// 六个 helper 全是 WebView 原生 setTimeout/setInterval 的真实现（不需要 bridge、不需要
	// 宿主），语义与 DSH 一致：所有句柄都登记到 current fiber 的清理表（重载/卸载统一回收）。
	function makeTimerService(registerCleanup) {
		function ms(v) {
			var d = Number(v);
			return (isFinite(d) && d > 0) ? d : 0;
		}
		var svc = {};
		svc.timeout = function (cb, delay) {
			if (typeof cb === "function") {
				var id = setTimeout(function () { cb(); }, ms(delay));
				var rec = registerCleanup("timer.timeout", function () { clearTimeout(id); });
				return function () { if (rec) rec.run(); };
			}
			var wait = ms(cb);
			return new Promise(function (resolve, reject) {
				var settled = false;
				var t = setTimeout(function () { settled = true; resolve(); }, wait);
				registerCleanup("timer.timeout", function () {
					if (settled) return;
					settled = true;
					clearTimeout(t);
					var err = new Error("[dsh-host] timer.timeout promise disposed");
					err.name = "Disposed";
					reject(err);
				});
			});
		};
		svc.interval = function (cb, delay) {
			if (typeof cb === "function") {
				var id = setInterval(function () { cb(); }, ms(delay));
				var rec = registerCleanup("timer.interval", function () { clearInterval(id); });
				return function () { if (rec) rec.run(); };
			}
			// interval(delay) → AsyncIterableIterator：每次 tick resolve 一个 {done:false}
			var wait = ms(cb);
			var closed = false;
			var pending = false;
			var waiters = [];
			var timer = 0;
			function arm() {
				if (closed || timer) return;
				timer = setTimeout(function () {
					timer = 0;
					if (closed) return;
					pending = true;
					drain();
					if (!closed) arm();
				}, wait);
			}
			function drain() {
				while (pending && waiters.length) {
					pending = false;
					waiters.shift()({ value: undefined, done: false });
				}
			}
			function stop() {
				closed = true;
				if (timer) { clearTimeout(timer); timer = 0; }
				while (waiters.length) waiters.shift()({ value: undefined, done: true });
			}
			registerCleanup("timer.intervalIter", stop);
			var iter = {
				next: function () {
					if (closed) return Promise.resolve({ value: undefined, done: true });
					return new Promise(function (resolve) {
						waiters.push(resolve);
						arm();
						drain();
					});
				},
				"return": function () { stop(); return Promise.resolve({ value: undefined, done: true }); },
				"throw": function (e) { stop(); return Promise.reject(e); }
			};
			iter[Symbol.asyncIterator] = function () { return iter; };
			return iter;
		};
		svc.throttle = function (cb, delay, noTrailing) {
			var wait = ms(delay);
			var last = 0;
			var timer = 0;
			var lastArgs = null;
			function invoke() {
				timer = 0;
				last = Date.now();
				var a = lastArgs;
				lastArgs = null;
				if (a) cb.apply(null, a);
			}
			var throttled = function () {
				var now = Date.now();
				lastArgs = Array.prototype.slice.call(arguments);
				if (now - last >= wait) {
					if (timer) { clearTimeout(timer); timer = 0; }
					last = now;
					var a = lastArgs;
					lastArgs = null;
					cb.apply(null, a);
				} else if (!timer && !noTrailing) {
					timer = setTimeout(invoke, wait - (now - last));
				}
			};
			throttled.dispose = function () {
				if (timer) { clearTimeout(timer); timer = 0; }
				lastArgs = null;
			};
			registerCleanup("timer.throttle", function () { throttled.dispose(); });
			return throttled;
		};
		svc.debounce = function (cb, delay) {
			var wait = ms(delay);
			var timer = 0;
			var lastArgs = null;
			var debounced = function () {
				lastArgs = Array.prototype.slice.call(arguments);
				if (timer) clearTimeout(timer);
				timer = setTimeout(function () {
					timer = 0;
					var a = lastArgs;
					lastArgs = null;
					cb.apply(null, a);
				}, wait);
			};
			debounced.dispose = function () {
				if (timer) { clearTimeout(timer); timer = 0; }
				lastArgs = null;
			};
			registerCleanup("timer.debounce", function () { debounced.dispose(); });
			return debounced;
		};
		return svc;
	}

	// ── layout 服务（P1，2026-12-16）：最小真实现（Lab 单面板，无右栏）────────────
	// 官方契约（api-catalog SERVICE_API "layout"）：selectPanel / beginNavigation /
	// toggleSidebar / openRightbar / closeRightbar。
	// Lab 的 WebView 不是 dsh 的 console：只有一个面板，没有右侧栏、没有可切换的主面板。
	// 诚实边界（不是 stub，也不是完整实现）：
	//  - beginNavigation()：真实现——AbortController；新导航 abort 旧的，dispose 也 abort；
	//  - selectPanel(null)：真 no-op（Lab 默认就是对话）；selectPanel(已注册的 main 槽)：同；
	//    未注册的 key：按官方契约 throw（「preserves the current selection」）；
	//  - toggleSidebar / openRightbar / closeRightbar：Lab 没有这些 UI 位 → 只记录调用，
	//    no-op（不假装有布局），调用痕迹进 __dshDebug().layout 供排查。
	function makeLayoutService(registerCleanup) {
		var navCtl = null;
		var rightbar = { track: false, fullscreen: false };
		var calls = [];
		function abortNav() {
			if (navCtl) { try { navCtl.abort(); } catch (e) { } navCtl = null; }
		}
		function newCtl() {
			if (typeof AbortController === "function") return new AbortController();
			// 老 WebView 兜底：只有 aborted 标志 + abort 监听
			var ls = [];
			var ctl = {
				signal: {
					aborted: false,
					addEventListener: function (n, fn) { if (n === "abort") ls.push(fn); },
					removeEventListener: function (n, fn) { var i = ls.indexOf(fn); if (i >= 0) ls.splice(i, 1); }
				},
				abort: function () {
					if (ctl.signal.aborted) return;
					ctl.signal.aborted = true;
					ls.slice().forEach(function (fn) { try { fn(); } catch (e) { } });
				}
			};
			return ctl;
		}
		// 只有真的调用 beginNavigation 才登记清理资源（不污染「插件资源数」诊断口径）
		var navCleanupRegistered = false;
		return {
			selectPanel: function (panelId) {
				if (panelId === null || panelId === undefined) return;
				for (var i = 0; i < registry.length; i++) {
					if (slotName(registry[i]) === String(panelId)) return;
				}
				throw new Error("[dsh-host] layout.selectPanel: main panel '" + String(panelId) + "' is not registered in Lab");
			},
			beginNavigation: function () {
				if (!navCleanupRegistered) {
					navCleanupRegistered = true;
					registerCleanup("layout.nav", abortNav);
				}
				abortNav();
				navCtl = newCtl();
				return navCtl.signal;
			},
			toggleSidebar: function () { calls.push("toggleSidebar"); },
			openRightbar: function (track, fullscreen, instant) {
				rightbar = { track: !!track, fullscreen: !!fullscreen };
				calls.push("openRightbar");
			},
			closeRightbar: function (instant) {
				rightbar = { track: false, fullscreen: false };
				calls.push("closeRightbar");
			},
			__dshDebug: function () { return { rightbar: rightbar, calls: calls.slice() }; }
		};
	}

	// ── 插件上下文 ────────────────────────────────────────────
	/** 插件经 ctx.provide 发布的服务（跨插件共享，如 better-sidebar 的 betterLocale）。 */
	var providedServices = {};

	// ── 宿主事件总线（C-M3：durable 事件订阅的机制面）──────────
	// 插件 ctx.on(event, handler) 订阅；Kotlin/测试经 __dshEmitEvent 投递。
	// 官方事件源（turn/end 等）接线属阶段 C 服务总线后续工作——本处只保证
	// 「订阅/退订/投递」机制真实，不伪造事件源（UNVERIFIED 语义见 stubEvidence）。
	var eventHandlers = {}; // event → [handler]
	window.__dshEmitEvent = function (name, payload) {
		var hs = eventHandlers[String(name)];
		if (!hs) return 0;
		var n = 0;
		hs.slice().forEach(function (h) {
			try { h(payload); n += 1; } catch (e) { hostError("event:" + name, e); }
		});
		return n;
	};

	// 客户端事件（P1，2026-12-16）：DSH Client EVENT_API 4 事件中 Lab 能**真实发出**的：
	// - slots/changed：槽位注册表变更（notifySlots 里去重后发）；
	// - theme/change：Kotlin 侧经 document.dispatchEvent 派发的 CustomEvent，这里桥到
	//   ctx.on('theme/change')（两套听法都能收到）；CONFIG_MODE 的 document 监听在文件头。
	// 发不出的（不伪造，报告如实标注）：
	// - locale/change：Lab 切换语言会重建 WebView（没有运行期切语言时机）；
	// - connection/reset：Lab 没有 DSH 的远程连接（无断线/重连）。
	if (typeof document !== "undefined" && document.addEventListener) {
		try {
			document.addEventListener("theme/change", function (ev) {
				try {
					window.__dshEmitEvent("theme/change", (ev && ev.detail) || {});
				} catch (e) { /*lab*/ }
			});
		} catch (e) { /*lab*/ }
	}

	/** cleanup 两种合法形态：cleanup 函数 或 {dispose}（cordis 都认）；其余 = 无资源。 */
	function asCleanup(raw) {
		if (typeof raw === "function") return raw;
		if (raw && typeof raw.dispose === "function") return function () { raw.dispose(); };
		return null;
	}

	// ── 宿主投影值仓（C-M6：官方 ProjectionValueStore 的 Lab 版）────────
	// Host（Kotlin）是唯一计算点：Client 只持有「已算好的整值」，不自己 fold 事件
	// （practices.md:27 wire.view 契约）。行两类（官方 projection-store.ts:68）：
	//   sequenced { value, seq } —— Host 连接代内推送，seq 可比，**高 seq 胜出**
	//     （重放帧不能回退值、陈旧基线盖不掉新帧）；
	//   cached    { value }      —— 持久化 checkpoint 视图，seq 不可比，让位于一切 sequenced。
	// 基线（连接打开时）先清全部 cached 行再播种——「连上的 Session 才是真值」。
	var projRows = {}; // key → Row
	var projSubs = {}; // key → [handler]
	function projNotify(key, value) {
		var hs = projSubs[key];
		if (hs) for (var i = 0; i < hs.length; i++) {
			try { hs[i](value); } catch (e) { hostError("proj notify:" + key, e); }
		}
	}
	/** Kotlin 经 pushProjection 投递；seq 为数字 = sequenced 行，null/undefined = cached 行。 */
	window.__dshApplyProjection = function (key, valueJson, seq) {
		try {
			var k = String(key);
			var value = typeof valueJson === "string" ? JSON.parse(valueJson) : valueJson;
			var row = projRows[k];
			if (typeof seq === "number") {
				// sequenced：低或等 seq 的帧直接丢弃（重放帧/陈旧值不能回退）
				if (row && row.kind === "sequenced" && seq <= row.seq) return false;
				projRows[k] = { kind: "sequenced", value: value, seq: seq };
			} else {
				// cached：只填没有 sequenced 行的键（官方：cached 让位于一切 sequenced 写）
				if (row && row.kind === "sequenced") return false;
				projRows[k] = { kind: "cached", value: value };
			}
			projNotify(k, value);
			return true;
		} catch (e) { hostError("applyProjection", e); return false; }
	};
	/** 连接打开时的投影基线：清 cached、按 asOfSeq 播种（陈旧基线不盖新帧）。 */
	window.__dshProjectionBaseline = function (valuesJson, asOfSeq) {
		try {
			for (var k in projRows) if (projRows[k].kind === "cached") delete projRows[k];
			var values = typeof valuesJson === "string" ? JSON.parse(valuesJson) : valuesJson;
			var n = 0;
			for (var key in values) {
				var row = projRows[key];
				if (row && row.kind === "sequenced" && row.seq >= asOfSeq) continue;
				projRows[key] = { kind: "sequenced", value: values[key], seq: asOfSeq };
				n += 1;
			}
			for (var k2 in values) projNotify(k2, values[k2]);
			return n;
		} catch (e) { hostError("projectionBaseline", e); return 0; }
	};

	function makeCtx(pluginId) {
		// C-M3（2026-11-24）：本插件实例的资源注销表。官方 host-plugin.md:67——
		// apply 内注册的一切资源都经 ctx.effect/ctx.on 返回 cleanup，卸载必须回收。
		// 回收顺序 LIFO（cordis 语义）。此前 effect 的返回值被丢弃、重载不回收，
		// slots 条目只增不减——重载一次就重复一份，本表一并修复。
		var disposers = []; // { run }，run 幂等
		var disposedTotal = 0;
		function registerCleanup(label, raw) {
			var fn = asCleanup(raw);
			if (!fn) return null;
			var rec = { done: false };
			rec.run = function () {
				if (rec.done) return;
				rec.done = true;
				disposedTotal += 1;
				try { fn(); } catch (e) { hostError("dispose:" + label, e); }
			};
			disposers.push(rec);
			return rec;
		}
		function disposeAll() {
			for (var i = disposers.length - 1; i >= 0; i--) disposers[i].run();
			disposers.length = 0;
			return disposedTotal;
		}
		// P1（2026-12-16）：timer / layout 两个 Client 服务，按本 fiber 的清理表构造
		// （定时器与导航信号随插件重载/卸载一并回收）。
		var timerSvc = makeTimerService(registerCleanup);
		var layoutSvc = makeLayoutService(registerCleanup);
		var base = {
			pluginId: pluginId,
			/** 注册带清理的资源：fn 返回 cleanup 函数或 {dispose}；返回 {dispose} 句柄。 */
			effect: function (fn, name) {
				var label = name || "effect";
				var raw = null;
				try { raw = fn(); } catch (e) { hostError("effect:" + label, e); }
				var rec = registerCleanup(label, raw);
				return { dispose: function () { if (rec) rec.run(); } };
			},
			/** durable 事件订阅（practices.md:28 的机制面）；退订函数自动入注销表。 */
			on: function (event, handler) {
				var key = String(event);
				var noop = { dispose: function () { } };
				if (typeof handler !== "function") return noop;
				if (!eventHandlers[key]) eventHandlers[key] = [];
				eventHandlers[key].push(handler);
				var rec = registerCleanup("on:" + key, function () {
					var hs = eventHandlers[key];
					var i = hs ? hs.indexOf(handler) : -1;
					if (i >= 0) hs.splice(i, 1);
					// 空订阅面不留键：诊断口 events 反映真实订阅面
					if (hs && hs.length === 0) delete eventHandlers[key];
				});
				return { dispose: function () { if (rec) rec.run(); } };
			},
			locale: locale,
			/** wire.view 读面（C-M6）：get 取当前整值（无值 = undefined，能力缺席）； */
			projection: {
				get: function (key) {
					var row = projRows[String(key)];
					return row ? row.value : undefined;
				},
				/** subscribe(key, fn)：值变更通知（退订自动入注销表，重载即回收）。 */
				subscribe: function (key, fn) {
					var k = String(key);
					if (typeof fn !== "function") return { dispose: function () { } };
					if (!projSubs[k]) projSubs[k] = [];
					projSubs[k].push(fn);
					var rec = registerCleanup("projection:" + k, function () {
						var hs = projSubs[k];
						var i = hs ? hs.indexOf(fn) : -1;
						if (i >= 0) hs.splice(i, 1);
						if (hs && hs.length === 0) delete projSubs[k];
					});
					return { dispose: function () { if (rec) rec.run(); } };
				}
			},
			/** 槽位入口：包装全局 slots，注册的资源自动入注销表（重载即摘除）。 */
			slots: {
				register: function (def, Component) {
					var handle = slots.register(def, Component);
					registerCleanup("slot:" + slotName({ def: def || {} }), handle);
					return handle;
				},
				inject: function (name, factory) {
					var handle = slots.inject(name, factory);
					registerCleanup("slotInject:" + String(name), handle);
					return handle;
				}
			},
			settingsScope: settingsScope,
			// C（2026-11-24）：三个真服务门面。theme 真值在 Kotlin（只转发），
			// configForms 复用 settingsScope 的持久化，commands 落 Kotlin 台账。
			theme: themeService,
			// P1（2026-12-16）：Client API 的 timer / layout 服务（见上面各工厂 KDoc）。
			// timer 的四个 helper 按官方 INHERITED_CTX_API 直接混在 ctx 上（ctx.timeout 等）。
			timer: timerSvc,
			timeout: timerSvc.timeout,
			interval: timerSvc.interval,
			throttle: timerSvc.throttle,
			debounce: timerSvc.debounce,
			layout: layoutSvc,
			// 阶段 C：三个 AI 座位接 Lab 真能力（替代通用 stub），按 dsh 官方契约形状暴露。
			agentDefaultModel: labAiServices.agentDefaultModel,
			credentials: labAiServices.credentials,
			llm: labAiServices.llm,
			// 🚨 whileServed 的观察者也是**本插件的资源**：重载时若不摘除，旧 watcher 会
			// 残留并在下一次槽位变更时被误判为"被服务"，把已卸载插件的设置页注册回来
			// （实测复现：called 应为 1 实为 2）。这里包一层入注销表（LIFO 回收）。
			configForms: {
				get: function (entryId) { return configFormsService.get(entryId); },
				describe: function () { return configFormsService.describe(); },
				developerTools: configFormsService.developerTools,
				whileServed: function (namespaces, register) {
					var off = configFormsService.whileServed(namespaces, register);
					registerCleanup("configForms.whileServed", off);
					return off;
				}
			},
			commands: commandsService,
			// 阶段 D：宿主工具桥（能力由包声明决定，见 toolsService KDoc）
			tools: toolsService,
			/** 发布自有服务给其它插件（dsh-better-sidebar 的服务分发协议）。 */
			provide: function (name, api) {
				providedServices[String(name)] = api;
				providedServiceNames[String(name)] = true;
				notifyServices();
				var handle = {
					dispose: function () {
						delete providedServices[String(name)];
						delete providedServiceNames[String(name)];
						notifyServices();
					}
				};
				// 发布的服务也是资源：插件丢了句柄也不泄漏（卸载必然回收）
				registerCleanup("provide:" + String(name), handle);
				return handle;
			},
			/** 取宿主/其它插件服务：插件发布 > 内核真服务 > Lab AI 真门面 > stub。 */
			get: function (name) {
				var n = String(name);
				if (providedServices[n] !== undefined) {
					consumedServiceNames[n] = true;
					notifyServices();
					return providedServices[n];
				}
				var kernelService = resolveKernelService(n);
				if (kernelService !== undefined) {
					consumedServiceNames[n] = true;
					notifyServices();
					return kernelService;
				}
				var ai = labAiServices.resolveName(n);
				if (ai !== undefined) return ai;
				return serviceStubFor(n);
			},
			inject: function (names, cb) {
				var injected = {
					get: function (n) {
						var k = String(n);
						if (providedServices[k] !== undefined) {
							consumedServiceNames[k] = true;
							notifyServices();
							return providedServices[k];
						}
						// 2026-12-15 真机修正：dsh-theme-endfield 等主题 client 通过
						// ctx.get('slots'|'theme'|'locale'|'configForms') 取服务。旧实现只解析
						// provided + AI 门面，其余落到通用 stub——slots.inject 被 stub 吃掉，
						// settings.section 永远注册不上（主题配置页空态/文字变函数），
						// theme.overrideTokens 也被 stub 吞掉。这里把内核真服务接进解析链。
						var kernelService = resolveKernelService(k);
						if (kernelService !== undefined) {
							consumedServiceNames[k] = true;
							notifyServices();
							return kernelService;
						}
						var aiService = labAiServices.resolveName(k);
						if (aiService !== undefined) return aiService;
						return serviceStubFor(k);
					}
				};
				// 2026-12-16 真机修复：cordis 的 ctx.inject(deps, cb) 回调参数按服务名**直接挂属性**
				// （dsh-theme-eva 写 `i.slots.inject(...)`）。旧实现只给 injected.get()，直接属性
				// 读取 undefined ⇒ 回调抛 "Cannot read properties of undefined (reading 'inject')"，
				// 后续槽位注册整段丢失。这里按声明的依赖名建 getter，与 get() 同一解析链。
				(function () {
					var deps = [];
					if (Object.prototype.toString.call(names) === "[object Array]") deps = names;
					else if (names && typeof names === "object") deps = Object.keys(names);
					else if (typeof names === "string") deps = [names];
					for (var di = 0; di < deps.length; di++) {
						(function (key) {
							if (key in injected) return;
							try {
								Object.defineProperty(injected, key, {
									enumerable: true,
									configurable: true,
									get: function () { return injected.get(key); }
								});
							} catch (e3) { /*lab*/ }
						})(String(deps[di]));
					}
				})();
				try { return cb ? cb(injected) : undefined; } catch (e) { hostError("ctx.inject", e); }
			},
			openUrl: function (url) { try { if (bridge) bridge.openUrl(String(url)); } catch (e) { } }
		};
		// 内核真服务解析表（2026-12-15）：ctx.get/ctx.inject 优先命中这里的真服务，
		// 与直接属性（ctx.slots/ctx.theme/ctx.locale…）同一份实现；slots/configForms
		// 取 base 上的包装版，经 get 拿到的注册句柄同样自动入注销表。
		function resolveKernelService(name) {
			switch (String(name)) {
				case "slots": return base.slots;
				case "locale": return base.locale;
				case "projection": return base.projection;
				case "settingsScope": return base.settingsScope;
				case "theme": return base.theme;
				case "configForms": return base.configForms;
				case "commands": return base.commands;
				case "tools": return base.tools;
				case "timer": return base.timer;
				case "layout": return base.layout;
				default: return undefined;
			}
		}
		// 宿主内部用：卸载/重载时回收本实例全部资源（LIFO），返回执行条数
		base.__dshDispose = function () { return disposeAll(); };
		base.__dshPendingDisposers = function () { return disposers.length; };
		// ctx 本体也是服务探测面：ctx.sessions / ctx.registry 等直接属性访问 → 服务 stub
		// （dsh-better-sidebar 大量 ctx.sessions.list.getSnapshot()，不能让它读 undefined）
		return new Proxy(base, {
			get: function (t, prop) {
				if (typeof prop === "symbol" || prop in t) return t[prop];
				return serviceStubFor("ctx." + String(prop));
			}
		});
	}

	// ── 模块装载器 ────────────────────────────────────────────
	var activeCtx = null; // 当前插件实例的 ctx（单 client：新 load 替换旧的）
	var lastUnloadDisposed = 0;
	window.__ModuleLoader__ = {
		load: function (spec) {
			try {
				// C-M3：重载/换插件前先回收上一实例（LIFO cleanup）。官方 HMR 语义：
				// 新 bundle 激活即替换，旧槽位/订阅/发布服务必须先撤——否则槽位
				// 条目重复累积、旧订阅继续收事件。
				if (activeCtx) {
					lastUnloadDisposed = activeCtx.__dshDispose();
					activeCtx = null;
				}
				activePluginId = String((spec && spec.id) || "");
				var exports = spec.factory(requireShim);
				window.__dshPluginExports = exports || {};
				activeCtx = makeCtx(spec.id);
				if (typeof exports.apply === "function") exports.apply(activeCtx);
				scheduleRender();
			} catch (e) {
				hostError("plugin load", e);
				scheduleRender();
			}
		}
	};

	/** Kotlin 经 evaluateJavascript 注入的入口：执行插件 client 原文（它自己调 __ModuleLoader__.load）。 */
	window.__dshLoadClient = function (source) {
		try {
			new Function(source + "\n//# sourceURL=dsh-plugin-client.js")();
		} catch (e) {
			hostError("client exec", e);
			scheduleRender();
		}
	};

	/** 拦截 window.open（dsh 桌面宿主 deny 的同款点位——Lab 交给系统浏览器）。 */
	try {
		window.open = function (url) {
			try { if (bridge && url) bridge.openUrl(String(url)); } catch (e) { }
			return null;
		};
	} catch (e) { }

	function hostError(where, e) {
		var msg = "[dsh-host] " + where + ": " + ((e && e.message) || e);
		try { console.error(msg); } catch (e2) { }
		window.__dshLastError = msg;
	}
	window.onerror = function (msg) { window.__dshLastError = String(msg); };

	// ── 渲染 ─────────────────────────────────────────────────
	var forceUpdate = null;
	var renderPending = false;
	function scheduleRender() {
		notifySlots();
		if (renderPending) return;
		renderPending = true;
		setTimeout(function () { renderPending = false; renderNow(); }, 0);
	}
	function slotName(r) { return String((r.def && r.def.name) || ""); }
	/**
	 * 该槽能否画在 overlay 画布上（2026-11-25 真机修正）。
	 *
	 * 原判据「非 sidebar 且非 main」太宽：dsh-pet 同时注册 `shell.overlay`（宠物本体）
	 * 和 `settings.section`（设置页的「桌宠配置」整块面板），后者被一起画到画布上 ⇒
	 * 真机看到的是铺满屏幕的配置表单，宠物反而不见。
	 *
	 * 判据：已知属于「设置页 / 侧栏 / 命令 / 弹层」家族的槽名一律排除；
	 * 其余（含各家不一的 overlay 槽名）保持既有兜底放行。
	 */
	var NON_CANVAS_SLOT = /sidebar|settings|config-?form|section|panellist|panel-list|command|dialog|modal|toast|notice/i;
	function isOverlaySlot(name) {
		var n = String(name || "");
		if (n === "" || n.toLowerCase() === "main") return false;
		return !NON_CANVAS_SLOT.test(n);
	}
	/** 槽位组件 props：inject() face + hooks→useXxx（useSyncExternalStore）+ t。 */
	function propsFor(entry) {
		var face = {};
		try {
			var f = entry.def && entry.def.inject && entry.def.inject();
			if (f && typeof f === "object") face = f;
		} catch (e) { }
		var props = {};
		for (var k in face) if (k !== "hooks") props[k] = face[k];
		var hooks = face.hooks || {};
		for (var hk in hooks) {
			(function (store) {
				if (!store || !store.subscribe || !store.getSnapshot) return;
				props["use" + hk.charAt(0).toUpperCase() + hk.slice(1)] = function (sel) {
					var selector = sel || function (s) { return s; };
					return REACT.useSyncExternalStore(store.subscribe, function () {
						return store.__read(selector);
					});
				};
			})(hooks[hk]);
		}
		var ns = entry.def && entry.def.locale;
		props.t = function (key) { return locale.t(key, ns); };
		return props;
	}
	function labelText(entry) {
		var d = entry.def || {};
		if (typeof d.label === "function") { try { return String(d.label()); } catch (e) { } }
		if (typeof d.title === "string") return d.title;
		return d.id || slotName(entry);
	}

	/** 插件组件的隔离边界：单块渲染失败只显示错误行，不掀翻整个面板。 */
	class ErrorBoundary extends REACT.Component {
		constructor(props) {
			super(props);
			this.state = { err: null };
		}
		static getDerivedStateFromError(e) { return { err: e }; }
		componentDidCatch(e) {
			// 诊断留痕：__dshDebug().overlayErrors（overlay 的报错不上屏，见 2026-11-22 装机反馈）
			try {
				window.__dshOverlayErrors = (window.__dshOverlayErrors || []).concat([{
					slot: String((this.props && this.props.slotName) || ""),
					message: (e && e.message) || String(e),
					stack: (e && e.stack) || ""
				}]);
			} catch (e2) { /*lab*/ }
			hostError("render-slot", e);
		}
		render() {
			if (this.state.err) {
				// overlay 模式静默：桌宠画布上浮一行英文报错是 2026-11-22 明确定的不可接受行为
				if (this.props.silent) return null;
				var msg = (this.state.err && this.state.err.message) || String(this.state.err);
				return jsx("div", { style: { padding: "12px 16px", color: "var(--dsw-alias-label-error)", fontSize: "12px", lineHeight: 1.5 }, children: "⚠ " + msg });
			}
			return this.props.children;
		}
	}

	function App() {
		var _u = REACT.useState(0);
		forceUpdate = function () { _u[1](function (t) { return t + 1; }); };
		var _a = REACT.useState(null);
		var activeKey = _a[0];
		var setActiveKey = _a[1];

		// B2：seat 模式分支（见文件头 SEAT_NAME 注释）。只渲染槽名精确命中的条目；
		// 不做 stub 捕获兜底、不显示 fallback 文案——空座就是空座（占位信息由
		// notifySlots 全量上报决定 Compose 挂不挂本页），渲染面必须诚实。
		if (SEAT_NAME) {
			var seatChildren = [];
			for (var si = 0; si < registry.length; si++) {
				if (slotName(registry[si]) !== SEAT_NAME) continue;
				seatChildren.push(jsx(ErrorBoundary, {
					key: "seat-" + si + "-" + slotName(registry[si]),
					children: jsx(registry[si].Component, propsFor(registry[si]))
				}));
			}
			return REACT.createElement(REACT.Fragment, null, seatChildren);
		}

		// 配置模式（2026-12-15，对齐 dsh 插件配置页）：只渲染插件自己注册的配置页。
		// dsh 的插件配置页 = `settings.section` 条目（dsh-client-ui-settings-general 的
		// SettingsSectionView 用 renderSlot('settings.section', { close }, { only: id }) 渲染，
		// 标题/内容完全由插件自己拥有：label 来自注册，外壳不造文案）；Plugins 页的包详情
		// 页把同一个 view 直接内嵌（PluginManagerPage.tsx:760/901）。按 order 排序。
		// 没有 settings.section 时回落旧协议 settings.* 卡片（老版桌宠 settings.plugin.item），
		// 再没有则显示本地化空态（bridge 传入 CONFIG_EMPTY_TEXT）。
		if (CONFIG_MODE) {
			function configSlotEntries() {
				var sections = registry.filter(function (r) {
					return slotName(r).toLowerCase() === "settings.section";
				});
				if (sections.length > 0) {
					return sections.slice().sort(function (a, b) {
						return ((a.def && a.def.order) || 0) - ((b.def && b.def.order) || 0);
					});
				}
				var legacy = registry.filter(function (r) {
					var n = slotName(r).toLowerCase();
					return n.indexOf("settings.") === 0 && n !== "settings.section.icon";
				});
				if (legacy.length > 0) return legacy;
				return registry.filter(function (r) {
					var n = slotName(r).toLowerCase();
					return n.indexOf("config-") === 0 || n.indexOf("config.") === 0;
				});
			}
			var closeConfig = function () {
				try {
					if (bridge && typeof bridge.pluginConfigClose === "function") bridge.pluginConfigClose();
				} catch (e2) { /* bridge 缺席时静默 */ }
			};
			var configSlots = configSlotEntries();
			var cfgChildren = configSlots.map(function (r, i) {
				var isSection = slotName(r).toLowerCase() === "settings.section";
				// settings.section 契约只传 { close }（SettingsSectionView.tsx:13）
				var props = isSection ? Object.assign(propsFor(r), { close: closeConfig }) : propsFor(r);
				return jsx(ErrorBoundary, {
					key: "cfg-" + i + "-" + ((r.def && r.def.id) || slotName(r)),
					slotName: slotName(r),
					children: jsx(r.Component, props)
				});
			});
			var cfb = document.getElementById("fallback");
			if (cfgChildren.length === 0) {
				if (cfb && window.__dshConfigFallbackShown !== true) {
					cfb.textContent = window.__dshLastError ? (window.__dshLastError + "\n\n" + CONFIG_EMPTY_TEXT) : CONFIG_EMPTY_TEXT;
					cfb.style.display = "block";
					window.__dshConfigFallbackShown = true;
				}
			} else if (cfb) {
				cfb.style.display = "none";
				window.__dshConfigFallbackShown = false;
			}
			return cfgChildren.length > 0
				? jsx("div", { className: "dsh-cards dsh-config", children: cfgChildren })
				: REACT.createElement(REACT.Fragment, null, cfgChildren);
		}

		// overlay 模式：只渲染画布类槽（宠物插件把宠物画在这些槽里）+
		// 兜底注册簿捕获（不受槽名限制——overlay 类槽名各家不一：shell.overlay / overlay / …）
		if (OVERLAY_MODE) {
			var overlayCards = registry.filter(function (r) { return isOverlaySlot(slotName(r)); });
			var oChildren = overlayCards.map(function (r, i) {
				return jsx(ErrorBoundary, {
					key: "ov-" + i + "-" + ((r.def && r.def.id) || slotName(r)),
					silent: OVERLAY_MODE,
					slotName: slotName(r),
					children: jsx(r.Component, propsFor(r))
				});
			});
			for (var oname in stubs) {
				var ocap = stubs[oname] && stubs[oname].__dshCaptured;
				if (!ocap) continue;
				ocap.forEach(function (def, j) {
					var ocomp = def && ["component", "Component", "render", "view", "content", "body"]
						.map(function (k) { return def[k]; })
						.find(function (v) { return typeof v === "function"; });
					if (!ocomp) return;
					oChildren.push(jsx(ErrorBoundary, { key: "ocap-" + oname + "-" + j, silent: OVERLAY_MODE, slotName: oname, children: jsx(ocomp, propsFor({ def: def })) }));
				});
			}
			if (oChildren.length === 0 && window.__dshFallbackShown !== true) {
				// overlay 模式不给 fallback 文案（2026-11-22 装机反馈：屏幕顶部浮一行英文）——
				// 所选插件可能是 sidebar 型（无 overlay 槽），此时画布就该全透明静默；
				// 错误诊断走 window.__dshDebug()，不上屏。
				if (!OVERLAY_MODE) {
					var ofb = document.getElementById("fallback");
					if (ofb) { ofb.textContent = window.__dshLastError ? (window.__dshLastError + "\n\n" + FALLBACK_TEXT) : FALLBACK_TEXT; ofb.style.display = "block"; }
					window.__dshFallbackShown = true;
				}
			}
			return REACT.createElement(REACT.Fragment, null, oChildren);
		}

		var regs = registry.filter(function (r) {
			var n = slotName(r).toLowerCase();
			return n.indexOf("sidebar") >= 0 || n === "main";
		});
		// 非 sidebar/main 槽（如 dsh-desktop-pet 的 settings.plugin.item 设置卡片）：
		// 列表视图末尾整块渲染——插件自带 CSS module 出样式，宿主只兜 ErrorBoundary。
		var cards = registry.filter(function (r) {
			var n = slotName(r).toLowerCase();
			return n.indexOf("sidebar") < 0 && n !== "main";
		});
		var rows = regs.filter(function (r) { return slotName(r).toLowerCase().indexOf("panellist") >= 0; });
		var mains = regs.filter(function (r) { return slotName(r) === "main"; });
		var panes = regs.filter(function (r) {
			var n = slotName(r).toLowerCase();
			return n.indexOf("sidebar") >= 0 && n.indexOf("panellist") < 0;
		});

		var activeMain = activeKey ? mains.find(function (m) {
			var d = m.def || {};
			return (d.key || d.id) === activeKey;
		}) : null;

		var children = [];
		if (activeMain) {
			// 面板视图：返回条 + 插件面板（jsx 第三参是 key，children 必须走 config）
			children.push(jsx("div", {
				className: "dsh-backbar",
				onClick: function () { setActiveKey(null); },
				children: "‹ " + BACK_LABEL
			}));
			children.push(jsx(ErrorBoundary, {
				key: "panel-" + activeKey,
				children: jsx(activeMain.Component, propsFor(activeMain))
			}));
		} else {
			rows.forEach(function (r, i) {
				var key = (r.def && (r.def.id || r.def.key)) || "row-" + i;
				children.push(jsx("div", {
					className: "dsh-row",
					key: "row-" + key,
					onClick: function () { setActiveKey(key); },
					children: [
						jsx(ErrorBoundary, { key: "icon", children: jsx(r.Component, Object.assign(propsFor(r), { size: 20, active: false })) }),
						jsx("span", { className: "dsh-row-label", key: "label", children: labelText(r) }),
						jsx("span", { className: "dsh-row-chevron", key: "chev", children: "›" })
					]
				}));
			});
			panes.forEach(function (r, i) {
				children.push(jsx(ErrorBoundary, {
					key: "pane-" + i + "-" + slotName(r),
					children: jsx(r.Component, propsFor(r))
				}));
			});
			// 设置卡片槽（settings.* 等）：插件自带样式的整卡渲染
			if (cards.length > 0) {
				children.push(jsx("div", {
					className: "dsh-cards",
					key: "cards",
					children: cards.map(function (r, i) {
						return jsx(ErrorBoundary, {
							key: "card-" + i + "-" + ((r.def && r.def.id) || i),
							children: jsx(r.Component, propsFor(r))
						});
					})
				}));
			}
			// 兜底注册簿捕获（stub 服务上 register 进来的组件型条目）
			for (var name in stubs) {
				var cap = stubs[name] && stubs[name].__dshCaptured;
				if (!cap || name.indexOf("sidebarRightTabs") < 0) continue;
				cap.forEach(function (def, j) {
					var comp = def && ["component", "Component", "render", "view", "content", "body"]
						.map(function (k) { return def[k]; })
						.find(function (v) { return typeof v === "function"; });
					if (!comp) return;
					children.push(jsx(ErrorBoundary, { key: "cap-" + j, children: jsx(comp, propsFor({ def: def })) }));
				});
			}
		}

		// 空面板兜底文案（Kotlin 传 localized 字符串）
		if (children.length === 0 && window.__dshFallbackShown !== true) {
			var fb = document.getElementById("fallback");
			if (fb) { fb.textContent = window.__dshLastError ? (window.__dshLastError + "\n\n" + FALLBACK_TEXT) : FALLBACK_TEXT; fb.style.display = "block"; }
			window.__dshFallbackShown = true;
		} else if (children.length > 0) {
			var fb2 = document.getElementById("fallback");
			if (fb2) fb2.style.display = "none";
			window.__dshFallbackShown = false;
		}
		// Fragment 用 createElement（children 走可变参数，天然正确）
		return REACT.createElement(REACT.Fragment, null, children);
	}

	var root = null;
	function renderNow() {
		try {
			var el = document.getElementById("root");
			if (!root) root = REACT_DOM.createRoot(el);
			root.render(jsx(App, { key: "app" }));
		} catch (e) {
			hostError("render", e);
		}
	}
	scheduleRender();

	// ── overlay 模式运行时（2026-11-22）────────────────────────
	// 1) 触摸分层：body/#root 不接事件（Android 侧按宠物矩形分发），宠物元素由插件自绘样式接管
	if (OVERLAY_MODE && bridge) {
		document.body.style.pointerEvents = "none";
		document.body.style.background = "transparent";
		var rootEl = document.getElementById("root");
		if (rootEl) rootEl.style.pointerEvents = "none";
		var ofbEl = document.getElementById("fallback");
		if (ofbEl) ofbEl.style.display = "none";
		// 移动端拖拽修复（2026-11-25 真机）：默认 touch-action:auto 时，浏览器把手指滑动
		// 识别成页面滚动 → 发 pointercancel 掐断插件的 setPointerCapture → 桌宠只响应点击、
		// 拖拽无效。注入 touch-action:none 让浏览器不抢手势，插件自身的 pointer 拖拽 handler
		// 完整执行（真机实测 hit.x 拖拽 +45px）。通用规则匹配所有插件动态渲染的元素，
		// !important 覆盖插件内联样式；不针对具体插件，正式版同样生效。
		var touchStyle = document.createElement("style");
		if (touchStyle) {
			touchStyle.id = "__lab_overlay_touch_action";
			// 🚨 两条选择器缺一不可（2026-11-25 真机分级菜单取证）：
			// ① body/#root 子树 → 宠物本体拖拽（touch-action:auto 会被判成滚动 → pointercancel
			//    掐断 setPointerCapture，拖拽失效）；
			// ② `.dsh-pet-menu` → 右键菜单是 React **portal，挂 body 下、不在 #root 内**，第①条
			//    盖不到它（真机实测菜单项 touch-action=auto）。菜单只放开纵向平移（长子菜单还要能
			//    滚动），横向/双指手势不参与判定，轻点才能稳定合成 hover + click——否则轻点被手势
			//    判走，表现为「二级要长按才展开、三级点了没反应」。
			touchStyle.textContent =
				"body,#root,#root *{touch-action:none !important;-webkit-user-select:none !important;}" +
				".dsh-pet-menu,.dsh-pet-menu *{touch-action:pan-y !important;-webkit-user-select:none !important;}";
			(document.head || document.documentElement).appendChild(touchStyle);
		}
		// 桌面右键模拟（2026-11-25 真机）：手机无右键键，而桌宠的菜单靠 contextmenu 事件
		// 触发（#root 委托 onContextMenu，真机右键实测弹出「碎碎念/对话/回到初始位置/动作」菜单）。
		// 浏览器在触摸双击时会派发可信 dblclick（实测 touch×2 → click×2 → dblclick），
		// 这里把 dblclick 翻译成合成 contextmenu 派发到目标元素 —— 与拖拽不同，contextmenu
		// 不依赖 setPointerCapture 的真实指针，合成事件（isTrusted=false）即可让 React 委托响应。
		// 通用：不针对具体插件，任何用 contextmenu 做右键菜单的插件桌面宠都能用。
		// 排除输入框/按钮/可编辑区/有选中文本的场景，避免干扰原生双击语义（选词等）。
		document.addEventListener("dblclick", function (ev) {
			try {
				var t = ev.target;
				if (!t || t.nodeType !== 1) return;
				var tag = t.tagName;
				if (tag === "INPUT" || tag === "TEXTAREA" || tag === "BUTTON" || t.isContentEditable) return;
				// 菜单内部的双击不翻译成右键：否则会把当前菜单 close 掉再重开一遍（菜单项看起来"闪一下没了"）
				if (t.closest && t.closest(".dsh-pet-menu")) return;
				var sel = window.getSelection && window.getSelection();
				if (sel && String(sel.toString()).length > 0) return;
				var cme = new MouseEvent("contextmenu", {
					bubbles: true, cancelable: true, view: window,
					clientX: ev.clientX, clientY: ev.clientY, button: 2, buttons: 2
				});
				t.dispatchEvent(cme);
			} catch (e) { /* 翻译失败静默：不影响原生双击行为 */ }
		}, false);
		// 分级菜单触摸语义修复（2026-11-25 真机取证）：插件菜单的子级靠 `mouseenter` 打开、
		// 叶子靠 `click` 执行——是纯鼠标语义。窄视口（369px）下子菜单无处向右展开，插件把它
		// **翻转到左侧**，正好压在手指下方：同一次按压既打开子菜单，又把合成 click 落进新面板。
		// 真机日志实测：轻点二级「玩耍▸」→ 三级面板在指尖弹出 → 该次按压的 click 落到三级叶子
		// 「优雅女仆舞」上（用户看到的是"乱动一下"或"点了没反应"，因为菜单随即被关闭）。
		// 三条通用规则（不针对具体插件，任何 hover 型多级菜单都适用）：
		if (typeof document.addEventListener === "function") (function () {
			var press = null;
			function inMenu(el) { return !!(el && el.closest && el.closest(".dsh-pet-menu")); }
			function isBranch(el) {
				return !!(el && el.classList && el.classList.contains("dsh-pet-menu-branch"));
			}
			document.addEventListener("pointerdown", function (ev) {
				if (!inMenu(ev.target)) { press = null; return; }
				press = { target: ev.target, branch: isBranch(ev.target) ? ev.target : null,
					opened: false, moved: false, x: ev.clientX, y: ev.clientY };
			}, true);
			document.addEventListener("pointermove", function (ev) {
				if (press && (Math.abs(ev.clientX - press.x) + Math.abs(ev.clientY - press.y) > 14)) press.moved = true;
			}, true);
			// ① 按压期间 hover 到 branch（mouseover 会冒泡；mouseenter 不冒泡，捕不到）
			document.addEventListener("mouseover", function (ev) {
				if (!press) return;
				var b = ev.target && ev.target.closest ? ev.target.closest(".dsh-pet-menu-branch") : null;
				if (b) press.opened = true;
			}, true);
			// ② 轻点 branch：若本次按压压根没合成 hover（部分机型手势被判走），补发 mouseenter 打开子菜单
			document.addEventListener("pointerup", function () {
				var p = press;
				if (!p || !p.branch || p.opened || p.moved) return;
				try {
					p.branch.dispatchEvent(new MouseEvent("mouseenter", {
						bubbles: false, cancelable: false, view: window
					}));
					p.opened = true;
				} catch (e) { }
			}, true);
			// ③ 因打开子菜单而「换到」别的元素上的合成 click → 吞掉（防误触）
			document.addEventListener("click", function (ev) {
				var p = press;
				if (!p || !p.opened) return;
				if (ev.target === p.branch) return;
				ev.preventDefault();
				ev.stopPropagation();
				if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
				press = null;
			}, true);
			document.addEventListener("pointercancel", function () { press = null; }, true);
		})();
		// 2) 宠物矩形上报：扫描 body 下可见渲染元素，取并集（跳过占满视口的透明容器），
		//    ×devicePixelRatio 换算 Android px → bridge.setPetRect（Android onTouch 按此分发/穿透）
		//    🚨 必须扫 body 而非 #root（2026-11-25 真机右键菜单点击穿透修复）：
		//    右键菜单是 React portal，挂 body 下、**不在 #root 内**（.dsh-pet-menu position:fixed
		//    z≈2³¹，实际内容在 absolute 的 menu-column）。只扫 #root 时菜单不进分发矩形，菜单项
		//    落在矩形外 → Android decidePetTouch DOWN 判 false → 事件穿透到背后聊天页，表现为
		//    「有几率点不动 / 点到菜单背后功能」（宠物动画让矩形底边持续抖动，故时好时坏）。
		//    overlay WebView 里 body 下只有宠物插件自身与其 portal，没有「背后功能」（聊天页是
		//    原生下层，靠矩形外返回 false 穿透过去），把浮层纳入并集是安全且通用的。
		var lastRectJson = "";
		/**
		 * 首次揭示前才生效的「媒体就绪门」：画面里存在通过尺寸筛选的 <video>/<img> 但都还
		 * 没出首帧时，本拍按「无内容」处理——否则覆盖层会在插件「DOM 已建、视频未解码」的
		 * 空窗期被揭示，原生桌宠同步隐藏，用户看到的就是空白/加载占位。
		 *
		 * ⚠️ 只在 `rectRevealed === false`（还没揭示过）时生效（2026-12-14 真机「操作非常卡」）：
		 * 揭示之后点击换动作（<video> 换 src → readyState 短暂回落 < 2）如果再清空矩形，
		 * `overlayHasContent` 会跟着 false↔true 反复翻转 → 原生 ChatPet 反复挂载/卸载
		 * （webm 皮肤还会反复新建 WebView 解码视频）+ Compose 全页重组 ⇒ 操作时严重卡顿。
		 */
		var rectRevealed = false;
		/**
		 * 指针按住期间跳过扫描（2026-12-14 真机卡顿修复）。
		 *
		 * 插件拖拽/弹跳用 rAF 每帧改 `el.style.left/top`（60fps）。Android 侧
		 * `decidePetTouch` 在 DOWN 命中矩形后已锁定把后续 MOVE/UP 续传给 WebView，
		 * 拖拽**不需要**矩形实时更新；这段时间扫描只会跟插件的动画帧抢主线程。
		 * 抬起/取消后补扫一拍；800ms 无新指针事件的安全阀防止漏掉 up 事件卡死。
		 */
		var pointerActive = false;
		var lastPointerAt = 0;
		function pointerBusy() {
			return pointerActive && (Date.now() - lastPointerAt) < 800;
		}
		var rectTimer = null;
		var rectLastRun = 0;
		function scheduleRectScan(delay) {
			if (rectTimer !== null) return; // 已有排期 → 合并（节流）
			rectTimer = setTimeout(function () {
				rectTimer = null;
				if (pointerBusy()) return;
				var wait = 120 - (Date.now() - rectLastRun);
				if (wait > 0) { scheduleRectScan(wait); return; }
				reportPetRect();
			}, Math.max(0, delay || 0));
		}
		/**
		 * 扫描可见元素并集并上报。
		 *
		 * 性能（2026-12-14 真机卡顿修复）：先做几何筛选（零样式开销）再查可见性——旧实现
		 * 对每个元素无条件 getComputedStyle，配合属性监听每秒扫几十次，把 WebView 主线程
		 * 占满。现在只对通过尺寸筛选的候选查样式，并且只在结构变动/低频定时器时扫。
		 */
		function reportPetRect() {
			try {
				if (pointerBusy()) return;
				rectLastRun = Date.now();
				var vp = { w: window.innerWidth, h: window.innerHeight };
				var union = null;
				var mediaSeen = 0;
				var mediaReady = 0;
				var els = document.querySelectorAll("body *");
				for (var i = 0; i < els.length; i++) {
					var el = els[i];
					var tag = el.tagName;
					if (tag === "SCRIPT" || tag === "STYLE" || tag === "LINK" || tag === "META" || tag === "TITLE" || tag === "TEMPLATE" || tag === "NOSCRIPT") continue;
					var r = el.getBoundingClientRect();
					if (r.width < 12 || r.height < 12) continue;
					// 全屏透明容器（宠物插件的画布层）不算进交互矩形，否则穿透失效
					if (r.width > vp.w * 0.7 && r.height > vp.h * 0.7) continue;
					var st = window.getComputedStyle(el);
					if (st.display === "none" || st.visibility === "hidden" || parseFloat(st.opacity || "1") === 0) continue;
					if (tag === "VIDEO") {
						mediaSeen++;
						if (el.readyState >= 2) mediaReady++;
					} else if (tag === "IMG") {
						mediaSeen++;
						if (el.complete && el.naturalWidth > 0) mediaReady++;
					}
					if (!union) union = { x: r.left, y: r.top, w: r.width, h: r.height };
					else {
						var x2 = Math.max(union.x + union.w, r.right), y2 = Math.max(union.y + union.h, r.bottom);
						union.x = Math.min(union.x, r.left); union.y = Math.min(union.y, r.top);
						union.w = x2 - union.x; union.h = y2 - union.y;
					}
				}
				if (!rectRevealed && union && mediaSeen > 0 && mediaReady === 0) union = null;
				// 位置记忆锚点（2026-12-16）：上报宠物**本体**中心的归一化坐标 rx/ry（0~1，
				// 与插件 /position 指令同一口径：中心 / 视口 CSS 尺寸）。优先取 `.dsh-pet-root`
				// （dsh-pet 的根节点；气泡/右键菜单是兄弟节点或 portal，不会把中心带偏）；
				// 找不到根节点时退回交互矩形并集中心。Android 侧按它持久化并在重载后回放。
				var anchor = null;
				if (union) {
					try {
						var roots = document.querySelectorAll(".dsh-pet-root");
						for (var ri = 0; ri < roots.length; ri++) {
							var rr = roots[ri].getBoundingClientRect();
							if (rr.width < 12 || rr.height < 12) continue;
							var rs = window.getComputedStyle(roots[ri]);
							if (rs.display === "none" || rs.visibility === "hidden" || parseFloat(rs.opacity || "1") === 0) continue;
							anchor = { x: (rr.left + rr.width / 2) / vp.w, y: (rr.top + rr.height / 2) / vp.h };
							break;
						}
					} catch (e3) { /* 锚点取不到 → 退回并集中心 */ }
					if (!anchor) anchor = { x: (union.x + union.w / 2) / vp.w, y: (union.y + union.h / 2) / vp.h };
				}
				var json = union ? JSON.stringify({
					x: Math.round(union.x * (window.devicePixelRatio || 1)),
					y: Math.round(union.y * (window.devicePixelRatio || 1)),
					w: Math.round(union.w * (window.devicePixelRatio || 1)),
					h: Math.round(union.h * (window.devicePixelRatio || 1)),
					rx: Math.round(anchor.x * 10000) / 10000,
					ry: Math.round(anchor.y * 10000) / 10000
				}) : "";
				if (json) rectRevealed = true;
				if (json !== lastRectJson) { lastRectJson = json; try { bridge.setPetRect(json); } catch (e2) { } }
			} catch (e) { /* 上报失败静默：Android 侧保留旧矩形 */ }
		}
		// 宿主不写插件的 left/top：dsh-pet 自己用 rAF 驱动拖拽/走位/飞行并在内部做边界约束
		// （clampReachableBox / throwBounds / planMove）。宿主若在 pointerup 或扫描时直接改
		// left/top，会和插件的 rAF 逐帧写入互抢，且会把 right/bottom 定位的根节点拉偏。
		if (typeof document.addEventListener === "function") {
			document.addEventListener("pointerdown", function () { pointerActive = true; lastPointerAt = Date.now(); }, true);
			document.addEventListener("pointermove", function () { if (pointerActive) lastPointerAt = Date.now(); }, true);
			document.addEventListener("pointerup", function () { pointerActive = false; lastPointerAt = Date.now(); scheduleRectScan(120); }, true);
			document.addEventListener("pointercancel", function () { pointerActive = false; lastPointerAt = Date.now(); scheduleRectScan(120); }, true);
		}
		reportPetRect();
		// 稳态轮询：揭示前 120ms 快扫（缩短首帧等待）；揭示后降到 300ms（降低动画期开销）
		setInterval(function () {
			if (pointerBusy()) return;
			if (rectRevealed && Date.now() - rectLastRun < 300) return;
			reportPetRect();
		}, 120);
		// 只看结构变动（挂载/卸载/菜单弹出）并合并节流。**绝不能监听 style/class/src**：
		// 插件拖拽/弹跳动画每帧改 style → 监听属性会让扫描每秒跑几十次，跟动画帧抢主线程。
		try {
			if (typeof MutationObserver === "function") {
				var rectObserver = new MutationObserver(function () { scheduleRectScan(60); });
				rectObserver.observe(document.body, { childList: true, subtree: true });
			}
		} catch (e) { /* 老 WebView 无 MutationObserver：保底走定时器 */ }
		// 3) AI 状态轮询：Kotlin 侧 bridge.getLabAgentState() → sessions 快照 →
		//    插件宠物（codex-pet 类）播 working/failed/得意 动画（dsh 桌面同源机制）
		var lastAgentState = "";
		setInterval(function () {
			try {
				var raw = bridge.getLabAgentState();
				if (String(raw) === lastAgentState) return;
				lastAgentState = String(raw);
				var st = JSON.parse(raw);
				var snap = {
					byId: {
						lab: {
							id: "lab", sessionId: "lab",
							running: st.running === true,
							// 等用户确认（AWAITING_CONFIRM）：dsh 桌宠同源语义，插件播 waiting 举手动画
							pendingInteraction: st.waiting === true
						}
					},
					ids: ["lab"], items: [], list: [], length: 1,
					jobsBySession: { lab: [{ status: st.failed ? "failed" : "done", sessionId: "lab" }] },
					status: "ready", writable: false
				};
				sessionsStore.set(snap);
			} catch (e) { /* bridge 缺席/解析失败：保留上次快照 */ }
		}, 1000);
	}

	/** 诊断口（Kotlin/冒烟测试读取）：槽位注册数、stub 服务名、错误、设置卡片 face。 */
	window.__dshDebug = function () {
		return {
			// B2：seat 模式诊断——当前过滤槽名与上报的插件 id
			seatMode: SEAT_NAME,
			// 配置模式诊断（2026-12-15）：?mode=config 时为 true
			configMode: CONFIG_MODE,
			pluginId: activePluginId,
			registry: registry.map(function (r) { return slotName(r); }),
			// 已注册但**不进 overlay 画布**的槽（设置页/侧栏/命令家族）：诊断用，
			// 避免「明明注册了却看不到」变成无据可查的玄学（2026-11-25 dsh-pet 面板误渲染）
			canvasExcludedSlots: registry.map(function (r) { return slotName(r); })
				.filter(function (n) { return !isOverlaySlot(n); }),
			stubs: Object.keys(stubs),
			// A0：每条 stub 都带证据级别，诊断时能区分「服务确实不存在」与「只是没验证」。
			// P1（2026-12-16）：sessions 是 level=DEGRADED（只读 list 面），其余是 UNVERIFIED。
			stubEvidence: stubEvidence.map(function (e) {
				return { name: e.name, level: e.level, source: e.source, note: e.note };
			}),
			// P1：明确拒绝的服务（uiWorkspace / workspaces）——Lab 根本没有承载物，
			// 成员访问返回「调用即 reject」的拒绝函数（不是防崩 stub，不假装成功）。
			refused: Object.keys(refusedServiceNames),
			refusedEvidence: refusedEvidence.map(function (e) {
				return { name: e.name, level: e.level, source: e.source, note: e.note };
			}),
			// P1：layout 的最小真实现只记录调用痕迹（Lab 无右栏/侧栏开关，no-op 要可查）
			layout: (activeCtx && activeCtx.layout && typeof activeCtx.layout.__dshDebug === "function")
				? activeCtx.layout.__dshDebug() : null,
			lastError: window.__dshLastError || null,
			// 槽位组件渲染异常（overlay 静默时的唯一取证口）：slot / message / stack
			overlayErrors: (window.__dshOverlayErrors || []).slice(-10),
			// C-M3：生命周期诊断——挂着的资源数、上次重载回收的资源数、事件订阅面
			lifecycle: {
				active: !!activeCtx,
				pendingDisposers: activeCtx ? activeCtx.__dshPendingDisposers() : 0,
				lastUnloadDisposed: lastUnloadDisposed,
				events: Object.keys(eventHandlers)
			},
			// C-M6：投影诊断——键、行类别（cached/sequenced）与 seq
			projections: Object.keys(projRows).map(function (k) {
				return { key: k, kind: projRows[k].kind, seq: projRows[k].seq };
			}),
			// C（2026-11-24）：三个真服务门面的诊断面——theme 服务可用性、
			// configForms 的作用域数、commands 注册表（台账在 Kotlin，这里只是本页视图）
			services: {
				theme: !!bridge && typeof bridge.themeGet === "function",
				commands: commandsService.list().length,
				provided: Object.keys(providedServiceNames),
				consumed: Object.keys(consumedServiceNames),
				// P1：Lab 的真/降级/拒绝分级面（诊断一眼能看到哪些服务不是真实现）
				real: ["slots", "locale", "theme", "commands", "tools", "projection", "settingsScope",
					"configForms", "timer", "layout"],
				degraded: ["sessions"],
				unsupported: Object.keys(refusedServiceNames)
			},
			// 设置卡片槽的可触发 face（importFromFolder 等）：冒烟测试与真机 console 诊断用
			cardFaces: registry.filter(function (r) {
				var n = slotName(r).toLowerCase();
				return n.indexOf("sidebar") < 0 && n !== "main" && r.def && typeof r.def.inject === "function";
			}).map(function (r) { return { id: r.def.id || slotName(r), face: r.def.inject() }; })
		};
	};
})();
