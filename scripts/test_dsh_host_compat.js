/*
 * 兼容性冒烟测试（2026-11-25）：两个**真机发现**的 host.js 契约缺口回归。
 *
 * 背景：两处都是「单测全绿、真机必崩」的坑，因为测试里的人造插件写的是
 * 我们自己想象的调用形状，不是真实 dsh 插件的形状。
 *
 * 1) ctx.locale.bind(ns) —— dsh-pet 系插件写 `const t = ctx.locale.bind(NS)`。
 *    真 dsh 的 locale 是柯里化函数，bind 是自定义方法。若 locale 只是普通函数，
 *    `.bind` 命中 Function.prototype.bind（绑 this 不绑首参）⇒ t(key) 变成
 *    locale(key, undefined) ⇒ 返回 undefined ⇒ 调用方 .replace 崩（真机现象：
 *    overlay 显示 ⚠ Cannot read properties of undefined (reading 'replace')）。
 *
 * 2) ctx.slots.inject(name, function* () { yield ctx.slots.register(...) }) ——
 *    dsh-pet 用 generator 形态注册槽位。调用 generator 函数只产对象、body 不执行，
 *    必须迭代驱动，否则 registry 恒空（真机现象：插件已加载但 UI 完全不渲染）。
 *
 * 判据：这两条都必须「能红」——把 host.js 的 locale.bind 或 generator 迭代去掉，
 * 本测试立刻失败。
 *
 * 运行：node scripts/test_dsh_host_compat.js
 */
"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");

const hostPath = process.env.DSH_HOST_JS
    || path.join(__dirname, "..", "phone-app", "src", "main", "assets", "dsh_host", "host.js");
const source = fs.readFileSync(hostPath, "utf8");

function assert(cond, msg) {
    if (!cond) throw new Error("ASSERT FAILED: " + msg);
}

function boot() {
    const calls = { slots: [] };
    const host = {
        lang: () => "zh",
        pluginFallbackText: () => "fb",
        pluginBackLabel: () => "Back",
        onSlotsChanged: (j) => calls.slots.push(j),
        onServicesChanged: () => { },
        onCommandsChanged: () => { },
        onCommandOptions: () => { },
        getSetting: () => "null",
        setSetting: () => { },
        unsetSetting: () => { },
        openUrl: () => { },
    };
    const win = {
        LabHost: host,
        React: {
            createElement: function (type, props) {
                const p = Object.assign({}, props || {});
                if (arguments.length > 2) {
                    const kids = Array.prototype.slice.call(arguments, 2);
                    p.children = kids.length === 1 ? kids[0] : kids;
                }
                return { type: type, props: p };
            },
            Fragment: Symbol.for("react.fragment"),
            Component: function Component() { },
            useState: function (v) { return [v === undefined ? null : v, function () { }]; },
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: { getElementById: () => ({ textContent: "", style: {} }) },
        location: { search: "" },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; },
        clearTimeout: () => { },
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls };
}

function loadPlugin(win, id, apply) {
    win.__ModuleLoader__.load({ id, factory: () => ({ apply }) });
}

// ── 1. ctx.locale.bind(ns) 柯里化（真 dsh 形状）─────────────────
{
    const { win } = boot();
    const seen = {};
    loadPlugin(win, "locale-bind-probe", (ctx) => {
        // 真实插件的写法：先 register 字典，再 bind 出 t
        ctx.locale.register("probe-ns", {
            zh: { hello: "你好", modelTriggerAria: "选择模型：{model}" },
            en: { hello: "hello", modelTriggerAria: "Model: {model}" },
        });
        const t = ctx.locale.bind("probe-ns");
        seen.typeofT = typeof t;
        seen.hello = t("hello");
        seen.missing = t("no-such-key");
        // 真实崩点复现：dsh-pet 直接对 t(...) 返回值调 .replace
        try {
            seen.replaced = t("modelTriggerAria").replace("{model}", "gpt-4");
        } catch (e) {
            seen.replaceThrew = e.message;
        }
        // 另一个 ns 的 bind：host 刻意做「跨 ns 全局扫」（插件常把公共键并进自己 ns）
        const t2 = ctx.locale.bind("another-ns");
        seen.otherNs = t2("hello");
        seen.otherNsMissing = t2("only-in-probe-nowhere");
    });
    assert(seen.typeofT === "function", "locale.bind(ns) 必须返回函数（不是 Function.prototype.bind 的 this 绑定）");
    assert(seen.hello === "你好", "bind 后的 t(key) 取到字典译文，实际=" + JSON.stringify(seen.hello));
    assert(seen.missing === "no-such-key", "缺键回退键名（返回 undefined 会让调用方 .replace 崩），实际=" + JSON.stringify(seen.missing));
    assert(seen.replaceThrew === undefined, "对 t(...) 调 .replace 不得崩：" + seen.replaceThrew);
    assert(seen.replaced === "选择模型：gpt-4", "占位符替换语义正确，实际=" + JSON.stringify(seen.replaced));
    // 判据（2026-11-25 修正）：host 的 t 刻意做跨 ns 全局扫，别 ns bind 仍能命中公共键。
    // 这条不是「串味」——真 dsh 插件把公共文案并进自己 ns，跨 ns 回退是必需的容错。
    assert(seen.otherNs === "你好", "跨 ns 全局扫（设计如此），实际=" + JSON.stringify(seen.otherNs));
    assert(seen.otherNsMissing === "only-in-probe-nowhere", "任何字典都没有时回退键名，实际=" + JSON.stringify(seen.otherNsMissing));
    console.log("ok 1 ctx.locale.bind(ns) 柯里化（缺键回退键名，不返回 undefined）");
}

// ── 2. 对象 API 不回归（老插件用 ctx.locale.register/t/subscribe）───
{
    const { win } = boot();
    const seen = {};
    loadPlugin(win, "locale-object-probe", (ctx) => {
        ctx.locale.register("obj-ns", { zh: { a: "甲" }, en: { a: "A" } });
        seen.viaT = ctx.locale.t("a", "obj-ns");
        seen.viaCall = ctx.locale("obj-ns", "a");
        seen.hasGetSnapshot = typeof ctx.locale.getSnapshot === "function";
        let fired = 0;
        const off = ctx.locale.subscribe(() => { fired += 1; });
        ctx.locale.register("obj-ns", { zh: { a: "乙" }, en: { a: "B" } });
        seen.fired = fired;
        off();
        ctx.locale.register("obj-ns", { zh: { a: "丙" }, en: { a: "C" } });
        seen.firedAfterOff = fired;
        seen.snapshotLang = ctx.locale.getSnapshot().lang;
    });
    assert(seen.viaT === "甲", "locale.t(key, ns) 对象用法保持可用，实际=" + JSON.stringify(seen.viaT));
    assert(seen.viaCall === "甲", "locale(ns, key) 直接调用保持可用，实际=" + JSON.stringify(seen.viaCall));
    assert(seen.hasGetSnapshot, "getSnapshot 仍挂在 locale 上");
    assert(seen.fired === 1, "subscribe 收字典变更，实际=" + seen.fired);
    assert(seen.firedAfterOff === 1, "退订后不再触发，实际=" + seen.firedAfterOff);
    assert(seen.snapshotLang === "zh", "快照语言来自宿主 lang()");
    console.log("ok 2 ctx.locale 对象 API 无回归（register/t/subscribe/getSnapshot）");
}

// ── 3. slots.inject 的 generator 形态（dsh-pet 形状）─────────────
{
    const { win, calls } = boot();
    loadPlugin(win, "slot-generator-probe", (ctx) => {
        ctx.slots.inject("shell.overlay", function* () {
            yield ctx.slots.register({ name: "shell.overlay", id: "pet", order: 1000 }, () => null);
        });
        ctx.slots.inject("settings.section", function* () {
            yield ctx.slots.register({ name: "settings.section", id: "pet-config", order: 30 }, () => null);
            yield ctx.slots.register({ name: "settings.section", id: "pet-extra", order: 31 }, () => null);
        });
    });
    const reg = win.__dshDebug().registry;
    assert(reg.length === 3, "generator 里的 register 必须真的执行（3 条），实际=" + JSON.stringify(reg));
    assert(reg[0] === "shell.overlay" && reg[1] === "settings.section", "注册顺序按 yield 顺序，实际=" + JSON.stringify(reg));
    // report-all：注册必须上报给 Kotlin（否则 Compose 不知道要挂 overlay 页）
    const last = JSON.parse(calls.slots[calls.slots.length - 1]);
    assert(last.slots.length === 3, "generator 注册也要触发 onSlotsChanged 上报，实际=" + JSON.stringify(last.slots));
    console.log("ok 3 slots.inject generator 形态被迭代驱动（yield 出的 register 全部生效并上报）");
}

// ── 4. 普通函数形态不回归 + disposer 回收 ────────────────────────
{
    const { win } = boot();
    let handle = null;
    let disposeCalls = 0;
    loadPlugin(win, "slot-plain-probe", (ctx) => {
        handle = ctx.slots.inject("main", () => {
            const reg = ctx.slots.register({ name: "main", id: "pane" }, () => null);
            disposeCalls += 1;
            return reg;
        });
    });
    assert(win.__dshDebug().registry.length === 1, "普通函数 factory 仍生效，实际=" + JSON.stringify(win.__dshDebug().registry));
    handle.dispose();
    assert(disposeCalls === 1, "普通形态 disposer 回收到 factory 返回的句柄，实际=" + disposeCalls);
    assert(win.__dshDebug().registry.length === 0, "dispose 后注册表清空，实际=" + JSON.stringify(win.__dshDebug().registry));
    console.log("ok 4 slots.inject 普通函数形态无回归（返回句柄被 dispose 回收）");
}

// ── 5. generator 的 disposer 也要能回收 ────────────────────────
{
    const { win } = boot();
    let genHandle = null;
    loadPlugin(win, "slot-generator-dispose-probe", (ctx) => {
        genHandle = ctx.slots.inject("shell.overlay", function* () {
            yield ctx.slots.register({ name: "shell.overlay", id: "a" }, () => null);
            yield ctx.slots.register({ name: "shell.overlay", id: "b" }, () => null);
        });
    });
    assert(win.__dshDebug().registry.length === 2, "先注册 2 条");
    genHandle.dispose();
    assert(win.__dshDebug().registry.length === 0, "generator 形态 dispose 后两条都要回收，实际=" + JSON.stringify(win.__dshDebug().registry));
    console.log("ok 5 generator 形态 disposer 回收全部 yield 句柄");
}

// ── 6. overlay 画布只画画布槽（dsh-pet 的 settings.section 不得上画布）────
{
    const { win } = boot();
    loadPlugin(win, "slot-canvas-probe", (ctx) => {
        ctx.slots.register({ name: "shell.overlay", id: "pet" }, () => null);
        ctx.slots.register({ name: "settings.section", id: "pet-config" }, () => null);
        ctx.slots.register({ name: "sidebar.panelList", id: "x" }, () => null);
        ctx.slots.register({ name: "main", id: "y" }, () => null);
        ctx.slots.register({ name: "app.command.dialog", id: "z" }, () => null);
        ctx.slots.register({ name: "some.vendor.canvas", id: "w" }, () => null);
    });
    const dbg = win.__dshDebug();
    assert(dbg.registry.length === 6, "六条槽都注册成功，实际=" + JSON.stringify(dbg.registry));
    // 判据：画布排除设置页/侧栏/命令家族；未知槽名保持兜底放行
    const excluded = dbg.canvasExcludedSlots;
    assert(excluded.indexOf("settings.section") >= 0, "settings.section 必须排除出画布");
    assert(excluded.indexOf("sidebar.panelList") >= 0, "sidebar.panelList 必须排除");
    assert(excluded.indexOf("main") >= 0, "main 必须排除");
    assert(excluded.indexOf("app.command.dialog") >= 0, "命令弹层必须排除");
    assert(excluded.indexOf("shell.overlay") < 0, "shell.overlay 必须在画布上");
    assert(excluded.indexOf("some.vendor.canvas") < 0, "未知槽名兜底放行（各家 overlay 槽名不一）");
    console.log("ok 6 overlay 画布槽筛选（设置/侧栏/命令家族排除，overlay 与未知槽放行）");
}

// ── 7. overlay 移动端拖拽：注入 touch-action:none（2026-11-25 真机）───────
// 真机现象：桌宠只响应点击、拖拽无效。根因是浏览器 touch-action:auto 把手指滑动
// 识别成滚动 → pointercancel 掐断插件 setPointerCapture。注入 CSS 规则后拖拽生效。
{
    const styles = [];
    const created = [];
    const head = { appendChild: (n) => styles.push(n) };
    const doc = {
        body: { style: {} },
        documentElement: { appendChild: (n) => styles.push(n) },
        getElementById: () => ({ textContent: "", style: {}, getBoundingClientRect: () => ({ width: 0, height: 0, left: 0, top: 0, right: 0, bottom: 0 }) }),
        querySelectorAll: () => [],
        createElement: (tag) => {
            const n = { tag, style: {}, id: "", textContent: "" };
            created.push(n);
            return n;
        },
        head,
        addEventListener: () => { },
    };
    const host = {
        lang: () => "zh", pluginFallbackText: () => "fb", pluginBackLabel: () => "Back",
        onSlotsChanged: () => { }, onServicesChanged: () => { }, onCommandsChanged: () => { },
        onCommandOptions: () => { }, getSetting: () => "null", setSetting: () => { },
        unsetSetting: () => { }, openUrl: () => { },
    };
    const win = {
        LabHost: host,
        React: {
            createElement: function (type, props) {
                const p = Object.assign({}, props || {});
                if (arguments.length > 2) {
                    const kids = Array.prototype.slice.call(arguments, 2);
                    p.children = kids.length === 1 ? kids[0] : kids;
                }
                return { type, props: p };
            },
            Fragment: Symbol.for("react.fragment"), Component: function () { },
            useState: function (v) { return [v === undefined ? null : v, function () { }]; },
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: doc,
        location: { search: "?mode=overlay&proxyPort=12345" },
        setInterval: () => 0, clearInterval: () => { },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; }, clearTimeout: () => { },
    };
    win.window = win;
    vm.runInContext(source, vm.createContext(win), { filename: "host.js" });
    const styleNode = styles.find((n) => n.id === "__lab_overlay_touch_action");
    assert(styleNode, "overlay 模式必须注入 touch-action 样式节点");
    assert(/touch-action\s*:\s*none\s*!important/.test(styleNode.textContent),
        "样式必须含 touch-action:none !important（覆盖插件内联样式），实际=" + styleNode.textContent);
    assert(styleNode.textContent.indexOf("#root *") >= 0,
        "规则必须匹配插件动态渲染的所有子元素，实际=" + styleNode.textContent);
    console.log("ok 7 overlay 注入 touch-action:none !important（移动端拖拽不滚页面）");
}

// ── 8. overlay 双击转右键：dblclick → 合成 contextmenu（2026-11-25 真机）──
// 真机现象：触摸双击产生可信 dblclick，但桌宠右键菜单绑的是 contextmenu。
// 把 dblclick 翻译成合成 contextmenu（isTrusted=false 也能触发 React 委托的 onContextMenu）。
{
    const listeners = {};
    const head = { appendChild: () => { } };
    const doc = {
        body: { style: {} },
        documentElement: { appendChild: () => { } },
        getElementById: () => ({ textContent: "", style: {}, getBoundingClientRect: () => ({ width: 0, height: 0, left: 0, top: 0, right: 0, bottom: 0 }) }),
        querySelectorAll: () => [],
        createElement: (tag) => ({ tag, style: {}, id: "", textContent: "" }),
        head,
        addEventListener: (type, fn) => { listeners[type] = fn; },
    };
    function MouseEvent(type, init) { this.type = type; Object.assign(this, init || {}); }
    let selectionText = "";
    const host = {
        lang: () => "zh", pluginFallbackText: () => "fb", pluginBackLabel: () => "Back",
        onSlotsChanged: () => { }, onServicesChanged: () => { }, onCommandsChanged: () => { },
        onCommandOptions: () => { }, getSetting: () => "null", setSetting: () => { },
        unsetSetting: () => { }, openUrl: () => { },
    };
    const win = {
        LabHost: host, MouseEvent,
        React: {
            createElement: function (type, props) {
                const p = Object.assign({}, props || {});
                if (arguments.length > 2) {
                    const kids = Array.prototype.slice.call(arguments, 2);
                    p.children = kids.length === 1 ? kids[0] : kids;
                }
                return { type, props: p };
            },
            Fragment: Symbol.for("react.fragment"), Component: function () { },
            useState: function (v) { return [v === undefined ? null : v, function () { }]; },
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: doc,
        getSelection: () => ({ toString: () => selectionText }),
        location: { search: "?mode=overlay&proxyPort=12345" },
        setInterval: () => 0, clearInterval: () => { },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; }, clearTimeout: () => { },
    };
    win.window = win;
    vm.runInContext(source, vm.createContext(win), { filename: "host.js" });
    assert(typeof listeners.dblclick === "function", "overlay 模式必须注册 dblclick 转右键 handler");

    const dispatched = [];
    const target = (tag) => ({
        nodeType: 1, tagName: tag || "DIV", isContentEditable: false,
        dispatchEvent: (e) => { dispatched.push(e); },
    });
    // 正例：普通元素双击 → 派发 contextmenu（button=2、bubbles）
    listeners.dblclick({ target: target(), clientX: 12, clientY: 34 });
    assert(dispatched.length === 1, "双击普通元素必须派发 1 个合成事件");
    assert(dispatched[0].type === "contextmenu", "合成事件类型必须是 contextmenu，实际=" + dispatched[0].type);
    assert(dispatched[0].button === 2 && dispatched[0].bubbles === true,
        "合成 contextmenu 必须 button=2 且可冒泡（React 委托在 #root 才能收到）");
    assert(dispatched[0].clientX === 12 && dispatched[0].clientY === 34, "必须透传双击坐标");
    // 负例：按钮/可编辑/选中文本 → 不干扰原生双击语义
    dispatched.length = 0;
    listeners.dblclick({ target: target("BUTTON"), clientX: 0, clientY: 0 });
    assert(dispatched.length === 0, "按钮双击不得合成 contextmenu");
    const editable = target(); editable.isContentEditable = true;
    listeners.dblclick({ target: editable, clientX: 0, clientY: 0 });
    assert(dispatched.length === 0, "可编辑区双击不得合成 contextmenu");
    selectionText = "选中的词";
    listeners.dblclick({ target: target(), clientX: 0, clientY: 0 });
    assert(dispatched.length === 0, "有选中文本时双击（选词）不得合成 contextmenu");
    console.log("ok 8 overlay 双击转右键（dblclick→contextmenu，按钮/选词不干扰）");
}

console.log("\nCOMPAT SMOKE: ALL GREEN");

/*
 * 变异验证（人工，2026-11-25 已跑）：
 * 1. 删 `locale.bind = function (ns) {...}` → 断言 1 红（typeofT 变成 "function" 但
 *    hello 得到 undefined；实际表现为 replaceThrew 有值）。
 * 2. `locale.bind` 改成 `locale.bind = Function.prototype.bind`（即不覆盖）→ 断言 1 红。
 * 3. 删 slots.inject 里的 generator 迭代分支 → 断言 3 红（registry 0 条）。
 * 4. generator 迭代分支只 `next()` 一次 → 断言 3 红（3 条变 2 条以内）。
 * 5. 迭代时丢弃 yield 值（不收集 disposer）→ 断言 5 红（dispose 后仍剩 2 条）。
 */
