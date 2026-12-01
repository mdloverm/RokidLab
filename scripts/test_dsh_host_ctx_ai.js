/*
 * 阶段 C 冒烟测试（2026-11-25）：dsh ctx 三个 AI 座位接 Lab 真能力。
 *
 * 官方契约（deepseek-harness 源码精读）：
 * - agentDefaultModel.currentSelection() 同步 → {provider, model, reasoningEffort?}
 * - credentials.resolve(ref) → Promise<{value, source} | undefined>
 * - llm.stream(options) → AsyncIterable<StreamChunk>；finish 终止态 {kind:"error"|"stop",...}
 *
 * 判据：三座位按契约形状暴露、三条取用路径（ctx 属性 / ctx.get|inject / require 官方模块名）
 * 同一实例；chunk 序列合法且失败归一化成 error finish；无 bridge fail-closed 不伪冒模型输出。
 *
 * 运行：node scripts/test_dsh_host_ctx_ai.js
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

/** boot(withBridge)：withBridge=true 注入三个 AI 方法的 mock；false 则完全不注入（fail-closed）。 */
function boot(withBridge, overrides) {
    const calls = { selection: 0, resolve: [], stream: [] };
    const host = {
        lang: () => "zh",
        pluginFallbackText: () => "fb",
        pluginBackLabel: () => "Back",
        onSlotsChanged: () => { }, onServicesChanged: () => { },
        onCommandsChanged: () => { }, onCommandOptions: () => { },
        getSetting: () => "null", setSetting: () => { }, unsetSetting: () => { },
        openUrl: () => { },
    };
    if (withBridge) {
        host.currentSelectionJson = () => {
            calls.selection++;
            return JSON.stringify({ provider: "deepseek", model: "deepseek-chat" });
        };
        host.resolveCredentialJson = (ref) => {
            calls.resolve.push(ref);
            if (ref === "DEEPSEEK_API_KEY") {
                return JSON.stringify({ value: "sk-test-key", source: "lab" });
            }
            return "null";
        };
        host.llmStreamJson = (optionsJson) => {
            calls.stream.push(JSON.parse(optionsJson));
            if (calls.stream.length === 1) {
                return JSON.stringify([
                    { type: "block-start", index: 0, blockType: "text" },
                    { type: "text-delta", index: 0, text: "你好" },
                    { type: "text-delta", index: 0, text: "世界" },
                    { type: "block-end", index: 0, block: { type: "text", text: "你好世界" } },
                    { type: "finish", reason: { kind: "stop" } },
                ]);
            }
            // 第二次调用返回 error finish（验证失败归一化）
            return JSON.stringify([
                { type: "finish", reason: { kind: "error", failure: { code: "timeout", message: "too slow" } } },
            ]);
        };
    }
    if (overrides) Object.assign(host, overrides);
    const win = {
        LabHost: host,
        React: {
            createElement: (type, props) => Object.assign({}, props || {}, { type }),
            Fragment: Symbol.for("react.fragment"),
            Component: function () { },
            useState: (v) => [v === undefined ? null : v, function () { }],
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: {
            getElementById: () => ({ textContent: "", style: {} }),
            body: { appendChild: () => { } },
            head: { appendChild: () => { } },
            createElement: () => ({ textContent: "", style: {}, setAttribute: () => { } }),
            querySelectorAll: () => [],
        },
        location: { search: "" },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; }, clearTimeout: () => { },
        setInterval: () => 0, clearInterval: () => { },
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls, host };
}

function loadPlugin(win, id, apply) {
    win.__ModuleLoader__.load({ id, factory: () => ({ apply }) });
}

(async function main() {
    // ── 1. ctx 属性：三座位形状对齐官方契约 ──────────────────────
    {
        const { win, calls } = boot(true);
        const seen = {};
        loadPlugin(win, "ctx-ai", (ctx) => {
            seen.selection = ctx.agentDefaultModel.currentSelection();
            seen.llm = ctx.llm;
            seen.credentials = ctx.credentials;
        });
        assert(seen.selection.provider === "deepseek" && seen.selection.model === "deepseek-chat",
            "currentSelection 同步返回官方形状: " + JSON.stringify(seen.selection));
        assert(typeof seen.llm.stream === "function" && typeof seen.llm.listProviders === "function"
            && typeof seen.llm.listModels === "function" && typeof seen.llm.resolveModelInfo === "function",
            "llm 门面具备官方方法面");
        assert(typeof seen.credentials.resolve === "function" && typeof seen.credentials.describe === "function",
            "credentials 门面具备官方方法面");
        assert(calls.selection === 1, "currentSelection 转发到 bridge 一次");
        console.log("ok 1 ctx 属性三座位同步/方法面符合官方契约");
    }

    // ── 2. llm.stream：AsyncIterable + 完整 chunk 序列 ───────────
    {
        const { win, calls } = boot(true);
        const seen = {};
        loadPlugin(win, "stream-probe", async (ctx) => {
            const chunks = [];
            for await (const c of ctx.llm.stream({ provider: "deepseek", model: "deepseek-chat",
                messages: [{ role: "user", content: [{ type: "text", text: "hi" }] }] })) {
                chunks.push(c);
            }
            seen.chunks = chunks;
            seen.iterable = ctx.llm.stream({ messages: [] });
        });
        // apply 是 async，for-await 在微任务里跑；等一轮微任务
        await new Promise((r) => setImmediate(r));
        const chunks = seen.chunks || [];
        assert(chunks.length === 5, "chunk 共 5 条: " + JSON.stringify(chunks));
        assert(chunks[0].type === "block-start" && chunks[0].blockType === "text", "首条 block-start(text)");
        assert(chunks[1].type === "text-delta" && chunks[2].type === "text-delta", "两条 text-delta");
        assert(chunks[3].type === "block-end" && chunks[3].block.text === "你好世界", "block-end 带完整文本");
        assert(chunks[4].type === "finish" && chunks[4].reason.kind === "stop", "finish(stop) 终止");
        assert(calls.stream.length === 1 && calls.stream[0].messages[0].content[0].text === "hi",
            "options 原样转给 bridge");
        assert(seen.iterable && typeof seen.iterable[Symbol.asyncIterator] === "function", "返回 AsyncIterable");
        // lazy：第二次 stream 只构造不消费 → 不应再次调 bridge
        assert(calls.stream.length === 1, "stream 惰性：只构造不消费不触发 bridge");
        console.log("ok 2 llm.stream 是 AsyncIterable，chunk 序列合法且惰性求值");
    }

    // ── 3. 第二次 stream → error finish（失败归一化）─────────────
    {
        const { win } = boot(true);
        const seen = {};
        loadPlugin(win, "error-probe", async (ctx) => {
            // 第一次消费掉成功流
            const it1 = ctx.llm.stream({ messages: [] });
            while (!(await it1.next()).done) { }
            // 第二次应拿到 error finish
            const chunks = [];
            for await (const c of ctx.llm.stream({ messages: [] })) chunks.push(c);
            seen.chunks = chunks;
        });
        await new Promise((r) => setImmediate(r));
        const chunks = seen.chunks || [];
        assert(chunks.length === 1 && chunks[0].type === "finish"
            && chunks[0].reason.kind === "error" && chunks[0].reason.failure.code === "timeout",
            "失败产出终止 error finish: " + JSON.stringify(chunks));
        console.log("ok 3 stream 失败归一化为 error finish（不 throw）");
    }

    // ── 4. credentials.resolve：Promise + ref 透传 + 未授权 undefined ─
    {
        const { win, calls } = boot(true);
        const seen = {};
        loadPlugin(win, "cred-probe", async (ctx) => {
            seen.ok = await ctx.credentials.resolve("DEEPSEEK_API_KEY");
            seen.miss = await ctx.credentials.resolve("OPENAI_API_KEY");
            seen.desc = await ctx.credentials.describe("DEEPSEEK_API_KEY");
        });
        await new Promise((r) => setImmediate(r));
        assert(seen.ok && seen.ok.value === "sk-test-key" && seen.ok.source === "lab",
            "resolve 返回 {value,source}: " + JSON.stringify(seen.ok));
        assert(seen.miss === undefined, "未授权 ref → undefined");
        assert(seen.desc && seen.desc.source === "lab" && !("value" in seen.desc), "describe 不含明文");
        assert(calls.resolve.length === 2 && calls.resolve[0] === "DEEPSEEK_API_KEY", "ref 原样透传 bridge");
        console.log("ok 4 credentials.resolve Promise 形状 + ref 透传 + describe 不含明文");
    }

    // ── 5. 三条取用路径同一实例（ctx 属性 / get / inject / require）──
    {
        const { win } = boot(true);
        const seen = {};
        loadPlugin(win, "paths-probe", (ctx) => {
            seen.ctxLlm = ctx.llm;
            seen.getLlm = ctx.get("llm");
            seen.namespaced = ctx.get("@deepseek-ai/dsh-llm");
            seen.reqLlm = ctx.__dshRequire ? ctx.__dshRequire("@deepseek-ai/dsh-llm") : null;
            ctx.inject(["agentDefaultModel", "credentials"], (inj) => {
                seen.injModel = inj.get("agentDefaultModel");
                seen.injCred = inj.get("credentials");
            });
        });
        assert(seen.ctxLlm === seen.getLlm && seen.ctxLlm === seen.namespaced,
            "ctx.llm === ctx.get('llm') === ctx.get(官方模块名)");
        assert(seen.injModel && typeof seen.injModel.currentSelection === "function"
            && seen.injCred && typeof seen.injCred.resolve === "function", "ctx.inject 拿到同款门面");
        // requireShim 不经 ctx 暴露，用模块装载器的 require 注入验证
        let reqSeen = null;
        win.__ModuleLoader__.load({
            id: "require-probe",
            factory: (require) => ({ apply: () => { reqSeen = require("@deepseek-ai/dsh-llm"); } }),
        });
        // 必须 === ctx 属性那个实例：stub 也有 stream 方法，只查 typeof 会放过 stub 降级
        assert(reqSeen === seen.ctxLlm, "require('@deepseek-ai/dsh-llm') 拿到同一真门面（非 stub）");
        console.log("ok 5 ctx 属性 / get / inject / require 四条路径同一真门面");
    }

    // ── 6. llm 辅助面 listProviders/listModels/resolveModelInfo ────
    {
        const { win } = boot(true);
        const seen = {};
        loadPlugin(win, "aux-probe", async (ctx) => {
            seen.providers = ctx.llm.listProviders();
            seen.models = await ctx.llm.listModels("deepseek");
            seen.info = await ctx.llm.resolveModelInfo("deepseek", "deepseek-chat");
        });
        await new Promise((r) => setImmediate(r));
        assert(Array.isArray(seen.providers) && seen.providers[0].id === "deepseek", "listProviders 当前 provider");
        assert(seen.models[0].id === "deepseek-chat" && seen.models[0].provider === "deepseek", "listModels 当前 model");
        assert(seen.info.id === "deepseek-chat" && seen.info.name === "deepseek-chat", "resolveModelInfo 形状");
        console.log("ok 6 llm 辅助面返回当前配置，不伪造目录");
    }

    // ── 7. fail-closed：无 bridge 不伪冒 ──────────────────────────
    {
        const { win } = boot(false);
        const seen = {};
        loadPlugin(win, "no-bridge-ai", async (ctx) => {
            seen.selection = ctx.agentDefaultModel.currentSelection();
            seen.resolve = await ctx.credentials.resolve("DEEPSEEK_API_KEY");
            const chunks = [];
            for await (const c of ctx.llm.stream({ messages: [] })) chunks.push(c);
            seen.chunks = chunks;
        });
        await new Promise((r) => setImmediate(r));
        assert(seen.selection.provider === "lab" && seen.selection.model === "unknown",
            "无桥 currentSelection 不伪冒: " + JSON.stringify(seen.selection));
        assert(seen.resolve === undefined, "无桥 resolve undefined");
        assert(seen.chunks.length === 1 && seen.chunks[0].type === "finish"
            && seen.chunks[0].reason.kind === "error" && seen.chunks[0].reason.failure.code === "bridge-unavailable",
            "无桥 stream → error finish: " + JSON.stringify(seen.chunks));
        console.log("ok 7 无 bridge 三座位 fail-closed，不伪造模型输出");
    }

    // ── 8. bridge 方法抛异常 → error finish（不泄漏异常给插件）──
    {
        const { win, calls } = boot(true, {
            llmStreamJson: () => { throw new Error("bridge exploded"); },
            currentSelectionJson: () => { throw new Error("bad selection"); },
            resolveCredentialJson: () => { throw new Error("bad cred"); },
        });
        const seen = {};
        loadPlugin(win, "throw-probe", async (ctx) => {
            seen.selection = ctx.agentDefaultModel.currentSelection();
            seen.resolve = await ctx.credentials.resolve("DEEPSEEK_API_KEY");
            const chunks = [];
            for await (const c of ctx.llm.stream({ messages: [] })) chunks.push(c);
            seen.chunks = chunks;
        });
        await new Promise((r) => setImmediate(r));
        assert(seen.selection.provider === "lab" && seen.selection.model === "unknown",
            "selection 抛错被吞 → unknown: " + JSON.stringify(seen.selection));
        assert(seen.resolve === undefined, "resolve 抛错被吞 → undefined");
        assert(seen.chunks.length === 1 && seen.chunks[0].type === "finish"
            && seen.chunks[0].reason.kind === "error" && seen.chunks[0].reason.failure.code === "bridge-error",
            "stream 桥抛错 → bridge-error finish: " + JSON.stringify(seen.chunks));
        console.log("ok 8 bridge 抛异常被归一化为 error finish，不泄漏给插件");
    }

    console.log("\nCTX AI SMOKE: ALL GREEN");
})().catch((e) => {
    console.error(e && e.stack || e);
    process.exit(1);
});
