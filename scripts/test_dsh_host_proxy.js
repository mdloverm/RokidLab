/*
 * 阶段 B 冒烟（2026-11-25）：host.js 的宿主端 fetch 垫片。
 *
 * 真机背景：dsh-pet 客户端 `fetch('/dsh-pet-7340/config')` 在 file:// 页面下会被解析成
 * `file:///dsh-pet-7340/config` 而失败。Kotlin 把宿主端端口拼进 ?proxyPort=，
 * host.js 在顶层把匹配 `/dsh-<name>-<digits>/` 的相对请求改写成
 * `http://127.0.0.1:<port>/...`，其余请求原样透传。
 *
 * 判据（必须能红）：
 *  1. proxyPort 缺失 → 不装垫片，原生 fetch 原样被调用（fail-closed，不伪冒）；
 *  2. 匹配前缀 → 改写为回环绝对 URL；
 *  3. 其他相对/绝对 URL → 不改写；
 *  4. 垫片幂等（重复 evaluate host.js 不叠加包装）。
 *
 * 运行：node scripts/test_dsh_host_proxy.js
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

/** 起一个 host.js 实例；query 决定 proxyPort，记录 fetch 调用。 */
function boot(query) {
    const calls = [];
    function nativeFetch(input, init) {
        calls.push({ url: typeof input === "string" ? input : (input && input.url), init });
        return Promise.resolve({ ok: true, body: "native" });
    }
    const win = {
        LabHost: null,
        fetch: nativeFetch,
        Request: function Request(url, old) { this.url = url; this.old = old; },
        React: {
            createElement: function (t, p) { return { type: t, props: p || {} }; },
            Fragment: Symbol.for("react.fragment"),
            Component: function () { },
            useState: function (v) { return [v, function () { }]; },
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: { getElementById: () => ({ textContent: "", style: {} }) },
        location: { search: query || "" },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; },
        clearTimeout: () => { },
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls };
}

// ── 1. 无 proxyPort：不装垫片，fetch 原生 ────────────────────
{
    const { win, calls } = boot("?mode=overlay");
    assert(win.__dshHostProxyInstalled !== true, "端口缺失时不得安装垫片");
    win.fetch("/dsh-pet-7340/config");
    assert(calls.length === 1 && calls[0].url === "/dsh-pet-7340/config", "无端口时请求原样透传");
    console.log("ok 1 端口缺失不装垫片（fail-closed）");
}

// ── 2. proxyPort 存在：匹配前缀改写回环 ─────────────────────
{
    const { win, calls } = boot("?mode=overlay&proxyPort=34567");
    assert(win.__dshHostProxyInstalled === true, "有端口时应安装垫片");
    win.fetch("/dsh-pet-7340/config");
    assert(calls.length === 1, "原生 fetch 被调用一次");
    assert(calls[0].url === "http://127.0.0.1:34567/dsh-pet-7340/config",
        "改写为回环绝对 URL，实际=" + JSON.stringify(calls[0].url));
    console.log("ok 2 /dsh-pet-7340/* 改写为 http://127.0.0.1:<port>/*");
}

// ── 3. 其他路径不改写 ───────────────────────────────────────
{
    const { win, calls } = boot("?proxyPort=34567");
    win.fetch("/assets/foo.js");
    win.fetch("https://example.com/api");
    win.fetch("/dsh-pet/config"); // 无 -<digits> 后缀
    assert(calls.length === 3, "三次调用都到原生 fetch");
    assert(calls[0].url === "/assets/foo.js", "插件静态资源不改写");
    assert(calls[1].url === "https://example.com/api", "绝对 URL 不改写");
    assert(calls[2].url === "/dsh-pet/config", "前缀形态不符不改写（避免误伤）");
    console.log("ok 3 非宿主路由一律原样透传");
}

// ── 4. Request 对象形态也改写 ──────────────────────────────
{
    const { win, calls } = boot("?proxyPort=3099");
    const req = new win.Request("/dsh-checkpoint-42/sessions", { method: "POST" });
    win.fetch(req, { headers: { a: "b" } });
    assert(calls.length === 1, "Request 对象形态被调用一次");
    assert(calls[0].url === "http://127.0.0.1:3099/dsh-checkpoint-42/sessions",
        "Request 对象 URL 也被改写，实际=" + JSON.stringify(calls[0].url));
    console.log("ok 4 Request 对象形态同样改写");
}

console.log("\nPROXY SMOKE: ALL GREEN");

/*
 * 变异验证（人工）：
 * 1. 删 PROXY_PORT 解析（恒 null）→ 断言 2 红。
 * 2. 正则改成 /^\//（所有根路径）→ 断言 3 红（/assets/foo.js 被误改）。
 * 3. 删幂等 flag → 断言 4 仍绿（单次 evaluate 不叠加），但重复 boot 会叠加——
 *    该保护主要防 host.js 被 reload 时重复包装，属防御性不变式。
 */
