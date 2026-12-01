/*
 * 桌宠右键菜单接桥冒烟（2026-11-25）：host.js fetch 垫片把
 *   GET  /state     → 归并 Lab 余额 leaf + 内存 say 队列（counter 递增）
 *   POST /chat      → bridge.chatJson(text) → say 队列 → {ok:true}
 *   POST /whisper   → bridge.chatJson(whisper) → say 队列 → {ok:true}
 * 接管到 Lab bridge，替代 standalone.js 的空壳 ctx stub。
 *
 * 判据（必须能红）：
 *  1. bridge 缺席 → 三端点一律透传原生（fail-closed，不伪冒）
 *  2. /chat → 调 chatJson({text,whisper:false})，回复写 say 队列，返回 {ok:true}
 *  3. /whisper → 调 chatJson({whisper:true})，say 队列带 petId
 *  4. /state → 原生叶子保留（workStatus/anim），balance 被 Lab 覆盖且 counter 是数字
 *  5. /state 的 pets.<petId>.say 来自 say 队列（chat/whisper 回灌链路闭环）
 *  6. balance 有 TTL 缓存：30s 内第二次 /state 不再打 bridge（防每秒轮询打爆余额 API）
 *  7. 原生 /state 失败（node 没跑）→ 降级为只含 Lab 数据的 state，不崩
 *  8. chatJson 失败 → 返回 {ok:false,reason}，且不写 say 队列
 *
 * 运行：node scripts/test_dsh_host_pet_api.js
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

/**
 * 起 host.js 实例。bridge = null 或 {queryBalanceJson, chatJson}。
 * nativeState = 原生 /state 响应对象（或 Error 表示失败）。
 * 返回 { win, calls, balanceCalls, chatCalls }。
 */
function boot(bridge, nativeState) {
    const calls = [];       // 所有原生 fetch 调用
    const balanceCalls = [];
    const chatCalls = [];
    const b = bridge ? {
        queryBalanceJson: function () {
            balanceCalls.push("q");
            return bridge.queryBalanceJson();
        },
        chatJson: function (req) {
            chatCalls.push(req);
            return bridge.chatJson(req);
        },
    } : null;
    function nativeFetch(input, init) {
        const url = typeof input === "string" ? input : (input && input.url);
        calls.push({ url: url, init: init });
        if (/\/state(?:[?&#]|$)/.test(url)) {
            if (nativeState instanceof Error) return Promise.reject(nativeState);
            return Promise.resolve({ ok: true, json: () => Promise.resolve(nativeState) });
        }
        return Promise.resolve({ ok: true, json: () => Promise.resolve({ ok: true }) });
    }
    const win = {
        LabHost: b,
        fetch: nativeFetch,
        Request: function Request(url, old) { this.url = url; this.old = old; },
        React: {
            createElement: function (t, p) { return { type: t, props: p || {} }; },
            Fragment: Symbol.for("react.fragment"),
            Component: function () { },
            useState: function (v) { return [v, function () { }]; },
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: {
            body: { style: {} },
            head: { appendChild: () => { } },
            documentElement: { appendChild: () => { } },
            getElementById: () => ({ textContent: "", style: {} }),
            createElement: () => ({ style: {}, setAttribute: () => { }, appendChild: () => { } }),
            querySelectorAll: () => [],
            addEventListener: () => { },
        },
        location: { search: "?mode=overlay&proxyPort=34567" },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; },
        clearTimeout: () => { },
        // overlay runtime 段的两个 setInterval（矩形上报/AI 状态）在 Node 冒烟里不执行
        setInterval: () => 0,
        clearInterval: () => { },
        innerWidth: 1080, innerHeight: 2400, devicePixelRatio: 2,
        getComputedStyle: () => ({ display: "block", visibility: "visible", opacity: "1" }),
        MouseEvent: function MouseEvent() { },
        getSelection: () => ({ toString: () => "" }),
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls, balanceCalls, chatCalls };
}

const BALANCE_JSON = JSON.stringify({
    ok: true, provider: "lab", shape: "money", manual: false,
    data: { currency: "CNY", total: "110.00" },
});
const NATIVE_STATE = {
    sections: {
        workStatus: { counter: 1, data: { text: "工作中" } },
        balance: { counter: 7, data: { ok: false, reason: "unsupported", provider: "standalone" } },
    },
    pets: {
        "pet-1": { anim: { counter: 3, data: { name: "idle" } } },
    },
};

function goodBridge(reply) {
    return {
        queryBalanceJson: () => BALANCE_JSON,
        chatJson: () => JSON.stringify({ ok: true, reply: reply || "你好呀" }),
    };
}

(async function main() {
    // ── 1. bridge 缺席：透传原生，不伪冒 ─────────────────────
    {
        const { win, calls } = boot(null, NATIVE_STATE);
        const res = await win.fetch("/dsh-pet-7340/state");
        const j = await res.json();
        assert(j.sections.balance.data.reason === "unsupported", "无 bridge 时 balance 保持原生 unsupported");
        const r2 = await win.fetch("/dsh-pet-7340/chat?pet=pet-1", {
            method: "POST", body: JSON.stringify({ text: "hi" }),
        });
        const j2 = await r2.json();
        assert(j2.ok === true, "无 bridge 时 chat 透传原生 ack");
        assert(calls.length === 2, "无 bridge 时两次都到原生 fetch");
        console.log("ok 1 bridge 缺席三端点透传（fail-closed）");
    }

    // ── 2. /chat → chatJson({text,whisper:false}) + say 队列 ──
    {
        const { win, chatCalls } = boot(goodBridge("今天很开心"), NATIVE_STATE);
        const res = await win.fetch("/dsh-pet-7340/chat?pet=pet-1", {
            method: "POST", body: JSON.stringify({ text: "你好" }),
        });
        const j = await res.json();
        assert(j.ok === true, "chat 返回 {ok:true}");
        assert(chatCalls.length === 1, "chatJson 被调用一次");
        const req = JSON.parse(chatCalls[0]);
        assert(req.text === "你好" && req.whisper === false, "chatJson 收到 text 且 whisper=false，实际=" + chatCalls[0]);
        const say = win.__labDshSay["pet-1"];
        assert(say && say.data.text === "今天很开心", "回复写入 say 队列");
        assert(typeof say.counter === "number", "say counter 是数字");
        console.log("ok 2 /chat → chatJson + say 回灌");
    }

    // ── 3. /whisper → chatJson({whisper:true}) + petId ───────
    {
        const { win, chatCalls } = boot(goodBridge("碎碎念一句"), NATIVE_STATE);
        const res = await win.fetch("/dsh-pet-7340/whisper?pet=pet-1", { method: "POST" });
        assert((await res.json()).ok === true, "whisper 返回 {ok:true}");
        const req = JSON.parse(chatCalls[0]);
        assert(req.whisper === true, "whisper=true 传给 chatJson");
        assert(win.__labDshSay["pet-1"].data.text === "碎碎念一句", "碎碎念写入 pet-1 say");
        console.log("ok 3 /whisper → chatJson(whisper) + say");
    }

    // ── 4. /state：原生叶子保留 + balance Lab 覆盖 + counter ──
    {
        const { win } = boot(goodBridge(), NATIVE_STATE);
        const res = await win.fetch("/dsh-pet-7340/state");
        const j = await res.json();
        assert(j.sections.workStatus && j.sections.workStatus.data.text === "工作中", "原生 workStatus 叶子保留");
        assert(j.pets["pet-1"].anim && j.pets["pet-1"].anim.data.name === "idle", "原生 anim 叶子保留");
        assert(j.sections.balance.data.provider === "lab", "balance 被 Lab 覆盖");
        assert(j.sections.balance.data.data.total === "110.00", "balance 金额是 Lab 查到的值");
        assert(typeof j.sections.balance.counter === "number" && isFinite(j.sections.balance.counter),
            "balance counter 是有限数字（client 据此判变更）");
        console.log("ok 4 /state 原生叶子保留 + balance Lab 覆盖 + counter");
    }

    // ── 5. chat/whisper → /state 闭环（say 回灌到 client）──────
    {
        const bridge = goodBridge("回复内容");
        const { win } = boot(bridge, NATIVE_STATE);
        await win.fetch("/dsh-pet-7340/chat?pet=pet-1", {
            method: "POST", body: JSON.stringify({ text: "hi" }),
        });
        const before = win.__labDshSay["pet-1"].counter;
        const res = await win.fetch("/dsh-pet-7340/state");
        const j = await res.json();
        assert(j.pets["pet-1"].say && j.pets["pet-1"].say.data.text === "回复内容", "say 回灌到 /state 的 pets.<id>.say");
        assert(j.pets["pet-1"].say.counter === before, "say counter 与写入时一致");
        console.log("ok 5 chat→/state say 回灌闭环");
    }

    // ── 6. balance TTL 缓存：30s 内只查一次 ──────────────────
    {
        const { win, balanceCalls } = boot(goodBridge(), NATIVE_STATE);
        await win.fetch("/dsh-pet-7340/state");
        await win.fetch("/dsh-pet-7340/state");
        await win.fetch("/dsh-pet-7340/state");
        assert(balanceCalls.length === 1, "3 次 /state 只查一次余额，实际=" + balanceCalls.length);
        console.log("ok 6 balance TTL 缓存（防每秒打爆余额 API）");
    }

    // ── 7. 原生 /state 失败 → 降级只含 Lab 数据 ───────────────
    {
        const { win } = boot(goodBridge(), new Error("node down"));
        const res = await win.fetch("/dsh-pet-7340/state");
        const j = await res.json();
        assert(j.sections.balance.data.provider === "lab", "原生失败时 balance 仍由 Lab 提供");
        assert(res.ok === true, "降级响应 ok=true（client 不会整体失败）");
        console.log("ok 7 原生 /state 失败降级（不崩）");
    }

    // ── 8. chatJson 失败 → {ok:false} 且不写 say ──────────────
    {
        const bridge = {
            queryBalanceJson: () => BALANCE_JSON,
            chatJson: () => JSON.stringify({ ok: false, reason: "generate-error" }),
        };
        const { win } = boot(bridge, NATIVE_STATE);
        const res = await win.fetch("/dsh-pet-7340/chat?pet=pet-1", {
            method: "POST", body: JSON.stringify({ text: "hi" }),
        });
        const j = await res.json();
        assert(j.ok === false && j.reason === "generate-error", "chat 失败回传 reason");
        assert(!win.__labDshSay["pet-1"], "失败不写 say 队列");
        console.log("ok 8 chatJson 失败 → {ok:false} 且不写 say");
    }

    console.log("\nPET API SMOKE: ALL GREEN");
})().catch((e) => { console.error(e); process.exit(1); });
