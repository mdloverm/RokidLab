/*
 * P2 宿主翻译器 spike —— 拿两个真实宿主半插件实测（2026-12-16）。
 *
 * 目标不是「功能正确」，是量三件事：
 *   1. 一个真实宿主插件跑起来，翻译器要写多少 shim 代码（文件行数）；
 *   2. 插件到底用了哪些 ctx 面 / 哪些面翻不了（missing 台账）；
 *   3. 执行路径是否真通（工具注册、参数校验、guard 拒绝、提示词段遮蔽）。
 *
 * 被测插件（npm 公开包，落 `.workbuddy/tmp/p2/`，不进仓库）：
 *   - dsh-tool-deny@0.1.2       —— 81 行；只用 ctx.tools.guard/restrict + systemPrompt.section
 *   - dsh-tool-image-gen@0.1.0  —— 353 行；import @deepseek-ai/dsh-tools 的 defineTool + schemastery，
 *                                  用 ctx.tools.register 注册两个工具
 *
 * 运行：node scripts/dsh_host_spike/run_spike.mjs
 * 被测代码：phone-app/src/main/assets/dsh_translator/*.mjs（随 APK 分发的那份）
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
// ⚠️ 翻译器本体已挪到 `phone-app/src/main/assets/dsh_translator/`（随 APK 分发的那份
// 就是唯一事实源）。本脚本是它的宿主机测量/冒烟夹具，不再自带副本——测的就是要发出去的东西。
import { createHost, serveHost } from "../../phone-app/src/main/assets/dsh_translator/host-translator.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, "..", "..");
const translatorDir = path.join(repo, "phone-app", "src", "main", "assets", "dsh_translator");
const p2 = path.join(repo, ".workbuddy", "tmp", "p2");
const workRoot = path.join(p2, "work");

const DENY_DIR = path.join(p2, "scan-dsh-tool-deny", "package");
const IMGGEN_DIR = path.join(p2, "scan-dsh-tool-image-gen", "package");

function countLines(file) {
  try {
    return fs.readFileSync(file, "utf8").split(/\r?\n/).length;
  } catch {
    return 0;
  }
}

function dirLines(dir) {
  let total = 0;
  const files = [];
  const walk = (d) => {
    for (const ent of fs.readdirSync(d, { withFileTypes: true })) {
      const p = path.join(d, ent.name);
      if (ent.isDirectory()) walk(p);
      else if (/\.(js|mjs|cjs)$/.test(ent.name)) {
        const n = countLines(p);
        total += n;
        files.push({ file: path.relative(dir, p), lines: n });
      }
    }
  };
  walk(dir);
  return { total, files };
}

function prepareWork(id, srcDir) {
  const workDir = path.join(workRoot, id);
  fs.rmSync(workDir, { recursive: true, force: true });
  fs.mkdirSync(workDir, { recursive: true });
  fs.cpSync(srcDir, workDir, { recursive: true });
  fs.mkdirSync(path.join(workDir, ".dsh-home"), { recursive: true });
  return workDir;
}

let failures = 0;
function check(name, cond, detail) {
  if (cond) {
    console.log(`  ok   ${name}`);
  } else {
    failures++;
    console.log(`  FAIL ${name}${detail ? " — " + detail : ""}`);
  }
}

const results = [];

// ── A. dsh-tool-deny ────────────────────────────────────────────────────
if (fs.existsSync(DENY_DIR)) {
  console.log("\n== dsh-tool-deny@0.1.2（ctx.tools.guard/restrict + systemPrompt.section）");
  const workDir = prepareWork("tool-deny", DENY_DIR);
  const host = createHost({
    workDir,
    dshHome: path.join(workDir, ".dsh-home"),
    seedTools: [
      { name: "bash", description: "seed bash" },
      { name: "web_search", description: "seed web search" },
      { name: "read_file", description: "seed read file" },
    ],
    extraSections: [{ name: "tools", order: 100, text: "TOOLS: bash, web_search, read_file" }],
    rowsOverride: [{
      id: "tool-deny",
      name: "dsh-tool-deny",
      config: { deny: ["bash"], hide: ["web_search"], hideSections: ["tools"] },
    }],
  });
  await host.boot();
  const snap = host.snapshot();
  const row = snap.rows[0];
  check("row applied", row && row.status === "applied", JSON.stringify(row));
  check("tools visible = bash/read_file（web_search 被 restrict 隐藏）",
    JSON.stringify(snap.tools.map((t) => t.name).sort()) === JSON.stringify(["bash", "read_file"]),
    JSON.stringify(snap.tools.map((t) => t.name)));
  const denied = await host.callTool("bash", { cmd: "ls" });
  check("guard 拒绝 bash（GUARD_DENIED + 原因）",
    denied.ok === false && denied.code === "GUARD_DENIED" && /not available to this agent/.test(denied.error),
    JSON.stringify(denied));
  const allowed = await host.callTool("read_file", { path: "x" });
  check("未拒绝的工具照常执行", allowed.ok === true, JSON.stringify(allowed));
  check("systemPrompt.section 遮蔽 tools 段（新段 text='' → 组装为空）",
    snap.promptText === "", JSON.stringify(snap.promptText));
  results.push({
    plugin: "dsh-tool-deny@0.1.2",
    pluginLines: dirLines(DENY_DIR).total,
    pluginFiles: dirLines(DENY_DIR).files,
    servicesUsed: snap.servicesUsed,
    tools: snap.tools.map((t) => t.name),
    rows: snap.rows.map((r) => ({ status: r.status, inject: r.inject, tools: r.tools, sections: r.sections })),
  });
  host.disposeAll();
}

// ── B. dsh-tool-image-gen ───────────────────────────────────────────────
if (fs.existsSync(IMGGEN_DIR)) {
  console.log("\n== dsh-tool-image-gen@0.1.0（@deepseek-ai/dsh-tools defineTool + schemastery + ctx.tools.register）");
  const workDir = prepareWork("tool-image-gen", IMGGEN_DIR);
  const host = createHost({ workDir, dshHome: path.join(workDir, ".dsh-home") });
  await host.boot();
  const snap = host.snapshot();
  const row = snap.rows[0];
  check("row applied（bundle patch 的行 + config 读入）", row && row.status === "applied", JSON.stringify(row));
  check("注册 2 个工具 image_gen / image_upload",
    JSON.stringify(snap.tools.map((t) => t.name).sort()) === JSON.stringify(["image_gen", "image_upload"]),
    JSON.stringify(snap.tools.map((t) => t.name)));
  const gen = snap.tools.find((t) => t.name === "image_gen");
  const props = gen ? Object.keys(gen.parameters.properties || {}) : [];
  check("image_gen 参数 schema 编译出 5 个属性 + required=[prompt]",
    props.length === 5 && JSON.stringify(gen.parameters.required) === JSON.stringify(["prompt"]),
    JSON.stringify({ props, required: gen && gen.parameters.required }));
  const invalid = await host.callTool("image_gen", {});
  check("defineTool 参数校验生效（缺 prompt → INVALID_ARGS）",
    invalid.ok === false && invalid.code === "INVALID_ARGS" && /prompt/.test(invalid.error),
    JSON.stringify(invalid));
  const noKey = await host.callTool("image_gen", { prompt: "a cat" });
  check("execute 真的走到插件代码（无 API key → 插件自己的报错）",
    noKey.ok === false && /API key not found/.test(noKey.error),
    JSON.stringify(noKey));
  const invalidUpload = await host.callTool("image_upload", {});
  check("image_upload 参数校验生效（缺 filePath → INVALID_ARGS）",
    invalidUpload.ok === false && invalidUpload.code === "INVALID_ARGS" && /filePath/.test(invalidUpload.error),
    JSON.stringify(invalidUpload));
  results.push({
    plugin: "dsh-tool-image-gen@0.1.0",
    pluginLines: dirLines(IMGGEN_DIR).total,
    pluginFiles: dirLines(IMGGEN_DIR).files,
    servicesUsed: snap.servicesUsed,
    tools: snap.tools.map((t) => t.name),
    toolParamCounts: Object.fromEntries(snap.tools.map((t) => [t.name, Object.keys(t.parameters.properties || {}).length])),
    rows: snap.rows.map((r) => ({ status: r.status, inject: r.inject, tools: r.tools, sections: r.sections })),
  });
  host.disposeAll();
}

// ── C. 回环 HTTP 常驻形态（proot 里就是靠这个被 Kotlin 调用）────────────
if (fs.existsSync(IMGGEN_DIR) && typeof fetch === "function") {
  console.log("\n== HTTP 常驻形态（serveHost：127.0.0.1 + token 门）");
  const workDir = prepareWork("tool-image-gen-http", IMGGEN_DIR);
  const host = createHost({ workDir, dshHome: path.join(workDir, ".dsh-home") });
  await host.boot();
  const token = "spike-token-123";
  const srv = await serveHost(host, { token, port: 0 });
  const base = `http://127.0.0.1:${srv.port}`;
  const api = (p, init = {}) => fetch(base + p, {
    ...init,
    headers: { "content-type": "application/json", "x-dsh-host-token": token, ...(init.headers || {}) },
  });
  try {
    const health = await fetch(`${base}/health`);
    const healthJson = await health.json().catch(() => ({}));
    check("GET /health 免鉴权 → 200 {ok,pid}",
      health.status === 200 && healthJson.ok === true && typeof healthJson.pid === "number",
      JSON.stringify({ status: health.status, body: healthJson }));

    const noTok = await fetch(`${base}/state`);
    check("无 token 访问 /state → 401", noTok.status === 401, String(noTok.status));

    const stateRes = await api("/state");
    const stateJson = await stateRes.json().catch(() => ({}));
    check("带 token GET /state → 200 且含 image_gen",
      stateRes.status === 200 && Array.isArray(stateJson.tools) && stateJson.tools.some((t) => t.name === "image_gen"),
      JSON.stringify(stateJson.tools && stateJson.tools.map((t) => t.name)));

    const promptRes = await api("/prompt", { method: "POST", body: "{}" });
    const promptJson = await promptRes.json().catch(() => ({}));
    check("POST /prompt → 200 + text 字段",
      promptRes.status === 200 && typeof promptJson.text === "string",
      JSON.stringify({ status: promptRes.status, keys: Object.keys(promptJson) }));

    const callRes = await api("/tools/call", { method: "POST", body: JSON.stringify({ name: "image_gen", args: {} }) });
    const callJson = await callRes.json().catch(() => ({}));
    check("POST /tools/call 走同一套校验（缺 prompt → INVALID_ARGS）",
      callRes.status === 200 && callJson.ok === false && callJson.code === "INVALID_ARGS",
      JSON.stringify(callJson));

    const badCall = await api("/tools/call", { method: "POST", body: "{}" });
    check("POST /tools/call 缺 name → 400", badCall.status === 400, String(badCall.status));

    const disposeRes = await api("/dispose", { method: "POST", body: "{}" });
    const disposeJson = await disposeRes.json().catch(() => ({}));
    check("POST /dispose → 200 {ok:true}", disposeRes.status === 200 && disposeJson.ok === true, JSON.stringify(disposeJson));
  } finally {
    await srv.close();
    host.disposeAll();
  }
}

// ── 还没跑过真实插件时给出可读提示（不判失败：那是网络/缓存问题）───────
if (!fs.existsSync(DENY_DIR) || !fs.existsSync(IMGGEN_DIR)) {
  console.log("\n(neither plugin cache present — run the download step first; see report §10 P2)");
}

// ── 代码量测量 ──────────────────────────────────────────────────────────
const translatorFiles = ["host-translator.mjs", "mini-yaml.mjs", "module-shells.mjs"].map((f) => ({
  file: f,
  lines: countLines(path.join(translatorDir, f)),
}));
const translatorTotal = translatorFiles.reduce((a, b) => a + b.lines, 0);
const shellLines = (() => {
  // module-shells.mjs 的三段壳字符串：以模板字符串边界粗算（index.js 内容）
  const src = fs.readFileSync(path.join(translatorDir, "module-shells.mjs"), "utf8");
  const blocks = [...src.matchAll(/const (\w+_SHELL) = `([\s\S]*?)`;/g)];
  return blocks.map((m) => ({ name: m[1], lines: m[2].split(/\r?\n/).length }));
})();

console.log("\n== 代码量");
for (const f of translatorFiles) console.log(`  ${f.file.padEnd(22)} ${f.lines} 行`);
console.log(`  翻译器合计             ${translatorTotal} 行`);
for (const s of shellLines) console.log(`  壳 ${s.name.padEnd(22)} ${s.lines} 行`);

console.log("\n== 结果（JSON）");
console.log(JSON.stringify({ translatorFiles, translatorTotal, shellLines, plugins: results }, null, 2));

if (failures > 0) {
  console.error(`\nSPIKE: ${failures} check(s) failed`);
  process.exit(1);
}
console.log("\nSPIKE: ALL GREEN");
