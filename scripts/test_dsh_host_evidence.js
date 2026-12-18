/*
 * A0 第三块冒烟测试：dsh_host/host.js 的未知服务 stub 必须带来源标注。
 *
 * 这不是字符串存在性检查——脚本真的在 VM 里跑 host.js，装载一个探测插件去请求
 * 未知服务，再检查 stub 自身、诊断口与 console 告警。删掉证据标注测试会变红。
 *
 * 运行：node scripts/test_dsh_host_evidence.js
 */
"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");

// DSH_HOST_JS 仅供「测试能否变红」的变异验证使用，正常走仓库内 host.js
const hostPath = process.env.DSH_HOST_JS
    || path.join(__dirname, "..", "phone-app", "src", "main", "assets", "dsh_host", "host.js");
const source = fs.readFileSync(hostPath, "utf8");

const warnings = [];
const win = {
    LabHost: null, // 无 Android bridge：settings/locale 走内存兜底
    React: {
        createElement: function () { return {}; },
        Fragment: Symbol.for("react.fragment"),
        Component: function Component() { }, // host.js 顶层声明 ErrorBoundary 会 extends 它
    },
    ReactDOM: { createRoot: function () { return {}; }, hydrateRoot: function () { return {}; } },
    location: { search: "" },
    console: {
        warn: function () { warnings.push(Array.prototype.join.call(arguments, " ")); },
        error: function () { warnings.push(Array.prototype.join.call(arguments, " ")); },
        log: function () { },
    },
    // 不执行排队的渲染：React 垫片不在本测试范围，stub 证据与渲染无关
    setTimeout: function () { return 0; },
    clearTimeout: function () { },
};
win.window = win;
const context = vm.createContext(win);
vm.runInContext(source, context, { filename: "host.js" });

function assert(cond, msg) {
    if (!cond) throw new Error("ASSERT FAILED: " + msg);
}

// 探测插件：请求未知服务 / 未知模块 / ctx 直连属性，并调用一条链式方法验证防崩行为未变
const loader = win.__ModuleLoader__;
assert(loader && typeof loader.load === "function", "__ModuleLoader__.load 未挂载");
loader.load({
    id: "evidence-probe",
    factory: function (require) {
        return {
            apply: function (ctx) {
                const svc = ctx.get("probe.unknown.service");
                ctx.get("probe.unknown.service"); // 重复请求：证据不能重复登记
                require("probe-unknown-module");
                void ctx.sessions; // sessions 特殊 stub 也必须带标注
                win.__probeEvidence = svc.__dshEvidence;
                // 防崩契约：未知方法可调用、快照面仍稳定（注意 get trap 只在代理层生效，
                // svc.xxx 拿到的是目标函数本身，不能断言它的子属性还能自动补 stub）
                win.__probeChain = typeof svc.doThing;
                win.__probeSnapshot = svc.getSnapshot().status;
            },
        };
    },
});

const debug = win.__dshDebug();
const names = debug.stubEvidence.map(function (e) { return e.name; });
assert(names.indexOf("probe.unknown.service") >= 0, "未知服务未登记证据");
assert(names.indexOf("module:probe-unknown-module") >= 0, "未知模块未登记证据");
assert(names.indexOf("sessions") >= 0, "sessions stub 未登记证据");
assert(
    debug.stubEvidence.every(function (e) {
        // P1（2026-12-16）：sessions 从「未知 stub」升格为「已知降级」——证据级别 DEGRADED、
        // 来源 lab-host-degraded；其余未知服务仍是 UNVERIFIED / lab-host-stub。
        if (e.name === "sessions") return e.level === "DEGRADED" && e.source === "lab-host-degraded" && !!e.note;
        return e.level === "UNVERIFIED" && e.source === "lab-host-stub" && !!e.note;
    }),
    "每条 stub 证据都必须是 UNVERIFIED/DEGRADED + 来源 + 说明",
);
assert(
    names.filter(function (n) { return n === "probe.unknown.service"; }).length === 1,
    "同一服务重复请求不得重复登记证据",
);
assert(
    win.__probeEvidence && win.__probeEvidence.level === "UNVERIFIED",
    "stub 自身必须暴露 __dshEvidence",
);
assert(win.__probeChain === "function", "证据标注不能破坏未知方法的可调用 stub");
assert(win.__probeSnapshot === "ready", "证据标注不能破坏快照面");
assert(
    warnings.some(function (w) { return w.indexOf("[dsh-host][UNVERIFIED] service probe.unknown.service") >= 0; }),
    "首次降级必须在 console 显式告警",
);
assert(
    names.indexOf("slots") < 0 && names.indexOf("locale") < 0,
    "Lab 已实现的服务不应被标成未知 stub",
);

console.log("host evidence smoke OK: " + names.join(", "));
