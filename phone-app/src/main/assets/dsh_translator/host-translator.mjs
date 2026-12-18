#!/usr/bin/env node
/*
 * P2 宿主翻译器 spike —— 最小 Cordis 内核 + ctx 服务翻译器（2026-12-16）。
 *
 * ## 这个文件要回答什么
 * 「DSH 的宿主半插件（lib/index.js，Node/Cordis 模块）在 Lab 里能不能用一小层翻译器跑起来，
 * 以及要写多少 shim 代码 / 隔离要改多少。」
 *
 * ## 它翻译了什么（只有这几个面，其余明确记 missing 不假装）
 *   - 内核原语：apply(ctx, config)、Config（schemastery）默认值、inject 依赖门、
 *     ctx.effect / ctx.on / ctx.inject / ctx.get / ctx.provide / ctx.logger
 *   - ctx.tools：register / guard / restrict / schemas / get
 *   - ctx.systemPrompt：section / context / variable / tools（同名 section 后注册者遮蔽前者）
 *   - ctx.attachments：占位（调用即抛「spike 未翻译」，防止悄悄成功）
 *   - 注入门：inject 里出现未翻译的服务 → 该行**不 apply**，状态记 skipped-missing-inject
 *
 * ## 它不翻译什么
 *   - ctx.storage（真实契约是「后端注册表 + 数据表单」，不是简单 KV；本 spike 不伪造）
 *   - ctx.settings / ctx.webServer / ctx.agents / ctx.agentPresets / ctx.credentials …
 *
 * ## 进程形态（给 proot 里跑准备的，和 DshPetHostRuntime 同款）
 *   node host-translator.mjs --workdir <工作副本> --port <回环端口> --token <一次性令牌> [--dsh-home <dir>]
 *   HTTP（只绑 127.0.0.1，除 /health 外都要 x-dsh-host-token 头）：
 *     GET  /health            → { ok: true, pid }
 *     GET  /state             → 插件台账 / 注册的工具 / 提示词段 / 日志
 *     POST /tools/call        → { name, args } 执行一个已注册工具（先过 guard / restrict）
 *     POST /prompt            → 组装好的提示词文本
 *     POST /dispose           → 逆序清理（disposer）
 *
 * 本文件随 APK 分发（`assets/dsh_translator/`），由 DshHostTranslatorRuntime 拷进 proot 的
 * 工作副本后启动；宿主机上可单跑：node phone-app/src/main/assets/dsh_translator/host-translator.mjs --help
 * 测量/冒烟夹具：node scripts/dsh_host_spike/run_spike.mjs
 */
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL, fileURLToPath } from "node:url";
import { parseYaml } from "./mini-yaml.mjs";
import { writeModuleShells } from "./module-shells.mjs";

const LOG_LIMIT = 300;
const TRANSLATED_SERVICES = ["tools", "systemPrompt", "attachments"];

function pickExportEntry(pkg) {
  const exp = pkg.exports;
  const pick = (node) => {
    if (typeof node === "string") return node;
    if (node && typeof node === "object") {
      for (const key of ["default", "import", "node", "require", "browser"]) {
        if (node[key] !== undefined) {
          const got = pick(node[key]);
          if (got) return got;
        }
      }
    }
    return null;
  };
  const dot = exp && exp["."] !== undefined ? exp["."] : exp;
  const fromExports = pick(dot);
  if (fromExports) return fromExports;
  if (typeof pkg.main === "string" && pkg.main) return pkg.main;
  return "index.js";
}

/** 读 bundle patch（package.json 的 dsh.bundle.patch）里的 insert 行 */
function readBundleRows(workDir, pkg) {
  const rel = pkg && pkg.dsh && pkg.dsh.bundle && pkg.dsh.bundle.patch;
  if (!rel) return { rows: [], patchFile: null };
  const patchFile = path.join(workDir, String(rel));
  if (!fs.existsSync(patchFile)) return { rows: [], patchFile: null };
  const doc = parseYaml(fs.readFileSync(patchFile, "utf8"));
  const rows = [];
  const pushRow = (row) => {
    if (typeof row === "string") {
      rows.push({ id: row, name: row, config: undefined });
      return;
    }
    if (!row || typeof row !== "object") return;
    rows.push({
      id: row.id || row.name || "(unnamed)",
      name: row.name || pkg.name,
      config: row.config !== undefined ? row.config : undefined,
    });
  };
  const ops = Array.isArray(doc) ? doc : doc ? [doc] : [];
  for (const op of ops) {
    if (!op || typeof op !== "object") continue;
    if (Array.isArray(op.insert)) op.insert.forEach(pushRow);
  }
  return { rows, patchFile };
}

export function createHost(options = {}) {
  const workDir = path.resolve(options.workDir || process.cwd());
  const dshHome = options.dshHome ? path.resolve(options.dshHome) : path.join(workDir, ".dsh-home");
  const seedTools = Array.isArray(options.seedTools) ? options.seedTools : [];
  const extraSections = Array.isArray(options.extraSections) ? options.extraSections : [];
  const rowsOverride = Array.isArray(options.rowsOverride) ? options.rowsOverride : null;
  const logLimit = options.logLimit || LOG_LIMIT;

  const state = {
    workDir,
    dshHome,
    pkg: null,
    patchFile: null,
    rows: [],
    tools: new Map(), // name -> { def, plugin }
    toolDefs: new Map(), // every def ever registered this session (for disposer reporting)
    guards: [], // { fn, plugin }
    restrictions: [], // { filter, plugin, active }
    sections: [], // { name, order, text, complete, plugin, seq }
    contexts: [],
    variables: new Map(), // name -> { provider, plugin }
    schemaProviders: [],
    eventListeners: new Map(), // event -> [fn]
    logs: [],
    provided: new Map(), // services provided by plugins via ctx.provide
    servicesUsed: {}, // key -> count
    seq: 0,
    callSeq: 0,
    booted: false,
  };

  function log(level, plugin, message) {
    const rec = { at: new Date().toISOString(), level, plugin: plugin || "host", message: String(message) };
    state.logs.push(rec);
    if (state.logs.length > logLimit) state.logs.shift();
    const line = `[host-translator][${level}]${plugin ? "[" + plugin + "]" : ""} ${rec.message}`;
    if (level === "error") console.error(line);
    else if (level === "warn") console.error(line);
    else if (options.verbose) console.log(line);
  }

  function noteService(key) {
    state.servicesUsed[key] = (state.servicesUsed[key] || 0) + 1;
  }

  // ── 服务实现（tools / systemPrompt / attachments）──────────────────────

  function visibleTools() {
    let visible = [...state.tools.values()];
    for (const r of state.restrictions) {
      if (!r.active) continue;
      // 契约：allow 缺省或为空数组 = 不设白名单（只有显式给出非空 allow 才收窄）
      const allow = r.filter && Array.isArray(r.filter.allow) && r.filter.allow.length > 0 ? r.filter.allow : null;
      const deny = r.filter && Array.isArray(r.filter.deny) ? r.filter.deny : [];
      if (allow) visible = visible.filter((t) => allow.includes(t.def.name));
      if (deny.length) visible = visible.filter((t) => !deny.includes(t.def.name));
    }
    return visible;
  }

  function makeToolsService(entry) {
    const plugin = entry.pluginName || entry.name;
    return {
      register(def) {
        if (!def || typeof def.name !== "string" || typeof def.execute !== "function") {
          throw new Error("tools.register: a ToolDefinition with name and execute is required");
        }
        if (state.tools.has(def.name)) {
          throw new Error(`tools.register: tool '${def.name}' is already registered`);
        }
        state.tools.set(def.name, { def, plugin });
        noteService("tools.register");
        log("info", plugin, `tools.register(${def.name}) params=${Object.keys(def.parameters?.properties || {}).length}`);
        return () => {
          const cur = state.tools.get(def.name);
          if (cur && cur.def === def) state.tools.delete(def.name);
        };
      },
      guard(fn) {
        if (typeof fn !== "function") throw new Error("tools.guard: a synchronous guard function is required");
        const rec = { fn, plugin, active: true };
        state.guards.push(rec);
        noteService("tools.guard");
        log("info", plugin, "tools.guard(...)");
        return () => { rec.active = false; };
      },
      restrict(filter) {
        const deny = filter && Array.isArray(filter.deny) ? filter.deny : [];
        const allow = filter && Array.isArray(filter.allow) ? filter.allow : [];
        if (deny.length === 0 && allow.length === 0) throw new Error("tools.restrict: empty filter");
        for (const n of [...deny, ...allow]) {
          if (!state.tools.has(n)) throw new Error(`tools.restrict: unknown tool '${n}'`);
        }
        const stored = { deny: deny.slice() };
        if (allow.length > 0) stored.allow = allow.slice();
        const rec = { filter: stored, plugin, active: true };
        state.restrictions.push(rec);
        noteService("tools.restrict");
        log("info", plugin, `tools.restrict(${JSON.stringify(rec.filter)})`);
        return () => { rec.active = false; };
      },
      schemas() {
        return visibleTools().map((t) => ({
          name: t.def.name,
          description: t.def.description || "",
          parameters: t.def.parameters || { type: "object", properties: {} },
        }));
      },
      get(name) {
        return visibleTools().find((t) => t.def.name === name)?.def;
      },
    };
  }

  function makeSystemPromptService(entry) {
    const plugin = entry.pluginName || entry.name;
    return {
      section(section) {
        if (!section || typeof section.name !== "string" || !section.name) {
          throw new Error("systemPrompt.section: name is required");
        }
        if (typeof section.order !== "number" || !Number.isFinite(section.order)) {
          throw new Error("systemPrompt.section: order must be a finite number");
        }
        // 同一层重复注册 throw；不同层（不同插件）同名 = 后注册者遮蔽前者（Cordis scoped shadow）
        const dup = state.sections.find((s) => s.name === section.name && s.plugin === plugin);
        if (dup) throw new Error(`systemPrompt.section: duplicate section '${section.name}'`);
        const rec = {
          name: section.name,
          order: section.order,
          text: section.text,
          complete: section.complete === true,
          plugin,
          seq: ++state.seq,
        };
        state.sections.push(rec);
        noteService("systemPrompt.section");
        log("info", plugin, `systemPrompt.section(${section.name}, order=${section.order})`);
        return () => {
          const i = state.sections.indexOf(rec);
          if (i >= 0) state.sections.splice(i, 1);
        };
      },
      context(ctxObj) {
        if (!ctxObj || typeof ctxObj.name !== "string" || !ctxObj.name) {
          throw new Error("systemPrompt.context: name is required");
        }
        if (typeof ctxObj.order !== "number" || !Number.isFinite(ctxObj.order)) {
          throw new Error("systemPrompt.context: order must be a finite number");
        }
        const rec = { name: ctxObj.name, order: ctxObj.order, text: ctxObj.text, plugin, seq: ++state.seq };
        state.contexts.push(rec);
        noteService("systemPrompt.context");
        return () => {
          const i = state.contexts.indexOf(rec);
          if (i >= 0) state.contexts.splice(i, 1);
        };
      },
      variable(name, provider) {
        if (typeof name !== "string" || !/^[a-z][a-z0-9_]*$/.test(name)) {
          throw new Error(`systemPrompt.variable: invalid name '${String(name)}'`);
        }
        if (typeof provider !== "function") throw new Error("systemPrompt.variable: provider must be a function");
        if (state.variables.has(name)) throw new Error(`systemPrompt.variable: duplicate variable '${name}'`);
        state.variables.set(name, { provider, plugin });
        noteService("systemPrompt.variable");
        return () => {
          const cur = state.variables.get(name);
          if (cur && cur.plugin === plugin) state.variables.delete(name);
        };
      },
      tools(provider) {
        if (typeof provider !== "function") throw new Error("systemPrompt.tools: provider must be a function");
        const rec = { provider, plugin };
        state.schemaProviders.push(rec);
        noteService("systemPrompt.tools");
        return () => {
          const i = state.schemaProviders.indexOf(rec);
          if (i >= 0) state.schemaProviders.splice(i, 1);
        };
      },
    };
  }

  function makeAttachmentsService(entry) {
    const plugin = entry.pluginName || entry.name;
    const deny = (method) => async () => {
      noteService("attachments." + method);
      throw new Error(`[host-translator] attachments.${method} is not translated in this spike`);
    };
    return {
      saveImage: deny("saveImage"),
      saveFile: deny("saveFile"),
      saveText: deny("saveText"),
      get: deny("get"),
    };
  }

  // ── 内核原语 ──────────────────────────────────────────────────────────

  function hasService(name, extra) {
    if (TRANSLATED_SERVICES.includes(name)) return true;
    if (extra && extra.provided && extra.provided.has(name)) return true;
    if (state.provided.has(name)) return true;
    return false;
  }

  function serviceOf(name, ctx, entry) {
    if (name === "tools") return ctx.tools;
    if (name === "systemPrompt") return ctx.systemPrompt;
    if (name === "attachments") return ctx.attachments;
    return state.provided.get(name);
  }

  function makeCtx(entry) {
    const disposers = [];
    const registerDisposer = (fn) => {
      if (typeof fn === "function") disposers.push(fn);
      return () => {
        const i = disposers.indexOf(fn);
        if (i >= 0) disposers.splice(i, 1);
      };
    };
    const provided = new Map();

    const ctx = {
      get root() { return ctx; },
      get logger() { return logger; },
      tools: makeToolsService(entry),
      systemPrompt: makeSystemPromptService(entry),
      attachments: makeAttachmentsService(entry),
      get(name) {
        const svc = serviceOf(name, ctx, entry);
        if (svc !== undefined) noteService(name);
        return svc;
      },
      provide(name, value) {
        if (typeof name !== "string" || !name) throw new Error("ctx.provide: name is required");
        provided.set(name, value);
        state.provided.set(name, value);
        return () => { state.provided.delete(name); };
      },
      set(name, value) { return ctx.provide(name, value); },
      effect(fn, label) {
        try {
          const undo = fn();
          if (typeof undo === "function") {
            const wrapped = () => { try { undo(); } catch (e) { log("warn", entry.name, `effect dispose failed (${label || ""}): ${e?.message || e}`); } };
            disposers.push(wrapped);
            return wrapped;
          }
        } catch (e) {
          log("warn", entry.name, `effect failed (${label || ""}): ${e?.message || e}`);
        }
        return () => {};
      },
      on(event, listener) {
        if (typeof event !== "string" || typeof listener !== "function") {
          throw new Error("ctx.on: event name and listener are required");
        }
        const bucket = state.eventListeners.get(event) || [];
        bucket.push(listener);
        state.eventListeners.set(event, bucket);
        noteService("ctx.on");
        return () => {
          const i = bucket.indexOf(listener);
          if (i >= 0) bucket.splice(i, 1);
        };
      },
      emit(event, ...args) {
        const bucket = state.eventListeners.get(event) || [];
        for (const fn of [...bucket]) {
          try { fn(...args); } catch (e) { log("warn", entry.name, `event ${event} listener failed: ${e?.message || e}`); }
        }
      },
      inject(deps, callback) {
        const list = Array.isArray(deps) ? deps : deps && typeof deps === "object" ? Object.keys(deps) : [deps];
        const missing = list.filter((d) => !hasService(d, { provided }));
        if (missing.length > 0) {
          entry.missingInject.push(...missing);
          log("info", entry.name, `ctx.inject([${list.join(", ")}]) skipped: missing ${missing.join(", ")}`);
          return;
        }
        try {
          const undo = callback(ctx);
          if (typeof undo === "function") disposers.push(undo);
        } catch (e) {
          log("warn", entry.name, `ctx.inject callback failed: ${e?.message || e}`);
        }
      },
      dispose() {
        disposeDisposers(entry, disposers);
      },
    };

    const logger = {
      info: (...a) => log("info", entry.name, a.join(" ")),
      warn: (...a) => log("warn", entry.name, a.join(" ")),
      error: (...a) => log("error", entry.name, a.join(" ")),
      debug: (...a) => log("debug", entry.name, a.join(" ")),
    };

    entry.disposers = disposers;
    return ctx;
  }

  function disposeDisposers(entry, disposers) {
    while (disposers.length > 0) {
      const fn = disposers.pop();
      try { fn(); } catch (e) { log("warn", entry.name, `disposer failed: ${e?.message || e}`); }
    }
  }

  // ── 启动：读行 → 解析模块 → 应用 ────────────────────────────────────

  async function resolveModule(workDirPath, pkg, rowName) {
    if (typeof rowName === "string" && (rowName.startsWith("/") || rowName.startsWith("."))) {
      const p = path.resolve(workDirPath, rowName);
      return { url: pathToFileURL(p).href, dir: path.dirname(p), pkg: null };
    }
    if (pkg && rowName === pkg.name) {
      const entry = path.join(workDirPath, pickExportEntry(pkg));
      return { url: pathToFileURL(entry).href, dir: path.dirname(entry), pkg };
    }
    const dir = path.join(workDirPath, "node_modules", rowName);
    const pj = path.join(dir, "package.json");
    if (!fs.existsSync(pj)) throw new Error(`cannot resolve plugin module '${rowName}' (no ${path.relative(workDirPath, pj)})`);
    const sub = JSON.parse(fs.readFileSync(pj, "utf8"));
    const entry = path.join(dir, pickExportEntry(sub));
    return { url: pathToFileURL(entry).href, dir, pkg: sub };
  }

  function resolveConfig(mod, pluginExport, raw) {
    const schema = mod.Config !== undefined ? mod.Config : pluginExport && pluginExport.Config;
    if (schema === undefined) return raw === undefined ? {} : raw;
    if (typeof schema === "function") {
      try {
        const out = schema(raw === undefined ? {} : raw);
        return out === undefined ? {} : out;
      } catch (e) {
        log("warn", "host", `Config schema resolution failed: ${e?.message || e}`);
        return raw === undefined ? {} : raw;
      }
    }
    return raw === undefined ? {} : raw;
  }

  async function applyRow(row, pkg) {
    const entry = {
      id: row.id,
      name: row.name,
      status: "pending",
      error: null,
      pluginName: null,
      file: null,
      inject: [],
      missingInject: [],
      disposers: [],
      config: null,
    };
    state.rows.push(entry);
    let resolved;
    try {
      resolved = await resolveModule(workDir, pkg, row.name);
    } catch (e) {
      entry.status = "failed";
      entry.error = `resolve: ${e?.message || e}`;
      log("error", row.name, entry.error);
      return entry;
    }
    entry.file = resolved.url;
    let mod;
    try {
      mod = await import(resolved.url);
    } catch (e) {
      entry.status = "failed";
      entry.error = `import: ${e?.message || e}`;
      log("error", row.name, entry.error);
      return entry;
    }
    const pluginExport = mod && mod.default && (typeof mod.default === "object" || typeof mod.default === "function") ? mod.default : mod;
    const apply = typeof pluginExport === "function" ? pluginExport : pluginExport && pluginExport.apply;
    const isFn = typeof apply === "function";
    if (!isFn) {
      entry.status = "failed";
      entry.error = "module has no apply() export";
      log("error", row.name, entry.error);
      return entry;
    }
    entry.pluginName = (mod.name || (pluginExport && pluginExport.name) || row.id || row.name);
    const injectRaw = (mod && mod.inject !== undefined ? mod.inject : pluginExport && pluginExport.inject) || [];
    const inject = Array.isArray(injectRaw)
      ? injectRaw.slice()
      : injectRaw && typeof injectRaw === "object"
        ? [...(injectRaw.required || []), ...(injectRaw.optional || [])]
        : [];
    entry.inject = inject;
    const missing = inject.filter((d) => !hasService(d));
    if (missing.length > 0) {
      entry.missingInject = missing.slice();
      entry.status = "skipped-missing-inject";
      log("warn", entry.pluginName, `skipped: inject requires untranslated service(s) ${missing.join(", ")}`);
      return entry;
    }
    const cfg = resolveConfig(mod, pluginExport, row.config);
    entry.config = cfg;
    const ctx = makeCtx(entry);
    try {
      const ret = isFn ? apply(ctx, cfg) : null;
      if (ret && typeof ret.then === "function") await ret;
      entry.status = "applied";
      log("info", entry.pluginName, "apply(ctx, config) returned");
    } catch (e) {
      entry.status = "failed";
      entry.error = `apply: ${e?.stack || e?.message || e}`;
      log("error", entry.pluginName, `apply threw: ${e?.message || e}`);
    }
    return entry;
  }

  async function boot() {
    if (state.booted) return state;
    writeModuleShells(workDir, fs, path);
    const pkgFile = path.join(workDir, "package.json");
    state.pkg = fs.existsSync(pkgFile) ? JSON.parse(fs.readFileSync(pkgFile, "utf8")) : null;
    // 预置工具（模拟「先加载的其它插件」已注册的工具，供 restrict 校验用）
    for (const t of seedTools) {
      const def = {
        name: t.name,
        description: t.description || `seed tool ${t.name}`,
        parameters: t.parameters || { type: "object", properties: {} },
        output: { schema: { type: "json" }, render: () => [] },
        execute: t.execute || (async () => ({ ok: true, tool: t.name })),
      };
      state.tools.set(def.name, { def, plugin: "(seed)" });
    }
    for (const s of extraSections) {
      state.sections.push({ name: s.name, order: s.order || 0, text: s.text || "", complete: false, plugin: "(seed)", seq: ++state.seq });
    }
    let rows = rowsOverride;
    if (!rows) rows = readBundleRows(workDir, state.pkg).rows;
    for (const row of rows) {
      await applyRow({
        id: row.id || row.name || "(unnamed)",
        name: row.name || (state.pkg && state.pkg.name) || "(unnamed)",
        config: row.config,
      }, state.pkg);
    }
    state.booted = true;
    return state;
  }

  // ── 执行工具 ──────────────────────────────────────────────────────────

  async function callTool(name, args) {
    const hit = visibleTools().find((t) => t.def.name === name);
    if (!hit) {
      return { ok: false, code: "UNKNOWN_TOOL", error: `unknown tool '${name}' (hidden, restricted, or never registered)` };
    }
    const callId = `spike-${++state.callSeq}`;
    const exec = { name, args: args === undefined ? {} : args, callId };
    if (typeof AbortController === "function") {
      const controller = new AbortController();
      if (hit.def.timeoutMs && hit.def.timeoutMs > 0) {
        const timer = setTimeout(() => controller.abort(), hit.def.timeoutMs);
        if (typeof timer.unref === "function") timer.unref();
      }
      exec.signal = controller.signal;
    }
    for (const g of state.guards) {
      if (!g.active) continue;
      let reason;
      try {
        reason = g.fn(exec);
      } catch (e) {
        log("warn", g.plugin, `guard threw: ${e?.message || e}`);
        continue;
      }
      if (typeof reason === "string" && reason) {
        noteService("tools.guardDenied");
        log("info", hit.plugin, `guard denied tool '${name}': ${reason}`);
        return { ok: false, code: "GUARD_DENIED", error: reason };
      }
    }
    try {
      const value = await hit.def.execute(exec.args, exec);
      noteService("tools.execute");
      return { ok: true, value };
    } catch (e) {
      noteService("tools.executeError");
      log("warn", hit.plugin, `tool '${name}' threw: ${e?.message || e}`);
      return { ok: false, code: e?.code || e?.name || "EXEC_ERROR", error: String(e?.message || e), violations: e?.violations };
    }
  }

  // ── 提示词组装 ────────────────────────────────────────────────────────

  function assemblePrompt() {
    // 同名 section：后注册者遮蔽（cordis scoped shadow 的简化）
    const byName = new Map();
    for (const s of state.sections) {
      const prev = byName.get(s.name);
      if (!prev || s.seq > prev.seq) byName.set(s.name, s);
    }
    const chosen = [...byName.values()].sort((a, b) => a.order - b.order || a.seq - b.seq);
    const resolved = chosen.map((s) => {
      let text = s.text;
      if (typeof text === "function") {
        try { text = text({}); } catch (e) { text = ""; log("warn", s.plugin, `section '${s.name}' text provider threw: ${e?.message || e}`); }
      }
      return { name: s.name, order: s.order, plugin: s.plugin, text: typeof text === "string" ? text : String(text ?? "") };
    });
    return { sections: resolved, text: resolved.map((s) => s.text).filter(Boolean).join("\n\n") };
  }

  function snapshot() {
    const prompt = assemblePrompt();
    return {
      ok: true,
      workDir,
      dshHome,
      plugin: state.pkg ? { name: state.pkg.name, version: state.pkg.version } : null,
      rows: state.rows.map((r) => ({
        id: r.id,
        name: r.name,
        pluginName: r.pluginName,
        status: r.status,
        error: r.error,
        inject: r.inject,
        missingInject: [...new Set(r.missingInject)],
        tools: [...state.tools.values()].filter((t) => t.plugin === r.pluginName).map((t) => t.def.name),
        sections: state.sections.filter((s) => s.plugin === r.pluginName).map((s) => s.name),
      })),
      tools: visibleTools().map((t) => ({
        name: t.def.name,
        description: t.def.description || "",
        parameters: t.def.parameters || { type: "object", properties: {} },
        plugin: t.plugin,
      })),
      sections: prompt.sections,
      promptText: prompt.text,
      servicesUsed: { ...state.servicesUsed },
      logs: state.logs.slice(-40),
    };
  }

  function disposeAll() {
    for (let i = state.rows.length - 1; i >= 0; i--) {
      const e = state.rows[i];
      if (e && e.disposers) disposeDisposers(e, e.disposers);
    }
    for (const t of [...state.tools.values()]) {
      if (t.plugin !== "(seed)") state.tools.delete(t.def.name);
    }
    state.guards = [];
    state.restrictions = [];
    state.sections = state.sections.filter((s) => s.plugin === "(seed)");
    state.contexts = [];
    state.variables.clear();
    state.schemaProviders = [];
    state.eventListeners.clear();
    state.provided.clear();
    log("info", "host", "disposed");
  }

  return { state, boot, callTool, assemblePrompt, snapshot, disposeAll, log };
}

// ── HTTP（只绑 127.0.0.1；所有非 /health 端点要 token）──────────────────

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, { "content-type": "application/json; charset=utf-8", "content-length": Buffer.byteLength(body) });
  res.end(body);
}

function readBody(req, limit = 2 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (c) => {
      size += c.length;
      if (size > limit) { reject(new Error("request body too large")); req.destroy(); return; }
      chunks.push(c);
    });
    req.on("end", () => {
      const text = Buffer.concat(chunks).toString("utf8");
      if (!text) return resolve({});
      try { resolve(JSON.parse(text)); } catch (e) { reject(new Error("invalid JSON body: " + e.message)); }
    });
    req.on("error", reject);
  });
}

/** 起回环 HTTP 服务。返回实际端口（port=0 时由系统分配） */
export function serveHost(host, options = {}) {
  const token = options.token || "";
  const server = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url, "http://127.0.0.1");
      if (req.method === "GET" && url.pathname === "/health") {
        return sendJson(res, 200, { ok: true, pid: process.pid });
      }
      const presented = req.headers["x-dsh-host-token"] || url.searchParams.get("token") || "";
      if (!token || presented !== token) {
        return sendJson(res, 401, { ok: false, error: "unauthorized" });
      }
      if (req.method === "GET" && url.pathname === "/state") {
        return sendJson(res, 200, host.snapshot());
      }
      if (req.method === "POST" && url.pathname === "/tools/call") {
        const body = await readBody(req);
        if (!body || typeof body.name !== "string") return sendJson(res, 400, { ok: false, error: "name is required" });
        const result = await host.callTool(body.name, body.args);
        return sendJson(res, 200, result);
      }
      if (req.method === "POST" && url.pathname === "/prompt") {
        return sendJson(res, 200, host.assemblePrompt());
      }
      if (req.method === "POST" && url.pathname === "/dispose") {
        host.disposeAll();
        return sendJson(res, 200, { ok: true });
      }
      return sendJson(res, 404, { ok: false, error: "not found" });
    } catch (e) {
      return sendJson(res, 400, { ok: false, error: String(e?.message || e) });
    }
  });
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(options.port || 0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({
        server,
        port: typeof addr === "object" && addr ? addr.port : options.port,
        close: () => new Promise((r) => server.close(() => r())),
      });
    });
  });
}

// ── CLI ────────────────────────────────────────────────────────────────

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith("--")) continue;
    const key = a.slice(2);
    const next = argv[i + 1];
    if (key === "help") { out.help = true; continue; }
    if (next === undefined || next.startsWith("--")) { out[key] = true; continue; }
    out[key] = next;
    i++;
  }
  return out;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    console.log([
      "Lab P2 host-translator spike",
      "usage: node host-translator.mjs --workdir <dir> --port <port> --token <token> [--dsh-home <dir>] [--verbose]",
      "       --rows <json>    override bundle rows (config for plugins whose own patch is [])",
      "Endpoints (127.0.0.1, token via x-dsh-host-token):",
      "  GET  /health   GET  /state   POST /tools/call {name,args}   POST /prompt   POST /dispose",
    ].join("\n"));
    return;
  }
  if (!args.workdir) {
    console.error("[host-translator] --workdir is required");
    process.exit(2);
  }
  let rowsOverride = null;
  if (typeof args.rows === "string") {
    rowsOverride = fs.existsSync(args.rows) ? JSON.parse(fs.readFileSync(args.rows, "utf8")) : JSON.parse(args.rows);
  }
  const host = createHost({
    workDir: args.workdir,
    dshHome: args["dsh-home"],
    rowsOverride,
    verbose: !!args.verbose,
  });
  await host.boot();
  const port = Number(args.port || 0);
  const served = await serveHost(host, { port, token: String(args.token || "") });
  console.log(`[host-translator] listening on 127.0.0.1:${served.port} pid=${process.pid}`);
  for (const row of host.state.rows) {
    console.log(`[host-translator] row ${row.id} (${row.name}) → ${row.status}${row.error ? " :: " + String(row.error).split("\n")[0] : ""}`);
  }
  const shutdown = async () => {
    try { host.disposeAll(); } catch {}
    await served.close();
    process.exit(0);
  };
  process.on("SIGTERM", shutdown);
  process.on("SIGINT", shutdown);
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isMain) {
  main().catch((e) => {
    console.error("[host-translator] fatal:", e?.stack || e);
    process.exit(1);
  });
}
