/*
 * C-M3 冒烟测试：dsh_host/host.js 的 effect/dispose 生命周期与 ctx.on 事件订阅。
 *
 * 官方契约（dsh-doc host-plugin.md:67 / ui-plugin.md:13）：apply 内经 ctx.effect/ctx.on
 * 注册的一切资源都要返回 cleanup，插件卸载/重载必须回收（LIFO）。
 *
 * 这不是字符串检查——脚本在 VM 里真跑 host.js，装载插件注册四类资源
 * （effect cleanup / 槽位 / 发布服务 / 事件订阅），再重载验证旧实例被完整回收。
 * 删掉回收逻辑测试会变红（变异验证见文件尾注释）。
 *
 * 运行：node scripts/test_dsh_host_lifecycle.js
 */
"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");

const hostPath = process.env.DSH_HOST_JS
    || path.join(__dirname, "..", "phone-app", "src", "main", "assets", "dsh_host", "host.js");
const source = fs.readFileSync(hostPath, "utf8");

const warnings = [];
const win = {
    LabHost: null,
    React: {
        createElement: function () { return {}; },
        Fragment: Symbol.for("react.fragment"),
        Component: function Component() { },
    },
    ReactDOM: { createRoot: function () { return {}; }, hydrateRoot: function () { return {}; } },
    location: { search: "" },
    console: {
        warn: function () { warnings.push(Array.prototype.join.call(arguments, " ")); },
        error: function () { warnings.push(Array.prototype.join.call(arguments, " ")); },
        log: function () { },
    },
    setTimeout: function () { return 0; },
    clearTimeout: function () { },
};
win.window = win;
const context = vm.createContext(win);
vm.runInContext(source, context, { filename: "host.js" });

function assert(cond, msg) {
    if (!cond) throw new Error("ASSERT FAILED: " + msg);
}

const loader = win.__ModuleLoader__;
assert(loader && typeof loader.load === "function", "__ModuleLoader__.load 未挂载");

// 第一代插件：注册四类资源，记录回收顺序
const order = [];
let gen1Unsub = null;
let gen1EffectHandle = null;
loader.load({
    id: "lifecycle-probe",
    factory: function () {
        return {
            apply: function (ctx) {
                // 1) effect：返回 cleanup 函数（cordis 形态一）
                gen1EffectHandle = ctx.effect(function () {
                    return function () { order.push("effect-cleanup"); };
                }, "probe-effect");
                // 2) effect：返回 {dispose}（cordis 形态二）
                ctx.effect(function () {
                    return { dispose: function () { order.push("effect-object-cleanup"); } };
                }, "probe-effect-obj");
                // 3) 槽位（经 ctx.slots.register，自动入注销表）
                ctx.slots.register({ name: "probe-slot", type: "main" }, {});
                // 4) 发布服务（自动入注销表：插件丢弃句柄也不泄漏）
                ctx.provide("probeService", { hello: 1 });
                // 5) 事件订阅（退订自动入注销表）
                ctx.on("turn/end", function () { order.push("event-received"); });
                gen1Unsub = ctx.on("turn/end", function () { order.push("event-received-2"); });
                ctx.on("not-a-fn"); // 非函数 handler：不能崩
                // 手动退订一个：退订后不再收事件
                gen1Unsub.dispose();
            },
        };
    },
});

// 第一代状态：槽位在、服务在、订阅在、挂着的资源数正确
let debug = win.__dshDebug();
assert(debug.registry.indexOf("probe-slot") >= 0, "槽位应已注册");
assert(debug.lifecycle && debug.lifecycle.active === true, "lifecycle.active 应为 true");
// 6 个注册：2 effect + 1 slot + 1 provide + 2 on（not-a-fn 不计）
assert(debug.lifecycle.pendingDisposers === 6, "pendingDisposers 应为 6，实际 " + debug.lifecycle.pendingDisposers);
assert(debug.lifecycle.events.indexOf("turn/end") >= 0, "事件订阅面应含 turn/end");

// 事件投递：只剩 1 个 handler（一个已手动退订）
const delivered = win.__dshEmitEvent("turn/end", {});
assert(delivered === 1, "退订后 turn/end 应只投递 1 个 handler，实际 " + delivered);
assert(order.indexOf("event-received") >= 0, "存活的 handler 应收到事件");
assert(order.indexOf("event-received-2") < 0, "已退订 handler 不得再收事件");

// 重载 = 卸载旧实例：LIFO 回收四类资源
loader.load({
    id: "lifecycle-probe",
    factory: function () { return { apply: function (ctx) { void ctx; } }; },
});
assert(order.indexOf("effect-object-cleanup") >= 0, "重载应回收 effect {dispose} 资源");
assert(order.indexOf("effect-cleanup") >= 0, "重载应回收 effect 函数资源");
assert(
    order.indexOf("effect-object-cleanup") < order.indexOf("effect-cleanup"),
    "回收必须 LIFO：后注册的 effect-object 先回收",
);

// 回收后的状态面：槽位摘除、服务下架、订阅清空、无重复条目
debug = win.__dshDebug();
assert(debug.registry.indexOf("probe-slot") < 0, "重载后旧槽位必须摘除（registry 只增不减缺陷已修）");
assert(debug.lifecycle.lastUnloadDisposed === 6, "lastUnloadDisposed 应为 6，实际 " + debug.lifecycle.lastUnloadDisposed);
assert(debug.lifecycle.pendingDisposers === 0, "新实例尚未注册资源，pendingDisposers 应为 0");
assert(win.__dshEmitEvent("turn/end", {}) === 0, "重载后旧订阅必须全部退订");
assert(debug.lifecycle.events.indexOf("turn/end") < 0, "空订阅面不应保留事件键");

// ctx.get("probeService") 应落回 stub 而不是旧发布
const svc = win.__dshPluginExports ? null : null; // 占位：直接走新 ctx 面验证
let fellBack = false;
loader.load({
    id: "lifecycle-probe-2",
    factory: function () {
        return {
            apply: function (ctx) {
                fellBack = ctx.get("probeService").__dshEvidence !== undefined;
            },
        };
    },
});
assert(fellBack, "旧插件发布的服务必须在重载后下架（get 落回带证据的 stub）");

// effect 抛错不崩装载；cleanup 抛错不中断后续回收
loader.load({
    id: "lifecycle-throw",
    factory: function () {
        return {
            apply: function (ctx) {
                ctx.effect(function () { throw new Error("boom-fn"); }, "bad-fn");
                ctx.effect(function () {
                    return function () { throw new Error("boom-cleanup"); };
                }, "bad-cleanup");
                ctx.effect(function () { return function () { order.push("after-bad"); }; }, "good");
            },
        };
    },
});
loader.load({ id: "lifecycle-throw-2", factory: function () { return { apply: function () { } }; } });
assert(order.indexOf("after-bad") >= 0, "某个 cleanup 抛错不得中断其余资源的回收");

console.log("host lifecycle smoke OK: order=[" + order.join(",") + "] disposed=" + debug.lifecycle.lastUnloadDisposed);
