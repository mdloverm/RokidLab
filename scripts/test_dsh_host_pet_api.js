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
 * @param search location.search，默认带 proxyPort（有皮肤的桌宠路径）；
 *   传 "?mode=overlay" 可模拟**无 proot 端口**（无皮肤的侧栏插件路径，2026-12-13 回归点）。
 * 返回 { win, calls, balanceCalls, chatCalls }。
 */
function boot(bridge, nativeState, search) {
    const calls = [];       // 所有原生 fetch 调用
    const balanceCalls = [];
    const chatCalls = [];
    const proxyCalls = [];  // 原生代理（bridge.dshFetch）调用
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
    if (b && typeof bridge.dshFetch === "function") {
        b.dshFetch = function (url, method, body) {
            proxyCalls.push({ url: url, method: method, body: body });
            return bridge.dshFetch(url, method, body);
        };
    }
    // 异步桥方法（2026-12-14 卡顿修复）：原样透传给用例 bridge
    if (b) {
        ["dshFetchAsync", "queryBalanceJsonAsync", "chatJsonAsync"].forEach((name) => {
            if (typeof bridge[name] === "function") {
                b[name] = function () { return bridge[name].apply(bridge, arguments); };
            }
        });
    }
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
        location: { search: search || "?mode=overlay&proxyPort=34567" },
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
        // 原生代理分支用到的两个平台对象（真机 WebView 自带，Node 沙箱需注入）
        atob: (s) => Buffer.from(String(s || ""), "base64").toString("binary"),
        Response: function Response(body, init) {
            this._body = body;
            this.status = (init && init.status) || 200;
            this.ok = this.status >= 200 && this.status < 300;
            this.headers = (init && init.headers) || {};
            this.json = function () {
                return Promise.resolve(JSON.parse(Buffer.from(this._body).toString("utf8")));
            };
        },
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls, balanceCalls, chatCalls, proxyCalls };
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

    // ── 9. 无 proot 端口（无皮肤的侧栏插件路径）→ 三端点仍接管 ──────────
    //
    // 事故原型（2026-12-13）：整块 fetch 垫片包在 `if (PROXY_PORT != null)` 里，
    // 而这三个端点的实现**全在 Kotlin 侧**、与 proot 端口无关。于是：
    //   - 有皮肤：Kotlin 侧 canLoad 要求端口就绪才 loadUrl ⇒ 垫片总能装上，能用；
    //   - 无皮肤、回落侧栏插件（skinId == null ⇒ proxyPort == null）：
    //     页面照常加载但垫片永不安装 ⇒ 余额/对话/碎碎念 100% **静默**失效。
    // 本用例就是钉住"路由改写看端口、能力接桥看 bridge"这条分界。
    {
        const { win, calls, chatCalls } = boot(goodBridge("离线也能聊"), NATIVE_STATE, "?mode=overlay");
        // ① /chat 仍接管（不因无端口而透传原生）
        const r1 = await win.fetch("/dsh-pet-7340/chat?pet=pet-1", {
            method: "POST", body: JSON.stringify({ text: "在吗" }),
        });
        assert((await r1.json()).ok === true, "无端口时 /chat 仍由 Lab 接管并返回 ok");
        assert(chatCalls.length === 1, "无端口时 chatJson 仍被调用，实际=" + chatCalls.length);
        assert(win.__labDshSay["pet-1"].data.text === "离线也能聊", "无端口时 say 队列仍回灌");

        // ② /whisper 同理
        const r2 = await win.fetch("/dsh-pet-7340/whisper?pet=pet-2", { method: "POST" });
        assert((await r2.json()).ok === true, "无端口时 /whisper 仍接管");

        // ③ /state：原生不可达 ⇒ 降级为只含 Lab 数据的 state（不崩、不伪冒原生叶子）
        const r3 = await win.fetch("/dsh-pet-7340/state");
        const j3 = await r3.json();
        assert(r3.ok === true, "无端口时 /state 降级仍 ok=true");
        assert(j3.sections.balance.data.provider === "lab", "无端口时 balance 仍由 Lab 提供");
        assert(!j3.sections.workStatus, "无端口时**不伪冒**原生 workStatus 叶子（诚实降级）");

        // ④ 非接桥的 dsh 请求：无端口 ⇒ 原样透传（不改写成 "null/..." 这种垃圾 URL）
        await win.fetch("/dsh-pet-7340/config");
        const cfgCall = calls.find((c) => /\/config(?:[?&#]|$)/.test(c.url));
        assert(cfgCall && cfgCall.url === "/dsh-pet-7340/config",
            "无端口时其余 dsh 请求原样透传，实际=" + (cfgCall && cfgCall.url));
        console.log("ok 9 无 proot 端口时三端点仍接管（无皮肤侧栏路径）");
    }

    // ── 10. 有端口时 /config 走原生代理（绕开 standalone 0.4.x 的 Origin 门禁）──
    //
    // 事故原型（2026-12-13 真机）：dsh-pet 升级到 0.4.13 后 `[dsh-pet] 配置加载失败
    // Error: config HTTP 403`。standalone.js 的 authorize() 先判 Origin：
    //   fileOrigin = allowFileOrigin && (origin === "null" | undefined | "file://")
    //   if (!fileOrigin && (origin !== undefined && origin !== "http://"+host || ...)) 403
    // 我们是 file:// 页面 ⇒ Chromium 强制 `Origin: null`，config 路由又用默认
    // allowFileOrigin=false ⇒ 必 403（它本是 publicRead 的免令牌 GET，被 Origin 先拦了）。
    // 浏览器改不掉 Origin（forbidden header），所以必须转 Kotlin 原生代理。
    {
        const CONFIG_JSON = JSON.stringify({ pets: { main: { size: 462 } } });
        const bridge = Object.assign(goodBridge(), {
            dshFetch: () => JSON.stringify({
                ok: true,
                status: 200,
                contentType: "application/json; charset=utf-8",
                bodyBase64: Buffer.from(CONFIG_JSON, "utf8").toString("base64"),
            }),
        });
        const { win, calls, proxyCalls, chatCalls } = boot(bridge, NATIVE_STATE);

        // ① /config 必须走代理，且 URL 是「proxyBase + 插件相对路径」
        const res = await win.fetch("/dsh-pet-7340/config?force=1");
        assert(proxyCalls.length === 1, "有端口时 /config 必须走原生代理，实际=" + proxyCalls.length);
        assert(
            proxyCalls[0].url === "http://127.0.0.1:34567/dsh-pet-7340/config?force=1",
            "代理 URL 必须拼上 proxyBase，实际=" + proxyCalls[0].url,
        );
        assert(res.status === 200, "代理透传 HTTP 状态码，实际=" + res.status);
        assert(
            res._body && res._body.length > 0 && Buffer.from(res._body).toString("utf8") === CONFIG_JSON,
            "bodyBase64 必须解码回原始字节（响应体不能丢）",
        );

        // ② 绝不能再走浏览器原生 fetch —— 那正是 403 的来源
        const cfgNative = calls.find((c) => /\/config(?:[?&#]|$)/.test(c.url));
        assert(!cfgNative, "有端口时 /config 不得走浏览器 fetch（会 403），实际=" + (cfgNative && cfgNative.url));

        // ③ 三端点优先级高于代理：/chat 仍走 chatJson（Kotlin 侧实现），不被 dshFetch 抢走
        const before = proxyCalls.length;
        const r2 = await win.fetch("/dsh-pet-7340/chat?pet=pet-1", {
            method: "POST", body: JSON.stringify({ text: "在吗" }),
        });
        assert((await r2.json()).ok === true, "有 dshFetch 时 /chat 仍由 Lab 接管");
        assert(chatCalls.length === 1, "有 dshFetch 时 chatJson 仍被调用，实际=" + chatCalls.length);
        assert(proxyCalls.length === before, "三端点不得落到 dshFetch 代理");

        console.log("ok 10 有端口时 /config 走原生代理（绕开 0.4.x Origin 门禁）");
    }

    // ── 11. 有端口时 /state 也走原生代理（与 /config 同一条门禁绕行）──
    //
    // 事故原型（2026-12-14 审计）：/config 已修，/state 仍用浏览器 fetch，
    // 0.4.x 的 Origin 门禁一样先拦 ⇒ res.json() reject ⇒ merge(null)，
    // workStatus / pets.anim 等原生叶子被静默吞掉。
    {
        const STATE_JSON = JSON.stringify(NATIVE_STATE);
        const bridge = Object.assign(goodBridge("状态修复后"), {
            dshFetch: (url) => JSON.stringify({
                ok: true,
                status: 200,
                contentType: "application/json; charset=utf-8",
                bodyBase64: Buffer.from(/\/state(?:[?&#]|$)/.test(url) ? STATE_JSON : "{}", "utf8").toString("base64"),
            }),
        });
        const { win, calls, proxyCalls } = boot(bridge, NATIVE_STATE);

        const res = await win.fetch("/dsh-pet-7340/state?force=1");
        const j = await res.json();
        assert(proxyCalls.length === 1, "有端口时 /state 必须走原生代理，实际=" + proxyCalls.length);
        assert(
            proxyCalls[0].url === "http://127.0.0.1:34567/dsh-pet-7340/state?force=1",
            "代理 URL 必须拼上 proxyBase，实际=" + proxyCalls[0].url,
        );
        assert(!calls.some((c) => /\/state(?:[?&#]|$)/.test(c.url)),
            "有端口时 /state 不得走浏览器 fetch（会 403 丢原生叶子）");
        assert(j.sections.workStatus.data.text === "工作中", "原生 workStatus 叶子必须保留");
        assert(j.pets["pet-1"].anim.data.name === "idle", "原生 anim 叶子必须保留");
        assert(j.sections.balance.data.provider === "lab", "balance 仍由 Lab 覆盖");
        console.log("ok 11 有端口时 /state 走原生代理（原生叶子不丢）");
    }

    // ── 12. 失败余额不进 30s TTL（P2-E）────────────────────────
    // 旧写法把 {ok:false} 也写进 cache.data + 刷新 at ⇒ 用户刚配好 key，
    // 桌宠仍显示 30s 前的失败。修法是失败只记短退避，成功才进 TTL。
    {
        const bridge = Object.assign(goodBridge(), {
            queryBalanceJson: () => JSON.stringify({ ok: false, provider: "lab", reason: "fetch-error" }),
        });
        const { win, balanceCalls } = boot(bridge, NATIVE_STATE);

        const first = await (await win.fetch("/dsh-pet-7340/state")).json();
        assert(first.sections.balance.data.ok === false, "首次查询失败要如实暴露，不能伪冒成功");
        assert(balanceCalls.length === 1, "首次必须真查一次，实际=" + balanceCalls.length);

        await win.fetch("/dsh-pet-7340/state");
        assert(balanceCalls.length === 1, "失败后短退避内不得重复打 API，实际=" + balanceCalls.length);

        // 回拨失败时间戳，模拟 3s 退避到期
        win.__labDshBalance.failAt = Date.now() - 4000;
        await win.fetch("/dsh-pet-7340/state");
        assert(balanceCalls.length === 2, "退避到期必须立刻重试（不再粘 30s），实际=" + balanceCalls.length);
        console.log("ok 12 失败余额短退避重试（成功才进 TTL）");
    }

    // ── 13. 异步桥（2026-12-14 卡顿修复）：dshFetchAsync 挂起期间不阻塞，回调后才 resolve ──
    //
    // 事故原型：同步 bridge.dshFetch 在 WebView JS 线程上执行，/state 是 1s 长轮询
    // ⇒ 整个页面每 1s 冻结 1s；改 *Async + window.__labBridgeDone 回调 Promise。
    {
        const STATE_JSON = JSON.stringify(NATIVE_STATE);
        let pendingReqId = null;
        let asyncCalls = 0;
        let syncCalls = 0;
        const bridge = Object.assign(goodBridge("异步"), {
            dshFetch: () => { syncCalls++; throw new Error("异步桥可用时不得走同步 dshFetch"); },
            dshFetchAsync: (url, method, body, reqId) => {
                asyncCalls++;
                pendingReqId = reqId;
                // 模拟异步：不立即回调，由测试手动触发
            },
        });
        const { win } = boot(bridge, NATIVE_STATE);
        let resolved = false;
        const p = win.fetch("/dsh-pet-7340/state").then((res) => res.json()).then((j) => { resolved = true; return j; });
        await new Promise((r) => setTimeout(r, 30));
        assert(asyncCalls === 1, "应调用 dshFetchAsync 一次，实际=" + asyncCalls);
        assert(syncCalls === 0, "不得回退到同步 dshFetch");
        assert(!resolved, "异步回调前 fetch 不能 resolve（JS 线程不被阻塞、Promise 挂起等待）");
        assert(typeof pendingReqId === "string" && pendingReqId.length > 0, "reqId 必须存在");
        win.__labBridgeDone(pendingReqId, JSON.stringify({
            ok: true, status: 200, contentType: "application/json; charset=utf-8",
            bodyBase64: Buffer.from(STATE_JSON, "utf8").toString("base64"),
        }));
        const j = await p;
        assert(j.sections.workStatus.data.text === "工作中", "异步回调后原生叶子必须到齐");
        console.log("ok 13 异步桥 dshFetchAsync + __labBridgeDone 回调（不阻塞 JS 线程）");
    }

    console.log("\nPET API SMOKE: ALL GREEN");
})().catch((e) => { console.error(e); process.exit(1); });
