/*
 * B2 冒烟测试（2026-11-24）：host.js 的 seat 模式过滤 + notifySlots 槽位上报。
 *
 * 官方契约：seat 是具名洞（SlotMap 精确槽名）；插件重载必须回收旧槽位
 * （C-M3 LIFO），占位信息随之上报收敛（report-all）。
 *
 * 真跑 host.js（Node VM）：装载插件注册 dock/brand/settings 三个槽，
 * 断言 ①seat=conversation.input.dock 时只渲染 dock 槽；②notifySlots 把全量
 * 槽名报给 bridge.onSlotsChanged；③dispose 槽位后上报收敛 + 渲染变空。
 * 变异验证见文件尾注释。
 *
 * 运行：node scripts/test_dsh_host_seat.js
 */
"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");

const hostPath = process.env.DSH_HOST_JS
    || path.join(__dirname, "..", "phone-app", "src", "main", "assets", "dsh_host", "host.js");
const source = fs.readFileSync(hostPath, "utf8");

function boot(seatQuery) {
    const slotReports = [];
    const win = {
        LabHost: {
            lang: () => "zh",
            pluginFallbackText: () => "fallback",
            pluginBackLabel: () => "Back",
            onSlotsChanged: (json) => slotReports.push(json),
        },
        React: {
            // createElement 收 varargs children（host.js 的 Fragment 分支用 3 参形态）
            createElement: function (type, props) {
                var p = Object.assign({}, props || {});
                if (arguments.length > 2) {
                    var kids = Array.prototype.slice.call(arguments, 2);
                    p.children = kids.length === 1 ? kids[0] : kids;
                }
                return { type: type, props: p };
            },
            Fragment: Symbol.for("react.fragment"),
            Component: function Component() { },
            useState: function (v) { return [v === undefined ? null : v, function () { }]; },
        },
        ReactDOM: {
            createRoot: function () {
                return {
                    // stub 渲染：组件函数调用一层（App 返回值即渲染树），其余透传
                    render: function (el) {
                        win.__lastRendered = typeof el.type === "function" ? el.type(el.props) : el;
                    },
                };
            },
            hydrateRoot: function () { },
        },
        document: { getElementById: function () { return { textContent: "", style: {} }; } },
        location: { search: seatQuery },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: function (fn) { fn(); return 0; },
        clearTimeout: () => { },
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, slotReports };
}

function assert(cond, msg) {
    if (!cond) throw new Error("ASSERT FAILED: " + msg);
}

// 通用插件：注册三个槽（dock / brand / settings）；组件用**函数引用**登记，
// 断言在渲染树里按引用查（stub React 不调组件函数，字符串内容不在树里）
function makePlugin(comps) {
    return {
        apply: function (ctx) {
            ctx.slots.inject("dock", () => ctx.slots.register(
                { name: "conversation.input.dock" },
                comps.dock
            ));
            ctx.slots.inject("brand", () => ctx.slots.register(
                { name: "sidebar.brand.mark" },
                comps.brand
            ));
            ctx.slots.inject("settings", () => ctx.slots.register(
                { name: "settings.general.item" },
                comps.settings
            ));
        },
    };
}

/** 渲染树里是否出现组件函数 fn（type 精确匹配，children 递归）。 */
function treeHas(el, fn) {
    if (!el || typeof el !== "object") return false;
    if (Array.isArray(el)) return el.some(function (e) { return treeHas(e, fn); });
    if (el.type === fn) return true;
    return treeHas(el.props ? el.props.children : null, fn);
}

function newComps() {
    return {
        dock: function () { },
        brand: function () { },
        settings: function () { },
    };
}

// ── 1. seat 模式：只渲染精确命中的槽 ──────────────────────────
{
    const comps = newComps();
    const { win } = boot("?seat=conversation.input.dock");
    win.__ModuleLoader__.load({ id: "seat-probe", factory: () => makePlugin(comps) });
    const dbg = win.__dshDebug();
    assert(dbg.seatMode === "conversation.input.dock", "seatMode 诊断 = URL 里的槽名");
    assert(dbg.registry.length === 3, "注册表仍有全量 3 条（渲染过滤不改注册面）: " + dbg.registry);

    // 渲染树里只有 dock 组件（ErrorBoundary 包裹 → children 递归查引用）
    assert(treeHas(win.__lastRendered, comps.dock), "seat 模式渲染了 dock 槽组件");
    assert(!treeHas(win.__lastRendered, comps.brand), "seat 模式不渲染 brand 槽");
    assert(!treeHas(win.__lastRendered, comps.settings), "seat 模式不渲染 settings 槽");
    console.log("ok 1 seat 模式精确过滤（dock in, brand/settings out）");
}

// ── 2. notifySlots：全量槽名上报 + 去重 ────────────────────────
{
    const { win, slotReports } = boot("");
    win.__ModuleLoader__.load({ id: "report-probe", factory: () => makePlugin(newComps()) });
    assert(slotReports.length >= 1, "onSlotsChanged 被调过");
    const last = JSON.parse(slotReports[slotReports.length - 1]);
    assert(last.pluginId === "report-probe", "上报带插件 id");
    last.slots.sort();
    assert(
        JSON.stringify(last.slots) === JSON.stringify([
            "conversation.input.dock", "settings.general.item", "sidebar.brand.mark",
        ]),
        "上报是全量槽名表: " + JSON.stringify(last.slots),
    );
    const count = slotReports.length;
    // 重载会 dispose + register，中间态（空→1→2→3）各自都是不同内容——去重的
    // 真不变式是「相邻两条不重复」，而不是总量上限（总量随槽位数线性增长是协议本身的形状）。
    win.__ModuleLoader__.load({ id: "report-probe", factory: () => makePlugin(newComps()) });
    for (let i = 1; i < slotReports.length; i++) {
        assert(slotReports[i] !== slotReports[i - 1],
            "相邻上报必须内容去重: [" + (i - 1) + "]==[" + i + "] " + slotReports[i]);
    }
    assert(slotReports.length > count, "重载后仍有新上报");
    console.log("ok 2 notifySlots report-all + 相邻内容去重（重载回收也收敛）");
}

// ── 3. dispose 回收：槽位摘除 → 上报收敛 → seat 渲染变空 ───────
{
    const { win, slotReports } = boot("?seat=conversation.input.dock");
    const loader = win.__ModuleLoader__;
    loader.load({ id: "dispose-probe", factory: () => makePlugin(newComps()) });
    // 重载是同步的：旧实例 LIFO 回收（上报逐条收敛到空表）→ 新实例再注册（回升到 3）。
    // 判据 = 这批上报里出现过空表（旧实例被完整回收的证据）+ 终态是新插件的全量。
    const afterLoad = JSON.parse(slotReports[slotReports.length - 1]);
    assert(afterLoad.pluginId === "dispose-probe", "新实例 id 已上报");
    assert(afterLoad.slots.length === 3, "新实例 3 槽再上报");
    assert(slotReports.some(function (j) { return JSON.parse(j).slots.length === 0; }),
        "重载中途出现过空表（旧实例全量回收）");

    // handle.dispose 摘掉 dock 槽 → 上报收敛 + seat 渲染为空（Fragment 无 children）
    let disposed = false;
    const probes = [];
    let disposeProbeComp = null;
    loader.load({
        id: "dispose-handle",
        factory: () => ({
            apply: function (ctx) {
                probes.push(ctx.slots.inject("d", () => ctx.slots.register(
                    { name: "conversation.input.dock" },
                    function disposeProbeComp() { }
                )));
            },
        }),
    });
    probes[0].dispose();
    const gone = JSON.parse(slotReports[slotReports.length - 1]);
    assert(!gone.slots.includes("conversation.input.dock"), "dispose 后上报不再含 dock: " + JSON.stringify(gone.slots));
    assert(!treeHas(win.__lastRendered, disposeProbeComp), "seat 渲染已无 dock 组件");
    console.log("ok 3 dispose 回收 → 上报收敛 → seat 渲染变空");
}

// ── 4. seat 模式不做 stub 捕获兜底 ─────────────────────────────
{
    const comps = newComps();
    const { win } = boot("?seat=conversation.input.dock");
    win.__ModuleLoader__.load({
        id: "stub-probe",
        factory: () => ({
            apply: function (ctx) {
                // 经 ctx.inject 拿未知服务（stub 捕获路径）——seat 模式必须不渲染它
                ctx.inject(["conversation"], () => { });
                ctx.slots.inject("s", () => ctx.slots.register(
                    { name: "conversation.input.dock" },
                    comps.dock
                ));
            },
        }),
    });
    assert(treeHas(win.__lastRendered, comps.dock), "真实注册的槽渲染");
    const dbg = win.__dshDebug();
    assert(dbg.registry.length === 1, "seat 模式注册面只有真实槽: " + JSON.stringify(dbg.registry));
    console.log("ok 4 seat 模式无 stub 捕获兜底（诚实空座）");
}

// ── 5. 槽名切换：不同 seat URL 渲染不同槽（同 client 多 seat 并存是合法的）──
{
    const comps = newComps();
    const a = boot("?seat=conversation.input.dock");
    a.win.__ModuleLoader__.load({ id: "multi", factory: () => makePlugin(comps) });
    assert(treeHas(a.win.__lastRendered, comps.dock), "dock seat 渲染 dock");
    assert(!treeHas(a.win.__lastRendered, comps.brand), "dock seat 不渲染 brand");

    const b = boot("?seat=sidebar.brand.mark");
    b.win.__ModuleLoader__.load({ id: "multi", factory: () => makePlugin(comps) });
    assert(treeHas(b.win.__lastRendered, comps.brand), "brand seat 渲染 brand");
    assert(!treeHas(b.win.__lastRendered, comps.dock), "brand seat 不渲染 dock");

    // 未知 seat 槽名（插件没注册）：诚实空座，不回落渲染别的槽
    const c = boot("?seat=conversation.input.left");
    c.win.__ModuleLoader__.load({ id: "multi", factory: () => makePlugin(comps) });
    assert(!treeHas(c.win.__lastRendered, comps.dock), "未注册的 seat 槽不回落渲染他槽");
    assert(!treeHas(c.win.__lastRendered, comps.brand), "未注册的 seat 槽不回落渲染他槽（brand）");
    console.log("ok 5 同 client 多 seat 并存 + 未注册槽诚实空座");
}

// ── 6. B3：顶栏 utilities + 品牌 mark 两个座位的槽名 ────────────
{
    const comps = newComps();
    const headerComp = function headerUtilComp() { };
    const brandComp = function brandMarkComp() { };

    // 顶栏 utilities（single 型）
    const h = boot("?seat=conversation.session.header.utilities");
    h.win.__ModuleLoader__.load({
        id: "b3",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("u", () => ctx.slots.register(
                    { name: "conversation.session.header.utilities" }, headerComp,
                ));
                ctx.slots.inject("d", () => ctx.slots.register(
                    { name: "conversation.input.dock" }, comps.dock,
                ));
            },
        }),
    });
    assert(treeHas(h.win.__lastRendered, headerComp), "顶栏 seat 渲染 utilities 组件");
    assert(!treeHas(h.win.__lastRendered, comps.dock), "顶栏 seat 不渲染 dock（跨座不串）");
    const hdbg = h.win.__dshDebug();
    assert(hdbg.registry.length === 2, "注册面仍是全量 2 条（过滤只在渲染侧）");

    // 品牌 mark（BRAND 座同时收三个槽名，Lab 只取 sidebar.brand.mark）
    const b = boot("?seat=sidebar.brand.mark");
    b.win.__ModuleLoader__.load({
        id: "b3",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("m", () => ctx.slots.register({ name: "sidebar.brand.mark" }, brandComp));
                ctx.slots.inject("hn", () => ctx.slots.register({ name: "sidebar.brand.name" }, comps.brand));
            },
        }),
    });
    assert(treeHas(b.win.__lastRendered, brandComp), "品牌 seat 渲染 mark 组件");
    assert(!treeHas(b.win.__lastRendered, comps.brand), "品牌 seat 不渲染 brand.name（精确匹配）");
    console.log("ok 6 B3 顶栏 utilities / 品牌 mark 两座位独立过滤");
}

// ── 7. 第十二批：会话体内槽 + slotMeta 声明上报 ─────────────────
{
    // turnTail：普通 list 型，报了就该在渲染面出现
    const comps = newComps();
    const tailComp = function turnTailComp() { };
    const t = boot("?seat=conversation.chat.turnTail");
    t.win.__ModuleLoader__.load({
        id: "turn-tail",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("t", () => ctx.slots.register(
                    { name: "conversation.chat.turnTail" }, tailComp,
                ));
                ctx.slots.inject("d", () => ctx.slots.register(
                    { name: "conversation.input.dock" }, comps.dock,
                ));
            },
        }),
    });
    assert(treeHas(t.win.__lastRendered, tailComp), "turnTail seat 渲染尾巴组件");
    assert(!treeHas(t.win.__lastRendered, comps.dock), "turnTail seat 不渲染 dock（跨座不串）");

    // fence：def 带 language ⇒ 上报 slotMeta（Lab 靠它决定接管哪种代码块）
    const fenceBoot = boot("");
    const fenceComp = function fenceComp() { };
    fenceBoot.win.__ModuleLoader__.load({
        id: "fence-probe",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("f", () => ctx.slots.register(
                    { name: "conversation.chat.markdown.fence", language: "Mermaid" }, fenceComp,
                ));
            },
        }),
    });
    const withMeta = JSON.parse(fenceBoot.slotReports[fenceBoot.slotReports.length - 1]);
    assert(withMeta.slots.indexOf("conversation.chat.markdown.fence") >= 0, "fence 槽已上报");
    assert(withMeta.slotMeta && withMeta.slotMeta["conversation.chat.markdown.fence"],
        "带语言的 fence 上报 slotMeta: " + JSON.stringify(withMeta.slotMeta));
    assert(
        withMeta.slotMeta["conversation.chat.markdown.fence"].languages.join(",") === "Mermaid",
        "语言原样上报（大小写归一在 Kotlin 侧做）",
    );

    // fence 没声明语言 ⇒ 不上报 slotMeta 键（Kotlin 侧即"不接管任何块"）
    const noLangBoot = boot("");
    noLangBoot.win.__ModuleLoader__.load({
        id: "fence-nolang",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("f", () => ctx.slots.register(
                    { name: "conversation.chat.markdown.fence" }, fenceComp,
                ));
            },
        }),
    });
    const noMeta = JSON.parse(noLangBoot.slotReports[noLangBoot.slotReports.length - 1]);
    assert(noMeta.slots.indexOf("conversation.chat.markdown.fence") >= 0, "槽照常上报");
    assert(!noMeta.slotMeta["conversation.chat.markdown.fence"],
        "未声明语言的 fence 不产生 slotMeta（fail-closed）: " + JSON.stringify(noMeta.slotMeta));

    // languages 数组形态
    const arrBoot = boot("");
    arrBoot.win.__ModuleLoader__.load({
        id: "fence-arr",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("f", () => ctx.slots.register(
                    { name: "conversation.chat.markdown.fence", languages: ["mermaid", "dot"] }, fenceComp,
                ));
            },
        }),
    });
    const arrMeta = JSON.parse(arrBoot.slotReports[arrBoot.slotReports.length - 1]);
    assert(
        arrMeta.slotMeta["conversation.chat.markdown.fence"].languages.join(",") === "mermaid,dot",
        "languages 数组上报: " + JSON.stringify(arrMeta.slotMeta),
    );

    // 非 fence 槽即使带 language 也不进 slotMeta（不污染诊断口）
    const otherBoot = boot("");
    otherBoot.win.__ModuleLoader__.load({
        id: "other-slot",
        factory: () => ({
            apply: function (ctx) {
                ctx.slots.inject("d", () => ctx.slots.register(
                    { name: "conversation.input.dock", language: "mermaid" }, fenceComp,
                ));
            },
        }),
    });
    const otherMeta = JSON.parse(otherBoot.slotReports[otherBoot.slotReports.length - 1]);
    assert(Object.keys(otherMeta.slotMeta).length === 0,
        "只有 fence 槽采集 slotMeta: " + JSON.stringify(otherMeta.slotMeta));
    console.log("ok 7 会话体内槽（turnTail 渲染 / fence slotMeta 三种形态 / 未声明不上报）");
}

console.log("\nSEAT SMOKE: ALL GREEN");

/*
 * 变异验证（人工做，删对应逻辑应看到红）：
 * 1. 删 App() 的 SEAT_NAME 分支 → 断言 1 红（brand/settings 漏进 seat 渲染）。
 * 2. 删 scheduleRender 里的 notifySlots() 调用 → 断言 2 红（0 条上报）。
 * 3. notifySlots 里去掉 lastSlotsJson 去重 → 断言 2 的 ≤count+2 红（刷屏）。
 * 4. 删 load() 的 activePluginId 赋值 → 断言 2/3 的 pluginId 红。
 */
