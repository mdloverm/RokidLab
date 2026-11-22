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
 */
(function () {
	"use strict";

	var bridge = window.LabHost || null;
	// overlay 模式（2026-11-22）：?mode=overlay 时宿主只渲染非 sidebar/main 槽——
	// 这正是"可点击桌宠插件"（dsh-codex-pet / deepseek-harness-pets 实测同款）的挂载形态：
	// 插件往页面挂 position:fixed 的宠物 div 自绘 + 自处理点击/拖拽，宿主只需提供
	// 透明全屏画布 + 触摸矩形上报（Android 侧按矩形决定事件给插件还是穿透到聊天页）。
	var OVERLAY_MODE = /(^|[?&])mode=overlay(&|$)/.test(location.search);
	var LANG = "zh";
	var FALLBACK_TEXT = "This plugin registered no renderable panel.";
	var BACK_LABEL = "Back";
	try {
		if (bridge) {
			if (String(bridge.lang() || "").indexOf("en") === 0) LANG = "en";
			FALLBACK_TEXT = String(bridge.pluginFallbackText() || FALLBACK_TEXT);
			BACK_LABEL = String(bridge.pluginBackLabel() || BACK_LABEL);
		}
	} catch (e) { /* bridge 缺席时用英文兜底 */ }

	// ── locale ────────────────────────────────────────────────
	var dictionaries = {}; // ns → {zh:{…}, en:{…}}
	var localeSnapshot = { lang: LANG, locale: LANG, t: function (key) { return locale.t(key); } };
	var localeListeners = []; // locale.subscribe：字典变更通知（dsh-better-sidebar 的 lazy 集成用）
	function notifyLocale() {
		localeListeners.slice().forEach(function (l) { try { l(); } catch (e) { } });
	}
	var locale = {
		register: function (ns, dict) {
			dictionaries[ns] = dict || {};
			notifyLocale();
			return Promise.resolve();
		},
		/** 快照 store 形状（dsh-better-sidebar attachLocale(ctx.locale) 后探测 getSnapshot().active）。 */
		getSnapshot: function () { return localeSnapshot; },
		/** 字典变更订阅（返回退订函数）；插件常用它做懒重译。 */
		subscribe: function (cb) {
			if (typeof cb !== "function") return function () { };
			localeListeners.push(cb);
			return function () {
				var i = localeListeners.indexOf(cb);
				if (i >= 0) localeListeners.splice(i, 1);
			};
		},
		/** 插件 t()：先查指定 ns（槽位 def.locale），再全局扫（插件常把公共键并进自己 ns）。 */
		t: function (key, ns) {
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
		}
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
					return Promise.resolve();
				},
				unset: function (field) {
					delete readSettings(ns)[field];
					try { if (bridge) bridge.unsetSetting(ns, String(field)); } catch (e) { }
					notifyScope();
					return Promise.resolve();
				}
			};
		}
	};

	// ── 槽位注册表 ────────────────────────────────────────────
	var registry = []; // { def, Component }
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
		/** dsh 语义：factory 在槽位可用时调用完成注册——Lab 里槽位恒可用 → 立即调用。 */
		inject: function (name, factory) {
			var disposer = null;
			try { disposer = factory(); } catch (e) { hostError("slots.inject(" + name + ")", e); }
			return {
				dispose: function () {
					try { if (disposer && disposer.dispose) disposer.dispose(); } catch (e) { }
				}
			};
		}
	};

	// ── 宿主服务 stub（桌面专有服务的替身）──────────────────────
	var stubs = {}; // name → stub
	function hasComponentish(o) {
		return ["component", "Component", "render", "view", "content", "body"].some(function (k) {
			return typeof o[k] === "function";
		});
	}
	function serviceStubFor(name) {
		// sessions 特例（2026-11-22，实测自 dsh-codex-pet 的 agent 状态消费）：
		// 插件经 require/inject("sessions").list（或 ctx.sessions.list）拿快照 store，
		// 消费字段 ids/byId[].running/pendingInteraction + jobsBySession[].status——
		// 宿主把 Lab 的 AI 状态（发送中/失败）灌进这个 store，插件宠物即对 AI 轮次
		// 播 working/failed/waiting/得意 动画（dsh 桌面同源机制）。
		var shortName = String(name);
		if (shortName === "sessions" || /(^|\.)sessions$/.test(shortName)) {
			if (!stubs["sessions"]) {
				stubs["sessions"] = new Proxy(function () {}, {
					get: function (t, prop) {
						if (typeof prop === "symbol") return undefined;
						if (prop === "list") return window.__dshSessionsStore;
						return undefined;
					}
				});
			}
			return stubs["sessions"];
		}
		if (stubs[name]) return stubs[name];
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
		var snapshot = { byId: {}, items: [], list: [], length: 0, status: "ready", writable: false };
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
				if (t[prop] === undefined) t[prop] = fn; // 其余方法/属性都是同一个可捕获 stub
				return t[prop];
			}
		});
		stubs[name] = proxy;
		return proxy;
	}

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
	function requireShim(name) {
		if (MODULES[name] !== undefined) return MODULES[name];
		// 未知 @deepseek-ai/* / dsh-client-* / 其它宿主模块 → 服务 stub
		return serviceStubFor("module:" + name);
	}

	// ── 插件上下文 ────────────────────────────────────────────
	/** 插件经 ctx.provide 发布的服务（跨插件共享，如 better-sidebar 的 betterLocale）。 */
	var providedServices = {};
	function makeCtx(pluginId) {
		var base = {
			pluginId: pluginId,
			effect: function (fn, name) {
				try { return fn(); } catch (e) { hostError("effect:" + (name || "?"), e); }
			},
			locale: locale,
			slots: slots,
			settingsScope: settingsScope,
			/** 发布自有服务给其它插件（dsh-better-sidebar 的服务分发协议）。 */
			provide: function (name, api) {
				providedServices[String(name)] = api;
				return {
					dispose: function () { delete providedServices[String(name)]; }
				};
			},
			/** 取宿主/其它插件服务：先查插件发布的，再落 stub。 */
			get: function (name) {
				var n = String(name);
				return providedServices[n] !== undefined ? providedServices[n] : serviceStubFor(n);
			},
			inject: function (names, cb) {
				var injected = {
					get: function (n) {
						var k = String(n);
						return providedServices[k] !== undefined ? providedServices[k] : serviceStubFor(k);
					}
				};
				try { return cb ? cb(injected) : undefined; } catch (e) { hostError("ctx.inject", e); }
			},
			openUrl: function (url) { try { if (bridge) bridge.openUrl(String(url)); } catch (e) { } }
		};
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
	window.__ModuleLoader__ = {
		load: function (spec) {
			try {
				var exports = spec.factory(requireShim);
				window.__dshPluginExports = exports || {};
				if (typeof exports.apply === "function") exports.apply(makeCtx(spec.id));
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
		if (renderPending) return;
		renderPending = true;
		setTimeout(function () { renderPending = false; renderNow(); }, 0);
	}
	function slotName(r) { return String((r.def && r.def.name) || ""); }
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
		render() {
			if (this.state.err) {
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

		// overlay 模式：只渲染非 sidebar/main 槽（宠物插件把宠物画在这些槽里）+
		// 兜底注册簿捕获（不受槽名限制——overlay 类槽名各家不一：shell.overlay / overlay / …）
		if (OVERLAY_MODE) {
			var overlayCards = registry.filter(function (r) {
				var n = slotName(r).toLowerCase();
				return n.indexOf("sidebar") < 0 && n !== "main";
			});
			var oChildren = overlayCards.map(function (r, i) {
				return jsx(ErrorBoundary, {
					key: "ov-" + i + "-" + ((r.def && r.def.id) || slotName(r)),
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
					oChildren.push(jsx(ErrorBoundary, { key: "ocap-" + oname + "-" + j, children: jsx(ocomp, propsFor({ def: def })) }));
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
		// 2) 宠物矩形上报：扫描 #root 内可见渲染元素，取并集（跳过占满视口的透明容器），
		//    ×devicePixelRatio 换算 Android px → bridge.setPetRect（Android onTouch 按此分发/穿透）
		var lastRectJson = "";
		setInterval(function () {
			try {
				var vp = { w: window.innerWidth, h: window.innerHeight };
				var union = null;
				var els = document.querySelectorAll("#root *");
				for (var i = 0; i < els.length; i++) {
					var el = els[i];
					var st = window.getComputedStyle(el);
					if (st.display === "none" || st.visibility === "hidden" || parseFloat(st.opacity || "1") === 0) continue;
					var r = el.getBoundingClientRect();
					if (r.width < 12 || r.height < 12) continue;
					// 全屏透明容器（宠物插件的画布层）不算进交互矩形，否则穿透失效
					if (r.width > vp.w * 0.7 && r.height > vp.h * 0.7) continue;
					if (!union) union = { x: r.left, y: r.top, w: r.width, h: r.height };
					else {
						var x2 = Math.max(union.x + union.w, r.right), y2 = Math.max(union.y + union.h, r.bottom);
						union.x = Math.min(union.x, r.left); union.y = Math.min(union.y, r.top);
						union.w = x2 - union.x; union.h = y2 - union.y;
					}
				}
				var json = union ? JSON.stringify({
					x: Math.round(union.x * (window.devicePixelRatio || 1)),
					y: Math.round(union.y * (window.devicePixelRatio || 1)),
					w: Math.round(union.w * (window.devicePixelRatio || 1)),
					h: Math.round(union.h * (window.devicePixelRatio || 1))
				}) : "";
				if (json !== lastRectJson) { lastRectJson = json; try { bridge.setPetRect(json); } catch (e2) { } }
			} catch (e) { /* 上报失败静默：Android 侧保留旧矩形 */ }
		}, 300);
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
			registry: registry.map(function (r) { return slotName(r); }),
			stubs: Object.keys(stubs),
			lastError: window.__dshLastError || null,
			// 设置卡片槽的可触发 face（importFromFolder 等）：冒烟测试与真机 console 诊断用
			cardFaces: registry.filter(function (r) {
				var n = slotName(r).toLowerCase();
				return n.indexOf("sidebar") < 0 && n !== "main" && r.def && typeof r.def.inject === "function";
			}).map(function (r) { return { id: r.def.id || slotName(r), face: r.def.inject() }; })
		};
	};
})();
