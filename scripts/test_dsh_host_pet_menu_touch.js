/*
 * overlay 分级菜单触摸语义回归（2026-11-25 真机取证）
 *
 * 真机现象：双击弹出的右键菜单，一级正常；二级要长按才展开；三级点了没反应。
 * 真机日志（tap_log.txt）实测链路：
 *   轻点二级「玩耍▸」→ 插件靠 mouseenter 打开三级面板 → 面板**翻转到左侧、正好压在指尖**
 *   → 该次按压的合成 click 落到三级叶子「优雅女仆舞」上（menu 随即 close，看起来"没反应"）；
 *   另一次按压里 Android 原生长按 contextmenu 在三级项上触发 ⇒ 用户误以为"要长按才行"。
 * 另：菜单项 touch-action 实测为 auto（portal 挂 body 下，旧 CSS 只盖 body/#root 子树）。
 *
 * 修复判据（都必须能红）：
 *   ① touch-action 必须覆盖 .dsh-pet-menu；
 *   ② 同一次按压里"因打开子菜单而换到别的元素"的 click 必须被吞掉；
 *   ③ 轻点 branch 但没合成 hover 时，pointerup 补发 mouseenter；
 *   ④ 菜单内部双击不翻译成 contextmenu（否则菜单自己重开一遍）。
 * 运行：node scripts/test_dsh_host_pet_menu_touch.js
 */
"use strict";
const fs = require("fs");
const path = require("path");
const vm = require("vm");
const assert = require("assert");

const hostPath = process.env.DSH_HOST_JS
    || path.join(__dirname, "..", "phone-app", "src", "main", "assets", "dsh_host", "host.js");
const source = fs.readFileSync(hostPath, "utf8");

/* ── 极简 DOM：够 host.js 的 overlay 注入段跑起来，并能回放事件 ── */
function makeNode(opts) {
    opts = opts || {};
    const node = {
        nodeType: 1,
        tagName: opts.tagName || "DIV",
        className: opts.className || "",
        isContentEditable: false,
        style: {},
        id: opts.id || "",
        textContent: opts.textContent || "",
        _parent: opts.parent || null,
        _handlers: {},
        classList: {
            contains: (c) => String(node.className).split(/\s+/).indexOf(c) >= 0,
            add: (c) => { node.className = (node.className + " " + c).trim(); },
        },
        closest(sel) {
            const want = String(sel).replace(/^\./, "").split(".").filter(Boolean);
            let n = node;
            while (n && n.nodeType === 1) {
                const have = String(n.className || "").split(/\s+/).filter(Boolean);
                if (want.every((w) => have.indexOf(w) >= 0)) return n;
                n = n._parent;
            }
            return null;
        },
        appendChild() {},
        getBoundingClientRect() {
            return { left: 0, top: 0, width: 0, height: 0, right: 0, bottom: 0 };
        },
        addEventListener(type, fn) {
            (node._handlers[type] = node._handlers[type] || []).push(fn);
        },
        removeEventListener() {},
        dispatchEvent(ev) {
            (node._handlers[ev.type] || []).slice().forEach((fn) => fn(ev));
            return true;
        },
    };
    return node;
}

function makeEvent(type, props) {
    const ev = Object.assign({
        type, target: null, clientX: 0, clientY: 0, button: 0, buttons: 0,
        defaultPrevented: false, _stopped: false, _immediate: false,
        preventDefault() { ev.defaultPrevented = true; },
        stopPropagation() { ev._stopped = true; },
        stopImmediatePropagation() { ev._immediate = true; ev._stopped = true; },
    }, props || {});
    return ev;
}

function boot() {
    const docHandlers = {};
    const styleNodes = [];
    const intervals = [];
    const body = makeNode({ className: "body" });
    const doc = {
        body,
        documentElement: makeNode({}),
        head: { appendChild: (n) => styleNodes.push(n) },
        getElementById: () => makeNode({}),
        querySelectorAll: () => [],
        createElement: (tag) => {
            const n = makeNode({ tagName: String(tag).toUpperCase() });
            return n;
        },
        addEventListener(type, fn) {
            (docHandlers[type] = docHandlers[type] || []).push(fn);
        },
        removeEventListener() {},
    };
    const host = {
        lang: () => "zh", pluginFallbackText: () => "fb", pluginBackLabel: () => "Back",
        onSlotsChanged: () => {}, onServicesChanged: () => {}, onCommandsChanged: () => {},
        onCommandOptions: () => {}, getSetting: () => "null", setSetting: () => {},
        unsetSetting: () => {}, openUrl: () => {}, setPetRect: () => {},
    };
    const win = {
        LabHost: host,
        innerWidth: 369, innerHeight: 714, devicePixelRatio: 3.25,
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
            useState: (v) => [v === undefined ? null : v, function () { }],
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: doc,
        location: { search: "?mode=overlay&proxyPort=12345" },
        setInterval: (fn) => { intervals.push(fn); return intervals.length; },
        clearInterval: () => { },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: () => 0, clearTimeout: () => { },
        getComputedStyle: () => ({
            display: "block", visibility: "visible", opacity: "1",
            pointerEvents: "auto", touchAction: "auto",
        }),
        MouseEvent: function (type, props) { return makeEvent(type, props); },
    };
    win.window = win;
    vm.runInContext(source, vm.createContext(win), { filename: "host.js" });

    // 按类型把 document 上的所有监听器回放一遍（等价于事件到达 document）
    function fire(type, ev) {
        (docHandlers[type] || []).slice().forEach((fn) => fn(ev));
        return ev;
    }
    return { win, doc, docHandlers, styleNodes, intervals, fire, body };
}

/* ── 造一棵真机同构的菜单树 ────────────────────────────────── */
function makeMenu() {
    const menuRoot = makeNode({ className: "dsh-pet-menu" });
    const col1 = makeNode({ className: "dsh-pet-menu-column", parent: menuRoot });
    const branch = makeNode({ className: "dsh-pet-menu-item dsh-pet-menu-branch", parent: col1, textContent: "玩耍▸" });
    const leaf1 = makeNode({ className: "dsh-pet-menu-item", parent: col1, textContent: "碎碎念" });
    const col2 = makeNode({ className: "dsh-pet-menu-column", parent: menuRoot });
    const leafDeep = makeNode({ className: "dsh-pet-menu-item", parent: col2, textContent: "优雅女仆舞" });
    return { menuRoot, col1, branch, leaf1, col2, leafDeep };
}

/* ── 1. touch-action 必须覆盖 portal 菜单（菜单不在 #root 内）─── */
{
    const env = boot();
    const text = env.styleNodes.map((n) => String(n.textContent || "")).join("");
    assert(/\.dsh-pet-menu/.test(text),
        "注入的 touch-action 样式必须覆盖 .dsh-pet-menu（portal 不在 #root 内）：" + text);
    assert(/\.dsh-pet-menu[^{]*\{[^}]*touch-action:\s*pan-y/.test(text),
        "菜单必须 touch-action:pan-y（纵向可滚、横向手势不抢轻点）：" + text);
    assert(/body,#root,#root \*\{[^}]*touch-action:\s*none/.test(text),
        "宠物本体仍须 touch-action:none（拖拽依赖）：" + text);
    console.log("ok 1 菜单已纳入 touch-action 覆盖（宠物本体仍 none）");
}

/* ── 2. 打开子菜单后落到新面板的 click 必须被吞 ─────────────── */
{
    const env = boot();
    const m = makeMenu();
    env.fire("pointerdown", makeEvent("pointerdown", { target: m.branch, clientX: 130, clientY: 522 }));
    // 插件 hover 打开子菜单
    env.fire("mouseover", makeEvent("mouseover", { target: m.branch, clientX: 130, clientY: 522 }));
    // 同一次按压的合成 click 落到新弹出的三级叶子
    const click = env.fire("click", makeEvent("click", { target: m.leafDeep, clientX: 130, clientY: 522 }));
    assert(click.defaultPrevented === true,
        "子菜单弹出后同一次按压的 click 落在别的项上，必须 preventDefault（防误触）");
    assert(click._stopped === true, "同一误触 click 必须 stopPropagation（不能到插件 handler）");
    console.log("ok 2 子菜单弹出瞬间的误触 click 被吞掉");
}

/* ── 3. click 落回最初按下的 branch 自己 → 不吞（保持原语义）── */
{
    const env = boot();
    const m = makeMenu();
    env.fire("pointerdown", makeEvent("pointerdown", { target: m.branch }));
    env.fire("mouseover", makeEvent("mouseover", { target: m.branch }));
    const click = env.fire("click", makeEvent("click", { target: m.branch }));
    assert(click.defaultPrevented === false,
        "click 落回最初按下的 branch 项时不应吞掉（避免过度拦截）");
    console.log("ok 3 落回原 branch 的 click 不拦截（无过度拦截）");
}

/* ── 4. 轻点 branch 但没合成 hover → pointerup 补发 mouseenter ─ */
{
    const env = boot();
    const m = makeMenu();
    let entered = 0;
    m.branch.addEventListener("mouseenter", () => { entered += 1; });
    env.fire("pointerdown", makeEvent("pointerdown", { target: m.branch, clientX: 130, clientY: 522 }));
    env.fire("pointerup", makeEvent("pointerup", { target: m.branch, clientX: 130, clientY: 522 }));
    assert(entered === 1,
        "轻点 branch 且本次按压没有 hover 时，pointerup 必须补发 mouseenter 打开子菜单（实际 " + entered + " 次）");
    console.log("ok 4 无 hover 的轻点也能打开子菜单（修复「二级要长按」）");
}

/* ── 5. hover 已生效时不要重复补发（幂等）────────────────────── */
{
    const env = boot();
    const m = makeMenu();
    let entered = 0;
    m.branch.addEventListener("mouseenter", () => { entered += 1; });
    env.fire("pointerdown", makeEvent("pointerdown", { target: m.branch }));
    env.fire("mouseover", makeEvent("mouseover", { target: m.branch }));
    env.fire("pointerup", makeEvent("pointerup", { target: m.branch }));
    assert(entered === 0,
        "hover 已经打开过子菜单时不应重复补发 mouseenter（实际补发 " + entered + " 次）");
    console.log("ok 5 hover 已生效时不重复补发（幂等）");
}

/* ── 6. 正常点叶子项不被吞 ──────────────────────────────────── */
{
    const env = boot();
    const m = makeMenu();
    env.fire("pointerdown", makeEvent("pointerdown", { target: m.leaf1 }));
    env.fire("pointerup", makeEvent("pointerup", { target: m.leaf1 }));
    const click = env.fire("click", makeEvent("click", { target: m.leaf1 }));
    assert(click.defaultPrevented === false, "正常点一级叶子项必须能触发（不能被误拦）");
    console.log("ok 6 正常叶子点击不受影响");
}

/* ── 7. 菜单内部双击不翻译成 contextmenu（否则菜单重开一遍）──── */
{
    const env = boot();
    const m = makeMenu();
    // 监听器挂被双击的那个菜单项本身：真实 DOM 会继续冒泡到菜单根/宠物根，
    // 只要它被合成出来就足以把当前菜单关掉重开 —— 所以"一次都不许有"。
    let cm = 0;
    m.leaf1.addEventListener("contextmenu", () => { cm += 1; });
    env.fire("dblclick", makeEvent("dblclick", { target: m.leaf1 }));
    assert(cm === 0, "菜单内部双击不得合成 contextmenu（实际 " + cm + " 次）");
    console.log("ok 7 菜单内双击不再重开菜单");
}

/* ── 8. 反证：双击宠物本体仍合成 contextmenu（原功能不能坏）── */
{
    const env = boot();
    const petRoot = makeNode({ className: "dsh-pet-root" });
    const petHit = makeNode({ className: "dsh-pet-hit", parent: petRoot, tagName: "DIV" });
    let cm = 0;
    petHit.addEventListener("contextmenu", () => { cm += 1; });
    env.fire("dblclick", makeEvent("dblclick", { target: petHit, clientX: 200, clientY: 500 }));
    assert(cm === 1, "双击宠物本体必须仍然合成 contextmenu（右键菜单入口），实际 " + cm + " 次");
    console.log("ok 8 双击宠物仍弹出菜单（原入口未破坏）");
}

console.log("\nPET MENU TOUCH SMOKE: ALL GREEN");
