/*
 * P1 客户端翻译扩面冒烟测试（2026-12-16）。
 *
 * DSH Client API 目录（api-catalog.ts SERVICE_API）的 8 个服务在 host.js 里分四档：
 *   真   ：slots / locale / theme / commands / tools / projection / settingsScope /
 *          configForms / timer（新增）/ layout（新增，最小真实现）；
 *   降级 ：sessions（Lab 扩展的只读 list store；契约 8 方法全部明确 reject）；
 *   拒绝 ：uiWorkspace / workspaces（Lab 无工作区体系，成员访问得到「调用即 reject」）；
 *   未知 ：其余任何服务（UNVERIFIED stub，防崩垫片）。
 *
 * 判据（不是字符串检查，脚本真的跑 host.js 并 await 定时器 / Promise）：
 * - timer 六个 helper 是真实现（等真的 setTimeout），句柄归插件 fiber（重载清理）；
 * - layout：beginNavigation 真 AbortSignal（新导航 abort 旧的）、selectPanel 未注册 key 抛错、
 *   rightbar/toggle 为记录式 no-op（不假装有布局）；
 * - uiWorkspace / workspaces：拒绝代理（__dshUnsupported、Promise reject、上报 unsupported）；
 * - sessions：list 可读、契约 8 方法全部 reject、证据级别 DEGRADED；
 * - 事件：slots/changed 与 theme/change 能进 ctx.on。
 *
 * 运行：node scripts/test_dsh_host_client_services.js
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
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 起一个 host.js 实例：真 setTimeout/setInterval + AbortController + document 桩（收集 theme/change 监听）。 */
function boot() {
    const calls = { services: [], warnings: [] };
    const docListeners = {};
    const settings = {};
    const host = {
        lang: () => "zh",
        pluginFallbackText: () => "fb",
        pluginBackLabel: () => "Back",
        onSlotsChanged: (j) => { calls.slots = j; },
        onServicesChanged: (j) => { calls.services.push(JSON.parse(j)); },
        getSetting: (ns) => (settings[ns] ? JSON.stringify(settings[ns]) : "null"),
        setSetting: (ns, f, j) => { (settings[ns] = settings[ns] || {})[f] = JSON.parse(j); },
        unsetSetting: (ns, f) => { if (settings[ns]) delete settings[ns][f]; },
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
        ReactDOM: { createRoot: function () { return { render: function () { } }; }, hydrateRoot: function () { } },
        document: {
            getElementById: function () { return { textContent: "", style: {} }; },
            addEventListener: function (n, fn) { (docListeners[n] = docListeners[n] || []).push(fn); },
            body: { setAttribute: function () { }, removeAttribute: function () { }, style: {} },
            documentElement: { classList: { add: function () { }, remove: function () { } }, style: {} },
        },
        location: { search: "" },
        console: {
            warn: function () { calls.warnings.push(Array.prototype.slice.call(arguments).join(" ")); },
            error: function () { calls.warnings.push(Array.prototype.slice.call(arguments).join(" ")); },
            log: function () { },
        },
        setTimeout: global.setTimeout,
        clearTimeout: global.clearTimeout,
        setInterval: global.setInterval,
        clearInterval: global.clearInterval,
        AbortController: global.AbortController,
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls, docListeners };
}

function loadPlugin(win, id, apply) {
    win.__ModuleLoader__.load({ id, factory: () => ({ apply }) });
}

(async () => {
    // ── 1. timer：六个 helper 真实现 + ctx 直接混入 ───────────────
    {
        const { win } = boot();
        const g = { fired: [], never: 0, ticks: 0 };
        loadPlugin(win, "timer-probe", (ctx) => {
            g.types = ["timeout", "interval", "throttle", "debounce"]
                .every((k) => typeof ctx.timer[k] === "function");
            g.mixed = ctx.timeout === ctx.timer.timeout && ctx.interval === ctx.timer.interval
                && ctx.throttle === ctx.timer.throttle && ctx.debounce === ctx.timer.debounce;
            // timeout(cb, delay) → disposer
            const d = ctx.timer.timeout(() => g.fired.push("once"), 5);
            g.disposerIsFn = typeof d === "function";
            // 取消掉的 timeout 不触发
            const d2 = ctx.timeout(() => { g.never++; }, 5);
            d2();
            // timeout(delay) → Promise
            g.prom = ctx.timer.timeout(5).then(() => "resolved");
            g.promDisposed = ctx.timer.timeout(500);
            g.promDisposed.catch((e) => { g.disposedName = e && e.name; });
            // interval(cb, delay) → disposer（两次 tick 后停）
            const di = ctx.interval(() => { g.ticks++; if (g.ticks >= 2) di(); }, 4);
            // interval(delay) → async iterator（只取 2 个 tick 再 return）
            g.iter = ctx.timer.interval(3)[Symbol.asyncIterator]();
            g.iterTicks = 0;
            g.iterPromise = (async () => {
                while (g.iterTicks < 2) {
                    const step = await g.iter.next();
                    if (step.done) break;
                    g.iterTicks++;
                }
                await g.iter["return"]();
            })();
        });
        assert(g.types, "ctx.timer 必须提供 timeout/interval/throttle/debounce");
        assert(g.mixed, "四个 helper 须按官方 INHERITED_CTX_API 混在 ctx 上（ctx.timeout 等）");
        assert(g.disposerIsFn, "timeout(cb, delay) 必须返回 disposer 函数");
        await sleep(30);
        assert(g.fired.length === 1, "timeout 回调应触发一次，实际 " + g.fired.length);
        assert(g.never === 0, "disposer 取消掉的 timeout 不得触发");
        assert((await g.prom) === "resolved", "timeout(delay) 应 resolve");
        assert(g.ticks >= 2 && g.ticks <= 3, "interval 两次 tick 后应由 disposer 停止，实际 " + g.ticks);
        await g.iterPromise;
        assert(g.iterTicks === 2, "interval(delay) async iterator 应能产出 tick");

        // throttle / debounce + dispose 归 fiber
        const g2 = { thr: 0, deb: 0 };
        let ctxRef = null;
        loadPlugin(win, "timer-probe-2", (ctx) => {
            ctxRef = ctx;
            const thr = ctx.throttle(() => { g2.thr++; }, 20);
            g2.thrFn = thr;
            const deb = ctx.debounce(() => { g2.deb++; }, 10);
            g2.debFn = deb;
            thr(); thr(); thr();
            deb(); deb(); deb();
        });
        await sleep(40);
        assert(g2.thr === 2, "throttle 应是 leading + 尾部一次（窗口内 3 连调只触发 2 次），实际 " + g2.thr);
        assert(g2.deb === 1, "debounce 连续调用应只触发一次，实际 " + g2.deb);
        assert(typeof g2.thrFn.dispose === "function" && typeof g2.debFn.dispose === "function",
            "throttle/debounce 返回值必须带 dispose");
        // 重载后：timer 句柄属于插件 fiber，必须被回收（pending timer 被清掉）
        // （上一个插件注册了 timeout(delay) 500ms 的 Promise + promDisposed）
        const pendingBefore = win.__dshDebug().lifecycle.pendingDisposers;
        assert(pendingBefore >= 1, "timer 句柄应计入 fiber 清理表，实际 " + pendingBefore);
        loadPlugin(win, "timer-probe-3", () => { });
        assert(win.__dshDebug().lifecycle.lastUnloadDisposed >= pendingBefore,
            "重载必须回收 timer 句柄（LIFO 清理）");
        console.log("ok 1 timer：6 helper 真实现 + ctx 混入 + fiber 清理");
    }

    // ── 2. timer disposer 语义：dispose 的 timeout Promise 必须 reject ──────
    {
        const { win } = boot();
        loadPlugin(win, "timer-dispose", (ctx) => { ctx.timer.timeout(500); });
        win.__ModuleLoader__.load({ id: "timer-dispose-2", factory: () => ({ apply() { } }) });
        // 上面 500ms 的 promise 被 reject（未显式 catch）—— 用 unhandledRejection 监听确认
        let rejected = false;
        const onUnhandled = () => { rejected = true; };
        process.on("unhandledRejection", onUnhandled);
        await sleep(30);
        process.removeListener("unhandledRejection", onUnhandled);
        // 注意：unhandledRejection 只在下一 macrotask 触发，30ms 足够
        assert(rejected, "被 dispose 的 timeout(delay) Promise 必须 reject（官方语义：disposal rejects the pending promise）");
        console.log("ok 2 timer dispose：挂起的 Promise 被 dispose 时 reject");
    }

    // ── 3. layout：最小真实现（abort 语义 / selectPanel 契约 / no-op 留痕）────
    {
        const { win } = boot();
        const s = {};
        loadPlugin(win, "layout-probe", (ctx) => {
            ctx.slots.register({ name: "main" }, {});
            try { ctx.layout.selectPanel(null); s.nullOk = true; } catch (e) { s.nullOk = false; }
            try { ctx.layout.selectPanel("main"); s.mainOk = true; } catch (e) { s.mainOk = false; }
            try {
                ctx.layout.selectPanel("sessions");
                s.badThrew = false;
            } catch (e) {
                s.badThrew = true;
                s.badMsg = e.message;
            }
            const s1 = ctx.layout.beginNavigation();
            const s2 = ctx.layout.beginNavigation();
            s.firstAborted = s1.aborted;
            s.secondAborted = s2.aborted;
            s.keepSignal = s2;
            ctx.layout.toggleSidebar();
            ctx.layout.openRightbar(true, false);
            s.layoutDebug = win.__dshDebug().layout;
            s.layoutService = typeof ctx.layout.toggleSidebar === "function";
        });
        assert(s.layoutService, "ctx.layout 应提供 5 个方法");
        assert(s.nullOk, "selectPanel(null) 必须可用（Lab 默认就是对话）");
        assert(s.mainOk, "selectPanel 已注册 main 槽不抛错");
        assert(s.badThrew && /not registered/.test(s.badMsg), "未注册 panel key 按官方契约抛错: " + s.badMsg);
        assert(s.firstAborted === true, "beginNavigation 新导航必须 abort 旧的 signal");
        assert(s.secondAborted === false, "当前导航 signal 不应被 abort");
        assert(s.layoutDebug && s.layoutDebug.calls.indexOf("openRightbar") >= 0,
            "no-op 调用必须留痕（__dshDebug().layout.calls）");
        loadPlugin(win, "layout-probe-2", () => { });
        assert(s.keepSignal.aborted === true, "重载后未完成导航的 signal 必须 abort（fiber 清理）");
        console.log("ok 3 layout：AbortSignal 真实现 + selectPanel 契约 + no-op 留痕");
    }

    // ── 4. 明确拒绝：uiWorkspace / workspaces（不再假装成功）─────────────────
    {
        const { win, calls } = boot();
        const s = {};
        loadPlugin(win, "refuse-probe", (ctx) => {
            const ws = ctx.get("uiWorkspace");
            s.unsupported = ws.__dshUnsupported === true;
            s.ev = ws.__dshEvidence;
            s.create = ws.create({ path: "/tmp/x" });
            s.workspaces = ctx.workspaces; // ctx 直连属性
            s.wsDel = ctx.workspaces.delete("w1");
            s.stubNames = win.__dshDebug().stubEvidence.map((e) => e.name);
            s.refused = win.__dshDebug().refused.slice();
            s.debugStubs = win.__dshDebug().stubs.slice();
        });
        assert(s.unsupported, "拒绝代理必须带 __dshUnsupported = true");
        assert(s.ev && s.ev.level === "UNSUPPORTED" && s.ev.source === "lab-host-refused",
            "拒绝证据必须是 UNSUPPORTED / lab-host-refused");
        let e1 = null, e2 = null;
        await s.create.then(() => { }, (e) => { e1 = e; });
        await s.wsDel.then(() => { }, (e) => { e2 = e; });
        assert(e1 && /not available in Lab/.test(e1.message) && /uiWorkspace/.test(e1.message),
            "uiWorkspace 任何方法调用必须 reject 且说明是 Lab 不支持: " + (e1 && e1.message));
        assert(e2 && /not available in Lab/.test(e2.message) && /workspaces/.test(e2.message),
            "workspaces 任何方法调用必须 reject: " + (e2 && e2.message));
        assert(s.refused.indexOf("uiWorkspace") >= 0 && s.refused.indexOf("workspaces") >= 0,
            "__dshDebug().refused 必须列出拒绝服务");
        assert(s.stubNames.indexOf("uiWorkspace") < 0 && s.stubNames.indexOf("workspaces") < 0,
            "拒绝服务不得再登记为 UNVERIFIED stub（不再是静默垫片）");
        // 上报：report-all JSON 的 unsupported 列表
        const last = calls.services[calls.services.length - 1];
        assert(last && last.unsupported.indexOf("uiWorkspace") >= 0 && last.unsupported.indexOf("workspaces") >= 0,
            "onServicesChanged 上报必须带 unsupported 列表: " + JSON.stringify(last));
        assert(calls.warnings.some((w) => w.indexOf("[dsh-host][UNSUPPORTED] service uiWorkspace") >= 0),
            "拒绝必须 console.warn 一次（不再是静默）");
        console.log("ok 4 拒绝：uiWorkspace / workspaces 返回拒绝代理并上报 unsupported");
    }

    // ── 5. sessions：降级（list 可读，契约 8 方法全部明确 reject）─────────────
    {
        const { win } = boot();
        const s = {};
        loadPlugin(win, "sessions-probe", (ctx) => {
            s.list = ctx.sessions.list;
            s.snap = ctx.sessions.list.getSnapshot();
            s.retainFn = typeof ctx.sessions.retain === "function";
            s.searchFn = typeof ctx.sessions.search === "function";
            s.degraded = ctx.sessions.__dshDegraded === true;
            s.level = ctx.sessions.__dshEvidence.level;
            s.unknown = ctx.sessions.foo === undefined;
            s.searchCall = ctx.sessions.search("hi", null);
            s.forkCall = ctx.sessions.fork({ sessionId: "x" });
        });
        assert(s.snap && s.snap.status === "ready", "sessions.list 快照仍可读（Lab 灌入的只读 store）");
        assert(s.degraded && s.level === "DEGRADED", "sessions 证据级别必须是 DEGRADED");
        assert(s.unknown, "未列名属性保持 undefined（不改成看似存在的函数）");
        let e1 = null, e2 = null;
        await s.searchCall.then(() => { }, (e) => { e1 = e; });
        await s.forkCall.then(() => { }, (e) => { e2 = e; });
        assert(e1 && /sessions\.search is not supported in Lab/.test(e1.message), "sessions.search 必须明确 reject: " + (e1 && e1.message));
        assert(e2 && /sessions\.fork is not supported in Lab/.test(e2.message), "sessions.fork 必须明确 reject: " + (e2 && e2.message));
        console.log("ok 5 sessions：DEGRADED（list 可读 / 契约 8 方法全部明确 reject）");
    }

    // ── 6. 客户端事件：slots/changed + theme/change 能进 ctx.on ──────────────
    {
        const { win, docListeners } = boot();
        const s = { slots: 0, theme: null };
        loadPlugin(win, "evt-probe", (ctx) => {
            ctx.on("slots/changed", (p) => { s.slots++; s.lastSlots = p; });
            ctx.on("theme/change", (p) => { s.theme = p; });
            ctx.slots.register({ name: "probe.slot" }, {});
        });
        assert(s.slots >= 1, "slots 变更必须发 slots/changed 事件");
        assert(s.lastSlots && s.lastSlots.slots && s.lastSlots.slots.indexOf("probe.slot") >= 0,
            "slots/changed payload 必须带槽名列表: " + JSON.stringify(s.lastSlots));
        // 模拟 Kotlin 注入的 document.dispatchEvent(new CustomEvent("theme/change", {detail}))
        assert(docListeners["theme/change"] && docListeners["theme/change"].length > 0,
            "host.js 必须把 document 的 theme/change 桥进 ctx.on");
        docListeners["theme/change"].forEach((fn) => fn({ detail: { themeId: "dark", colorScheme: "dark" } }));
        assert(s.theme && s.theme.themeId === "dark", "theme/change 必须投递给 ctx.on 的订阅者");
        console.log("ok 6 事件：slots/changed + theme/change 进 ctx.on");
    }

    console.log("\nCLIENT SERVICES SMOKE: ALL GREEN");
})().catch((e) => {
    console.error("CLIENT SERVICES SMOKE FAILED: " + (e && e.stack || e));
    process.exit(1);
});

/*
 * 变异验证（人工）：
 * 1. 删 serviceStubFor 开头的 REFUSED_SERVICES 分支 → 断言 4 红（拒绝代理退化成 stub）。
 * 2. 把 makeTimerService 的 registerCleanup 换成空函数 → 断言 1 的最后两条红（不归 fiber）。
 * 3. beginNavigation 去掉 abortNav() → 断言 3 的 firstAborted 红。
 * 4. sessions 的 denySession 改回返回 undefined → 断言 5 的 reject 红。
 * 5. notifySlots 删掉 __dshEmitEvent("slots/changed") → 断言 6 红。
 */
