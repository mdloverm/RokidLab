/*
 * C-M6 冒烟测试：dsh_host/host.js 的投影值仓（官方 ProjectionValueStore 契约的 Lab 版）。
 *
 * 逐条钉官方语义（projection-store.ts:68-90）：
 *   - sequenced 行高 seq 胜出：重放帧（低/等 seq）不能回退值；
 *   - cached 行让位于一切 sequenced 写：只填没有 sequenced 行的键；
 *   - 基线丢弃全部 cached 再播种；陈旧基线不盖新帧；
 *   - 值变更才通知订阅者；ctx.projection.subscribe 的退订入插件注销表（重载即回收）。
 *
 * 运行：node scripts/test_dsh_host_projection.js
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
    React: { createElement: () => ({}), Fragment: Symbol.for("react.fragment"), Component: function () { } },
    ReactDOM: {},
    location: { search: "" },
    console: { warn: (...a) => warnings.push(a.join(" ")), error: (...a) => warnings.push(a.join(" ")), log: () => { } },
    setTimeout: () => 0,
    clearTimeout: () => { },
};
win.window = win;
vm.createContext(win);
vm.runInContext(source, win, { filename: "host.js" });

function assert(cond, msg) {
    if (!cond) throw new Error("ASSERT FAILED: " + msg);
}
const apply = win.__dshApplyProjection;
const baseline = win.__dshProjectionBaseline;
assert(typeof apply === "function" && typeof baseline === "function", "投影推送口未挂载");

// ctx.projection 订阅面
const notifications = [];
let sub = null;
win.__ModuleLoader__.load({
    id: "proj-probe",
    factory: () => ({
        apply(ctx) {
            sub = ctx.projection.subscribe("lab/agentState", v => notifications.push(v));
            // 无值读 = undefined（能力缺席），不能崩
            win.__absent = ctx.projection.get("never.pushed");
        },
    }),
});
assert(win.__absent === undefined, "无值键应读 undefined");

// 1) sequenced 基本流：seq 单调推进 + 变更才通知
assert(apply("lab/agentState", '{"running":true,"waiting":false,"failed":false}', 1) === true, "首帧应被接受");
assert(apply("lab/agentState", '{"running":true,"waiting":false,"failed":false}', 1) === false, "等 seq 重放帧应被丢弃");
assert(apply("lab/agentState", '{"running":true,"waiting":true,"failed":false}', 0) === false, "低 seq 帧不能回退值");
assert(notifications.length === 1, "丢弃的帧不应通知订阅者");
assert(apply("lab/agentState", '{"running":false,"waiting":true,"failed":false}', 2) === true, "新帧应被接受");
assert(notifications.length === 2, "值变更应通知订阅者");
assert(notifications[1].running === false && notifications[1].waiting === true, "订阅者应收到解析后的整值");

// 2) cached 让位：先 cached 填空键，再被 sequenced 覆盖；cached 重写不落行
assert(apply("probe.cached", '{"v":1}') === true, "cached 填空键应成功");
assert(win.__dshDebug().projections.find(p => p.key === "probe.cached").kind === "cached", "无 seq 写应为 cached 行");
assert(apply("probe.cached", '{"v":2}', 5) === true, "sequenced 应覆盖 cached 行");
assert(apply("probe.cached", '{"v":3}') === false, "cached 重写有 sequenced 行的键应被拒");
assert(win.__dshDebug().projections.find(p => p.key === "probe.cached").seq === 5, "cached 写不得动 sequenced 行");

// 3) 基线：清 cached、播种 sequenced、陈旧基线不盖新帧
assert(apply("probe.stale", '{"v":"cached"}') === true, "cached 行就位");
assert(apply("lab/agentState", '{"running":false,"waiting":false,"failed":true}', 3) === true, "推进 lab/agentState 到 seq 3");
const seeded = baseline('{"probe.stale":{"v":"from-baseline"},"probe.fresh":{"v":42},"lab/agentState":{"running":true}}', 10);
assert(seeded === 3, "基线应播种全部三键（cached 键 + 新键 + seq 3 < cut 10 的 lab/agentState），实际 " + seeded);
// lab/agentState 当前 seq=3 < asOfSeq=10 → 基线（更新的 cut）应覆盖它
assert(win.__dshDebug().projections.find(p => p.key === "probe.stale").kind === "sequenced", "基线后 cached 行应升级为 sequenced");
assert(win.__dshDebug().projections.find(p => p.key === "lab/agentState").seq === 10, "被基线覆盖的键应带上 cut seq");
assert(win.__dshDebug().projections.find(p => p.key === "probe.fresh").seq === 10, "新键应按基线 cut 播种");
// 陈旧基线（asOfSeq 低于现有帧）不回退
const stale = baseline('{"probe.fresh":{"v":999}}', 5);
assert(stale === 0, "陈旧基线不得覆盖新帧");
assert(win.__dshDebug().projections.find(p => p.key === "probe.fresh").seq === 10, "陈旧基线后值不得回退");

// 4) 订阅退订：手动 dispose 后不再收通知
sub.dispose();
const before = notifications.length;
apply("lab/agentState", '{"running":true,"waiting":false,"failed":false}', 11);
assert(notifications.length === before, "退订后不得再收通知");

// 5) 重载回收：重载后 ctx 订阅自动退订（清理表机制）
let gotAny = false;
win.__ModuleLoader__.load({
    id: "proj-probe",
    factory: () => ({
        apply(ctx) {
            ctx.projection.subscribe("lab/agentState", () => { gotAny = true; });
        },
    }),
});
win.__ModuleLoader__.load({ id: "proj-probe", factory: () => ({ apply() { } }) }); // 重载 → 旧订阅入注销表回收
apply("lab/agentState", '{"running":false,"waiting":false,"failed":false}', 12);
assert(gotAny === false, "重载后旧订阅必须已被回收（注销表机制）");

console.log("host projection smoke OK: keys=" + win.__dshDebug().projections.map(p => p.key).join(","));
