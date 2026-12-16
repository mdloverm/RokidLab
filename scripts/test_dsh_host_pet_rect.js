/*
 * overlay 宠物矩形扫描回归（2026-11-25 真机右键菜单点击穿透修复）
 *
 * 真机现象：双击弹出的右键菜单有几率点不动，还会点到菜单背后的聊天页功能。
 * 根因：Android decidePetTouch 只按 host.js 上报的 petRect 分发触摸——DOWN 在矩形外
 * 直接 return false 穿透。右键菜单是 React portal，挂 body 下、不在 #root 内；旧代码
 * 只扫 #root *，菜单不进分发矩形。菜单底边越过宠物矩形又随动画抖动 ⇒ 几率性穿透。
 *
 * 判据（必须能红）：把扫描选择器从 body * 换回 #root *，测试立刻失败。
 * 运行：node scripts/test_dsh_host_pet_rect.js
 */
"use strict";
const fs = require("fs");
const path = require("path");
const vm = require("vm");
const assert = require("assert");

const hostPath = process.env.DSH_HOST_JS
    || path.join(__dirname, "..", "phone-app", "src", "main", "assets", "dsh_host", "host.js");
const source = fs.readFileSync(hostPath, "utf8");

function makeEl(opts) {
    const r = Object.assign({ left: 0, top: 0, width: 0, height: 0 }, opts.rect || {});
    r.right = r.left + r.width;
    r.bottom = r.top + r.height;
    return {
        _rect: r,
        getBoundingClientRect() { return Object.assign({}, this._rect); },
        style: {},
    };
}

function boot(elements, dpr) {
    const intervals = [];
    const reported = [];
    const styleNodes = [];
    const doc = {
        body: { style: {}, appendChild: () => {} },
        documentElement: { appendChild: (n) => styleNodes.push(n) },
        head: { appendChild: (n) => styleNodes.push(n) },
        getElementById: () => makeEl({}),
        querySelectorAll: (sel) => (elements[sel] || []),
        createElement: (tag) => ({ tag, style: {}, id: "", textContent: "" }),
        addEventListener: () => {},
    };
    const host = {
        lang: () => "zh", pluginFallbackText: () => "fb", pluginBackLabel: () => "Back",
        onSlotsChanged: () => {}, onServicesChanged: () => {}, onCommandsChanged: () => {},
        onCommandOptions: () => {}, getSetting: () => "null", setSetting: () => {},
        unsetSetting: () => {}, openUrl: () => {},
        setPetRect: (json) => reported.push(json),
    };
    const win = {
        LabHost: host,
        innerWidth: 369, innerHeight: 714, devicePixelRatio: dpr || 3.25,
        React: {
            createElement: function (type, props) {
                const p = Object.assign({}, props || {});
                if (arguments.length > 2) {
                    const kids = Array.prototype.slice.call(arguments, 2);
                    p.children = kids.length === 1 ? kids[0] : kids;
                }
                return { type, props: p };
            },
            Fragment: Symbol.for("react.fragment"), Component: function () {},
            useState: (v) => [v === undefined ? null : v, function () {}],
        },
        ReactDOM: { createRoot: () => ({ render: () => {} }), hydrateRoot: () => {} },
        document: doc,
        location: { search: "?mode=overlay&proxyPort=12345" },
        setInterval: (fn) => { intervals.push(fn); return intervals.length; },
        clearInterval: () => {},
        console: { warn: () => {}, error: () => {}, log: () => {} },
        setTimeout: (fn) => { fn(); return 0; }, clearTimeout: () => {},
    };
    win.window = win;
    vm.runInContext(source, vm.createContext(win), { filename: "host.js" });
    return { intervals, reported, win, doc };
}

// getComputedStyle 必须在 context 里；boot 后挂上再触发 interval
function attachStyles(win, styles) {
    win.getComputedStyle = (el) => styles.get(el) || {
        display: "block", visibility: "visible", opacity: "1", pointerEvents: "auto",
    };
}

function lastReportedRect(reported) {
    assert(reported.length > 0, "setPetRect 必须被调用至少一次");
    return JSON.parse(reported[reported.length - 1]);
}

function contains(outer, inner) {
    return inner.x >= outer.x - 2 && inner.y >= outer.y - 2 &&
        inner.x + inner.w <= outer.x + outer.w + 2 &&
        inner.y + inner.h <= outer.y + outer.h + 2;
}

// ── 1. portal 菜单必须进入分发矩形 ─────────────────────────────
{
    // 宠物本体：小矩形（右下）
    const pet = makeEl({ rect: { left: 200, top: 400, width: 174, height: 206 } });
    // 右键菜单 portal：absolute menu-column，位置越过宠物底边（真机 y:506 h:128 → 底 634 > 宠物底 606）
    const menuColumn = makeEl({ rect: { left: 215, top: 506, width: 150, height: 128 } });
    const menuItem = makeEl({ rect: { left: 220, top: 604, width: 140, height: 30 } });

    const elements = {
        "#root *": [pet],
        "body *": [pet, menuColumn, menuItem], // 菜单挂 body 下、不在 #root
    };
    const { intervals, reported, win } = boot(elements, 1); // dpr=1 方便对坐标
    attachStyles(win, new Map());

    // 找到 300ms 的矩形扫描 interval（overlay 模式有 300ms/1000ms 两个）
    assert(intervals.length >= 1, "overlay 模式必须注册矩形扫描 interval");
    intervals[0]();
    const rect = lastReportedRect(reported);
    const menuRect = { x: 215, y: 506, w: 150, h: 128 };
    assert(contains(rect, menuRect),
        "petRect 必须包含 portal 菜单（否则菜单点击穿透）：rect=" + JSON.stringify(rect) +
        " menu=" + JSON.stringify(menuRect));
    console.log("ok 1 portal 菜单进入分发矩形（菜单点击不再穿透）");
}

// ── 2. 只扫 #root 时菜单缺失（反证：确认测试真的在测这件事）─────
{
    const pet = makeEl({ rect: { left: 200, top: 400, width: 174, height: 206 } });
    const menuColumn = makeEl({ rect: { left: 215, top: 506, width: 150, height: 128 } });
    // 模拟"旧代码"：即使 body 下有菜单，选择器也只返回 #root 的宠物
    const elements = {
        "#root *": [pet],
        "body *": [pet], // ← 关键：body 扫描也拿不到菜单 = 回退到旧行为
    };
    const { intervals, reported, win } = boot(elements, 1);
    attachStyles(win, new Map());
    intervals[0]();
    const rect = lastReportedRect(reported);
    const menuRect = { x: 215, y: 506, w: 150, h: 128 };
    assert(!contains(rect, menuRect),
        "反例：菜单不在扫描结果里时 petRect 不应包含菜单（证明测试对选择器敏感）");
    console.log("ok 2 反例成立：扫描不到菜单则矩形不含菜单（测试对选择器敏感）");
}

// ── 3. 全屏透明容器仍被排除（不变式不能被修复破坏）─────────────
{
    const pet = makeEl({ rect: { left: 200, top: 400, width: 100, height: 100 } });
    // 占满视口 70% 以上的透明画布层，必须排除
    const canvas = makeEl({ rect: { left: 0, top: 0, width: 369, height: 714 } });
    const elements = { "#root *": [pet, canvas], "body *": [pet, canvas] };
    const { intervals, reported, win } = boot(elements, 1);
    attachStyles(win, new Map());
    intervals[0]();
    const rect = lastReportedRect(reported);
    assert(rect.w < 200 && rect.h < 200,
        "全屏透明容器必须被排除，否则矩形铺满全屏导致穿透失效：" + JSON.stringify(rect));
    console.log("ok 3 全屏透明容器仍被排除（修复未破坏原不变式）");
}

// ── 4. devicePixelRatio 换算正确 ────────────────────────────────
{
    const pet = makeEl({ rect: { left: 10, top: 20, width: 100, height: 80 } });
    const { intervals, reported, win } = boot({ "#root *": [pet], "body *": [pet] }, 3);
    attachStyles(win, new Map());
    intervals[0]();
    const rect = lastReportedRect(reported);
    assert(rect.x === 30 && rect.y === 60 && rect.w === 300 && rect.h === 240,
        "矩形必须 ×dpr 换算成 Android px：" + JSON.stringify(rect));
    console.log("ok 4 dpr 换算正确");
}

// ── 5. 位置锚点 rx/ry 取宠物根节点中心（不被右键菜单并集带偏）─────
{
    const petRoot = makeEl({ rect: { left: 200, top: 400, width: 174, height: 206 } });
    const menu = makeEl({ rect: { left: 215, top: 506, width: 150, height: 128 } });
    const elements = {
        "#root *": [petRoot],
        "body *": [petRoot, menu],
        ".dsh-pet-root": [petRoot],
    };
    const { intervals, reported, win } = boot(elements, 1);
    attachStyles(win, new Map());
    intervals[0]();
    const rect = lastReportedRect(reported);
    const wantRx = (200 + 174 / 2) / 369;
    const wantRy = (400 + 206 / 2) / 714;
    assert(Math.abs(rect.rx - wantRx) < 0.001,
        "rx 必须取宠物根节点中心而非并集中心：" + rect.rx + " vs " + wantRx);
    assert(Math.abs(rect.ry - wantRy) < 0.001,
        "ry 必须取宠物根节点中心而非并集中心：" + rect.ry + " vs " + wantRy);
    console.log("ok 5 位置锚点取 .dsh-pet-root 中心（菜单不把位置带偏）");
}

console.log("\nPET RECT SMOKE: ALL GREEN");
