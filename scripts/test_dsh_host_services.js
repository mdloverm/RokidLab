/*
 * C 冒烟测试（2026-11-24）：host.js 的三个真服务门面 + 服务面台账上报。
 *
 * 官方契约（源码精读，非反推）：
 * - ui-theme：getTheme / setTheme（唯一偏好写入口、未注册 id 抛错）/ register（重复抛错）
 *   / overrideTokens（{light,dark} 双值 + 同 source 整层替换）/ exportInspectTokens；
 *   全部返回 disposer。
 * - ui-settings config-form：get(entryId) → getSnapshot/subscribe/set/unset；
 *   whileServed(namespaces, register) 返回 disposer；developerTools.enabled 是 ObservableSnapshot。
 * - ui-commands contract：register(contribution) → disposer；name 无前导斜杠、跨贡献唯一。
 *
 * 判据：theme **只转发不造真相**（无 bridge → 服务缺席，不伪造空注册表）；
 * configForms 复用 settingsScope 的持久化；commands 与 services 都 report-all 上报。
 *
 * 运行：node scripts/test_dsh_host_services.js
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
 * boot(withBridge)：起一个 host.js 实例。
 * withBridge=false 时 LabHost 没有 theme* 方法——用于验证「无桥 = 服务缺席，不伪造」。
 */
function boot(withBridge, overrides, search) {
    const calls = { slots: [], services: [], commands: [], options: [], themeSet: [], themeRegister: [], disposed: [] };
    const settings = {}; // ns → { field: value }
    const host = {
        lang: () => "zh",
        pluginFallbackText: () => "fb",
        pluginBackLabel: () => "Back",
        onSlotsChanged: (j) => calls.slots.push(j),
        onServicesChanged: (j) => calls.services.push(j),
        onCommandsChanged: (j) => calls.commands.push(j),
        onCommandOptions: (id, j) => calls.options.push([id, j]),
        getSetting: (ns) => (settings[ns] ? JSON.stringify(settings[ns]) : "null"),
        setSetting: (ns, field, json) => {
            settings[ns] = settings[ns] || {};
            settings[ns][field] = JSON.parse(json);
        },
        unsetSetting: (ns, field) => { if (settings[ns]) delete settings[ns][field]; },
        openUrl: () => { },
    };
    if (withBridge) {
        host.themeGet = () => JSON.stringify({
            preference: "dark", themeId: "dark", colorScheme: "dark",
            themes: ["light", "dark"], revision: 7, tokens: { "--dsw-alias-bg-base": "#000" },
        });
        host.themeSet = (id) => { calls.themeSet.push(id); return id === "nope" ? "theme \"nope\" is not registered" : ""; };
        host.themeRegister = (json) => {
            calls.themeRegister.push(json);
            const def = JSON.parse(json);
            if (!def.id) return JSON.stringify({ error: "theme id is required" });
            return JSON.stringify({ handle: "theme-1" });
        };
        host.themeOverride = (src, json) => {
            if (json.indexOf('"light"') < 0) return JSON.stringify({ error: "requires light and dark" });
            return JSON.stringify({ handle: "ovr-1" });
        };
        host.themeDispose = (handle) => { calls.disposed.push(handle); };
        host.themeInspect = () => JSON.stringify([{ name: "--dsw-alias-bg-base", description: "d", valueType: "CSS color", requiresLightAndDark: true }]);
        // 工具桥（阶段 D）
        host.listTools = () => JSON.stringify({ tools: [{ name: "read_text_file", description: "read a file" }] });
        host.callTool = (name, args) => {
            host.calls = host.calls || [];
            host.calls.push([name, args]);
            return JSON.stringify({ ok: true, result: "ok-result" });
        };
    }
    if (overrides) Object.assign(host, overrides);
    const win = {
        LabHost: host,
        React: {
            createElement: function (type, props) {
                const p = Object.assign({}, props || {});
                if (arguments.length > 2) {
                    const kids = Array.prototype.slice.call(arguments, 2);
                    p.children = kids.length === 1 ? kids[0] : kids;
                }
                return { type: type, props: p };
            },
            Fragment: Symbol.for("react.fragment"),
            Component: function Component() { },
            useState: function (v) { return [v === undefined ? null : v, function () { }]; },
        },
        ReactDOM: { createRoot: () => ({ render: () => { } }), hydrateRoot: () => { } },
        document: { getElementById: () => ({ textContent: "", style: {} }) },
        location: { search: search || "" },
        console: { warn: () => { }, error: () => { }, log: () => { } },
        setTimeout: (fn) => { fn(); return 0; },
        clearTimeout: () => { },
    };
    win.window = win;
    const ctx = vm.createContext(win);
    vm.runInContext(source, ctx, { filename: "host.js" });
    return { win, calls, settings };
}

/** 装载一个插件：apply 拿到 ctx，测试把要断言的东西塞进 captured。 */
function loadPlugin(win, id, apply) {
    win.__ModuleLoader__.load({ id, factory: () => ({ apply }) });
}

// ── 1. ctx.theme：转发到宿主 + disposer 回收 ────────────────────
{
    const { win, calls } = boot(true);
    const seen = {};
    loadPlugin(win, "theme-probe", (ctx) => {
        seen.theme = ctx.theme;
        seen.snapshot = ctx.theme.getTheme();
        seen.inspect = ctx.theme.exportInspectTokens();
        seen.disposer = ctx.theme.register({ id: "eva", colorScheme: "dark", tokens: { "--a": "#111" } });
        seen.ovrDisposer = ctx.theme.overrideTokens("eva-pkg", { "--a": { light: "#fff", dark: "#000" } });
        try {
            ctx.theme.setTheme("nope");
            seen.setThemeThrew = false;
        } catch (e) {
            seen.setThemeThrew = true;
            seen.setThemeMessage = e.message;
        }
        try {
            ctx.theme.overrideTokens("bad", { "--a": "naked-string" });
            seen.bareThrew = false;
        } catch (e) {
            seen.bareThrew = true;
        }
    });
    assert(seen.snapshot && seen.snapshot.revision === 7, "getTheme 转发宿主快照");
    assert(seen.snapshot.tokens["--dsw-alias-bg-base"] === "#000", "快照 token 原样");
    assert(seen.inspect.length === 1 && seen.inspect[0].name === "--dsw-alias-bg-base", "exportInspectTokens 转发");
    assert(typeof seen.disposer === "function", "register 返回 disposer（官方语义）");
    assert(typeof seen.ovrDisposer === "function", "overrideTokens 返回 disposer");
    assert(seen.setThemeThrew && /not registered/.test(seen.setThemeMessage), "setTheme 未注册 id 抛错（宿主错误冒泡）");
    assert(seen.bareThrew, "裸字符串 token 被拒（官方 teaching error 语义）");
    assert(calls.themeSet.length === 1 && calls.themeSet[0] === "nope", "setTheme 转发到宿主");
    seen.disposer();
    seen.ovrDisposer();
    assert(calls.disposed.length === 2, "disposer 回调宿主 themeDispose: " + JSON.stringify(calls.disposed));
    console.log("ok 1 ctx.theme 只转发（真值在 Kotlin）+ disposer 回收到宿主");
}

// ── 2. 无桥 = 服务缺席，不伪造空注册表 ─────────────────────────
{
    const { win } = boot(false);
    const seen = {};
    loadPlugin(win, "no-bridge", (ctx) => {
        seen.snapshot = ctx.theme.getTheme();
        try {
            ctx.theme.register({ id: "x", colorScheme: "dark" });
            seen.registerThrew = false;
        } catch (e) {
            seen.registerThrew = true;
        }
        seen.inspect = ctx.theme.exportInspectTokens();
    });
    assert(seen.snapshot === undefined, "无 bridge 时 getTheme 返回 undefined（缺席，不是空对象）");
    assert(seen.registerThrew, "无 bridge 时 register 抛错（不假装成功）");
    assert(Array.isArray(seen.inspect) && seen.inspect.length === 0, "无 bridge 时 inspect 为空目录");
    console.log("ok 2 无 bridge → theme 服务缺席（不伪造空注册表）");
}

// ── 3. ctx.configForms：get 复用 settingsScope 持久化 ──────────
{
    const { win, settings } = boot(true);
    const seen = {};
    loadPlugin(win, "cfg-probe", (ctx) => {
        const form = ctx.configForms.get("eva-settings");
        seen.shape = {
            hasSnapshot: typeof form.getSnapshot === "function",
            hasSubscribe: typeof form.subscribe === "function",
            hasSet: typeof form.set === "function",
            hasUnset: typeof form.unset === "function",
        };
        // ⚠️ getSnapshot().value 是持久化缓存的**同一引用**（官方 useSyncExternalStore
        // 要求引用稳定），断言中间态必须深拷贝——否则后续 set/unset 会把三个"快照"一起改掉
        const snap = () => JSON.stringify(form.getSnapshot().value);
        seen.initial = snap();
        form.set("mode", "sync");
        seen.afterSet = snap();
        // 落盘断言必须在 unset 之前采集（unset 会真删掉持久化字段——"落盘快照"不存证就等于没测）
        seen.persistedAfterSet = JSON.stringify(settings["eva-settings"]);
        form.unset("mode");
        seen.afterUnset = snap();
        // whileServed：served 判据 = 本页是否注册了 settings.* 槽（见 host.js KDoc）。
        // 此插件**先注册设置槽**，所以注册时会立即执行 register。
        ctx.slots.inject("s", () => ctx.slots.register({ name: "settings.general.item" }, function () { }));
        seen.servedCalled = false;
        seen.servedDispose = ctx.configForms.whileServed(["eva-settings"], () => {
            seen.servedCalled = true;
            return () => { seen.servedOff = true; };
        });
        // developerTools.enabled 是 ObservableSnapshot（不是裸 boolean）
        seen.devTools = {
            snapshot: ctx.configForms.developerTools.enabled.getSnapshot(),
            hasSubscribe: typeof ctx.configForms.developerTools.enabled.subscribe === "function",
        };
    });
    assert(seen.shape.hasSnapshot && seen.shape.hasSubscribe && seen.shape.hasSet && seen.shape.hasUnset,
        "ConfigForm 四方法齐全，形状 = 官方 settings scope");
    assert(seen.initial === "{}", "初始空对象: " + seen.initial);
    assert(JSON.parse(seen.afterSet).mode === "sync", "set 生效: " + seen.afterSet);
    assert(seen.persistedAfterSet !== undefined, "set 必须落到宿主持久化（bridge.setSetting）");
    assert(JSON.stringify(JSON.parse(seen.persistedAfterSet)) === JSON.stringify({ mode: "sync" }),
        "set 落盘内容正确: " + seen.persistedAfterSet);
    assert(JSON.parse(seen.afterUnset).mode === undefined, "unset 生效: " + seen.afterUnset);
    assert(seen.servedCalled, "whileServed 在有 settings 槽时执行 register");
    assert(typeof seen.servedDispose === "function", "whileServed 返回 disposer");
    seen.servedDispose();
    assert(seen.servedOff === true, "disposer 触发注册方回收");
    assert(seen.devTools.snapshot === false && seen.devTools.hasSubscribe, "developerTools.enabled 是 ObservableSnapshot(false)");

    // whileServed 的**回收半边**：没有 settings 槽的插件不该被服务，
    // 槽位后补注册时必须自动进入服务态（C 遗留项"whileServed 不回收"的正面验证）。
    {
        const b = boot(true);
        const state = { called: 0 };
        loadPlugin(b.win, "no-settings-slot", (ctx) => {
            // 只有非 settings 槽 ⇒ 不应被服务
            ctx.slots.inject("d", () => ctx.slots.register({ name: "conversation.input.dock" }, function () { }));
            ctx.configForms.whileServed(["x-settings"], () => {
                state.called += 1;
                return () => { };
            });
        });
        assert(state.called === 0, "无 settings 槽时不注册（官方 'no owner → no page' 语义）: " + state.called);

        // 重载时补上 settings 槽 ⇒ 重新求值后进入服务态
        loadPlugin(b.win, "with-settings-slot", (ctx) => {
            ctx.slots.inject("s", () => ctx.slots.register({ name: "settings.section" }, function () { }));
            ctx.configForms.whileServed(["x-settings"], () => {
                state.called += 1;
                return () => { };
            });
        });
        assert(state.called === 1, "有 settings 槽时注册: " + state.called);
    }
    console.log("ok 3 ctx.configForms（get 复用真持久化 / whileServed 双向 / developerTools）");
}

// ── 4. ctx.commands：注册 + report-all + disposer ──────────────
{
    const { win, calls } = boot(true);
    const seen = {};
    loadPlugin(win, "cmd-probe", (ctx) => {
        seen.d1 = ctx.commands.register({
            name: "/sync", label: () => "Sync", description: () => "sync now",
        });
        seen.d2 = ctx.commands.register({ name: "Reset" });
        seen.list = ctx.commands.list();
        seen.noName = ctx.commands.register({});
    });
    assert(seen.list.length === 2, "两条命令入册: " + JSON.stringify(seen.list));
    assert(seen.list[0].name === "sync", "前导斜杠被剥掉（官方：name 无前导斜杠）");
    assert(seen.list[0].label === "Sync", "label() 被调用求值");
    assert(seen.list[1].label === "Reset", "缺 label 时回落 name（name 只剥前导斜杠，不改大小写）: " + JSON.stringify(seen.list[1]));
    const last = JSON.parse(calls.commands[calls.commands.length - 1]);
    assert(last.pluginId === "cmd-probe", "上报带插件 id");
    assert(last.commands.length === 2, "report-all 全量上报");
    seen.d1();
    const after = JSON.parse(calls.commands[calls.commands.length - 1]);
    assert(after.commands.length === 1 && after.commands[0].name === "Reset",
        "disposer 后再次 report-all（剩一条）: " + JSON.stringify(after.commands));
    console.log("ok 4 ctx.commands registry + report-all + disposer");
}

// ── 5. 服务面台账：provide / get / stub 三类各自上报 ───────────
{
    const { win, calls } = boot(true);
    const seen = {};
    loadPlugin(win, "svc-probe", (ctx) => {
        // 只 provide、不 get：必须**立刻**上报（否则"只发布不取用"的插件在台账里不存在）
        ctx.provide("betterLocale", { t: (k) => k });
        seen.afterProvide = calls.services.length;
    });
    assert(seen.afterProvide >= 1, "纯 provide 也触发上报（不依赖后续 get 顺带带出去）");
    const provideOnly = JSON.parse(calls.services[calls.services.length - 1]);
    assert(provideOnly.provided.indexOf("betterLocale") >= 0, "纯 provide 的 provided 面: " + JSON.stringify(provideOnly.provided));
    loadPlugin(win, "svc-probe", (ctx) => {
        ctx.provide("betterLocale", { t: (k) => k });
        ctx.get("betterLocale");          // consumed（命中插件发布）
        ctx.get("remote.settings");       // stub
    });
    const last = JSON.parse(calls.services[calls.services.length - 1]);
    assert(last.pluginId === "svc-probe", "服务上报带插件 id");
    assert(last.provided.indexOf("betterLocale") >= 0, "provided 面含 betterLocale: " + JSON.stringify(last.provided));
    assert(last.consumed.indexOf("betterLocale") >= 0, "consumed 面含 betterLocale");
    assert(last.stubs.some((s) => s.indexOf("remote.settings") >= 0), "stub 面含 remote.settings: " + JSON.stringify(last.stubs));
    // provide 的服务被 dispose 后，provided 面收敛
    loadPlugin(win, "svc-probe", (ctx) => { ctx.get("remote.settings"); });
    const after = JSON.parse(calls.services[calls.services.length - 1]);
    assert(after.provided.indexOf("betterLocale") < 0, "重载回收后 provided 面收敛: " + JSON.stringify(after.provided));
    console.log("ok 5 服务面台账（provided / consumed / stub 三分类 + 重载收敛）");
}

// ── 6. 命令执行派发：__dshRunCommand → command&execute 事件 ────
{
    const { win } = boot(true);
    const seen = {};
    loadPlugin(win, "cmd-exec", (ctx) => {
        // 插件只处理自己注册的命令 —— 这是"插件命令只有插件能执行"的落点
        ctx.on("command/execute", (payload) => {
            seen.last = payload;
        });
        ctx.commands.register({ name: "sync", label: () => "Sync" });
    });
    // Kotlin 派发：有订阅者 → 返回处理数 1
    seen.handled = win.__dshRunCommand("sync");
    assert(seen.handled === 1, "__dshRunCommand 返回处理者数: " + seen.handled);
    assert(seen.last && seen.last.name === "sync", "插件收到 {name}: " + JSON.stringify(seen.last));
    assert(seen.last.source === "lab-slash-menu", "payload 标注来源（Lab 命名空间约定）");

    // 未注册也派发（插件可能只想监听任意命令名）：仍返回 1，因为它有一个订阅者
    assert(win.__dshRunCommand("anything") === 1, "订阅者对任意命令名都会被调用");

    // 重载（LIFO 回收订阅）后 → 返回 0，Kotlin 侧据此回落"填进输入框"
    loadPlugin(win, "cmd-exec", () => { });
    assert(win.__dshRunCommand("sync") === 0, "无订阅者时返回 0（调用方回落输入框）");
    console.log("ok 6 __dshRunCommand 派发 command/execute（有订阅=1 / 无订阅=0）");
}

// ── 7. 官方 CommandUiSpec：action / popupSelect 两种执行通路 ──────
// ⚠️ popupSelect 的 options() 是 Promise（官方签名），断言必须等一个微任务周期：
// 同步断言只能看到"还没回传"，那是测试写错不是代码错。
(async () => {
    const { win, calls } = boot(true);
    const seen = { ran: [], selected: [] };
    loadPlugin(win, "ui-spec", (ctx) => {
        // action：官方 run(session)
        ctx.commands.register({
            name: "ping",
            label: () => "Ping",
            ui: { kind: "action", run: (session) => { seen.ran.push(session && session.sessionId); } },
        });
        // popupSelect：官方 options() + onSelect()
        ctx.commands.register({
            name: "pick",
            label: () => "Pick",
            ui: {
                kind: "popupSelect",
                options: () => Promise.resolve([
                    { id: "a", label: "Alpha", description: "first" },
                    { id: "b", label: "Beta" },
                    null,                       // 空项必须被跳过
                ]),
                onSelect: (option) => { seen.selected.push(option && option.id); },
            },
        });
        // 无 ui spec：走 Lab 的 command/execute 约定
        ctx.commands.register({ name: "legacy", label: () => "Legacy" });
        ctx.on("command/execute", (p) => { seen.legacy = p && p.name; });
    });

    // prepare 报告 kind
    assert(JSON.parse(win.__dshPrepareCommand("ping")).kind === "action", "prepare 报 action");
    assert(JSON.parse(win.__dshPrepareCommand("pick")).kind === "popupSelect", "prepare 报 popupSelect");
    assert(JSON.parse(win.__dshPrepareCommand("legacy")).kind === "", "无 spec 时 kind 为空");
    assert(JSON.parse(win.__dshPrepareCommand("nope")).kind === "", "未知命令 kind 为空");

    // action 直接执行（官方通路，返回 1）
    assert(win.__dshRunCommand("ping", "") === 1, "action 执行返回 1");
    assert(seen.ran.length === 1 && seen.ran[0] === "lab", "run(session) 真被调用: " + JSON.stringify(seen.ran));
    assert(seen.legacy === undefined, "action 不再走 command/execute（官方通路优先）");

    // popupSelect：先拉选项
    win.__dshRequestOptions("pick", "req-1");
    await new Promise((r) => setImmediate(r)); // options() 是 Promise，等它 settle
    const opts = calls.options.find((o) => o[0] === "req-1");
    assert(opts !== undefined, "选项经 bridge.onCommandOptions 回传（跨桥只传字符串）");
    const optList = JSON.parse(opts[1]).options;
    assert(optList.length === 2, "空项被跳过，剩 2 项: " + JSON.stringify(optList));
    assert(optList[0].id === "a" && optList[0].label === "Alpha" && optList[0].description === "first",
        "选项字段映射: " + JSON.stringify(optList[0]));
    assert(optList[1].label === "Beta" && optList[1].description === "", "缺 description 回落空串");

    // popupSelect 选中后执行
    assert(win.__dshRunCommand("pick", "b") === 1, "popupSelect 选中执行返回 1");
    assert(seen.selected.length === 1 && seen.selected[0] === "b", "onSelect 真被调用: " + JSON.stringify(seen.selected));
    assert(win.__dshRunCommand("pick", "") === 0, "无 optionId 的 popupSelect 不执行（返回 0）");

    // 无 spec → 回落 command/execute 事件约定
    assert(win.__dshRunCommand("legacy", "") >= 1, "legacy 走事件约定被处理");
    assert(seen.legacy === "legacy", "事件 payload 带 name");

    // uiKind 上报给 Kotlin（菜单据此决定是否拉选项）
    const last = JSON.parse(calls.commands[calls.commands.length - 1]);
    const byName = {};
    last.commands.forEach((c) => { byName[c.name] = c.uiKind; });
    assert(byName.ping === "action", "上报含 uiKind=action");
    assert(byName.pick === "popupSelect", "上报含 uiKind=popupSelect");
    assert(byName.legacy === "", "无 spec 上报 uiKind 为空");
    console.log("ok 7 官方 CommandUiSpec（action 直跑 / popupSelect 选项 / 无 spec 回落事件）");

    // ── 8. 宿主工具桥 ctx.tools（阶段 D 落地）────────────────────
    {
        // 授权插件：listTools 有内容，call 返回宿主结果
        const b = boot(true);
        const got = {};
        loadPlugin(b.win, "tool-ok", (ctx) => {
            got.list = ctx.tools.list();
            got.available = ctx.tools.available();
            got.call = ctx.tools.call("read_text_file", { path: "/mnt/lab/a.txt" });
            // args 省略必须等价于 {}（插件常写 call("list_files")）
            got.callNoArgs = ctx.tools.call("list_files");
            // 不可序列化参数必须返回错误而不是抛（抛会打断插件渲染）
            const circular = {};
            circular.self = circular;
            got.callCircular = ctx.tools.call("list_files", circular);
        });
        assert(got.list.length === 1 && got.list[0].name === "read_text_file",
            "tools.list 解析出工具: " + JSON.stringify(got.list));
        assert(got.available === true, "tools.available 为 true");
        assert(got.call.ok === true && got.call.result === "ok-result",
            "tools.call 返回宿主结果: " + JSON.stringify(got.call));
        assert(got.callNoArgs.ok === true, "省略 args 等价于 {}");
        assert(got.callCircular.ok === false && /serializable/.test(got.callCircular.error),
            "不可序列化参数返回错误而非抛异常: " + JSON.stringify(got.callCircular));

        // 未声明能力的插件：工具集为空（fail-closed），调用一律失败
        const none = boot(true, { listTools: () => '{"tools":[]}' });
        const noneGot = {};
        loadPlugin(none.win, "tool-none", (ctx) => {
            noneGot.list = ctx.tools.list();
            noneGot.available = ctx.tools.available();
        });
        assert(Array.isArray(noneGot.list) && noneGot.list.length === 0, "无能力时工具集为空");
        assert(noneGot.available === false, "无能力时 available=false（插件可据此降级）");

        // 无桥（Node 冒烟环境缺 listTools）：服务缺席，不伪造
        const noBridge = boot(false);
        const nbGot = {};
        loadPlugin(noBridge.win, "tool-nobridge", (ctx) => {
            nbGot.list = ctx.tools.list();
            nbGot.call = ctx.tools.call("x");
        });
        assert(Array.isArray(nbGot.list) && nbGot.list.length === 0, "无桥时 list 为空");
        assert(nbGot.call.ok === false && /unavailable/.test(nbGot.call.error),
            "无桥时 call 明确失败: " + JSON.stringify(nbGot.call));

        console.log("ok 8 ctx.tools 工具桥（成功 / 空能力 / 无桥三态 + 参数容错）");
    }
    // ── 9. ConfigForm 写回执 + ctx.inject 直接属性 + 配置模式 theme 沙箱（2026-12-16）────
    {
        const { win } = boot(true);
        let form = null, inj = null;
        loadPlugin(win, "cfg-ack", (ctx) => {
            form = ctx.configForms.get("theme-eva");
            ctx.inject(["slots", "sessions"], (i) => { inj = i; });
        });
        assert((await form.set("unit", "01")) === true,
            "settingsScope.set 必须 resolve true（dsh-theme-eva 据此判定写入成功，否则回滚开关）");
        assert((await form.set("unit", "02")) === true, "再次 set 同样 resolve true");
        assert((await form.unset("unit")) === true, "settingsScope.unset 必须 resolve true");
        // EVA 的 e.inject 回调写 i.slots.inject(...)：只给 .get 会导致直接属性 undefined 抛错
        assert(inj && typeof inj.slots.inject === "function",
            "ctx.inject 声明的依赖名直接挂属性（i.slots.inject 可调）");
        assert(inj.sessions !== undefined, "ctx.inject 未内置依赖返回 stub（不是 undefined）");
        console.log("ok 9 ConfigForm 写回执=true + ctx.inject 直接属性");

        // 配置模式：主题 client 的 register/setTheme 只作用于页面内虚拟表，不写全局 registry
        const cfg = boot(true, null, "?mode=config");
        const seen = {};
        loadPlugin(cfg.win, "eva-cfg", (ctx) => {
            const disposer = ctx.theme.register({ id: "eva-02", colorScheme: "dark", tokens: { "--a": "#111" } });
            ctx.theme.setTheme("eva-02");
            seen.pref = ctx.theme.getTheme().preference;
            seen.themes = ctx.theme.getTheme().themes;
            disposer();
            seen.themesAfterDispose = ctx.theme.getTheme().themes;
        });
        assert(cfg.calls.themeRegister.length === 0, "配置模式 register 不写全局 registry");
        assert(cfg.calls.themeSet.length === 0, "配置模式 setTheme 不写全局 registry");
        assert(cfg.calls.disposed.length === 0, "配置模式 disposer 不触碰全局句柄");
        assert(seen.pref === "eva-02", "配置模式 getTheme().preference 跟随页面内虚拟偏好: " + seen.pref);
        assert(seen.themes.indexOf("eva-02") >= 0, "配置模式 getTheme().themes 合并本页注册的虚拟主题");
        assert(seen.themesAfterDispose.indexOf("eva-02") < 0, "虚拟主题 disposer 撤掉后从 themes 消失");
        console.log("ok 10 配置模式 theme 沙箱（不污染全局 registry）");
    }
    console.log("\nSERVICES SMOKE: ALL GREEN");
})().catch((e) => {
    // ⚠️ async 块里的断言失败必须以非零退出码冒出来，否则 CI/人工都看不到红
    console.error("SERVICES SMOKE FAILED: " + (e && e.message));
    process.exit(1);
});

/*
 * 变异验证（人工）：
 * 1. themeService 里改成自带内存注册表（不调 bridge）→ 断言 2 红（无桥时也能 register）。
 * 2. 删 theme 的 register/overrideTokens 的 disposer 返回 → 断言 1 的 disposed 红。
 * 3. configForms.get 改成返回新建空对象（不接 settingsScope）→ 断言 3 的落盘红。
 * 4. commands 的 disposer 不 notifyCommands → 断言 4 的第二条上报红。
 * 5. provide/get 删 notifyServices → 断言 5 的 provided/consumed 红。
 * 6. 删 window.__dshRunCommand → 断言 6 红（ReferenceError）。
 */
