/*
 * P2 宿主翻译器 spike —— `@deepseek-ai/*` 模块壳（2026-12-16）。
 *
 * DSH 宿主插件按 ESM 写，会 `import { defineTool } from '@deepseek-ai/dsh-tools'`、
 * `import z from '@deepseek-ai/schemastery'`。proot 里没有任何 DSH 包，所以翻译器
 * 在**插件工作副本**的 node_modules 下写三个薄壳：
 *   - @deepseek-ai/dsh-tools    → defineTool + schema 编译 + 参数校验（最小实现）
 *   - @deepseek-ai/schemastery  → z.object/z.string/... + default/description 链式（最小实现）
 *   - @deepseek-ai/cordis       → Service/Context 占位（只保证 import 不炸）
 *
 * 注意：壳是**按用到的面写的**，不是 DSH 官方包的等价替换。真接 P3 时应优先评估
 * 直接随包带官方 @deepseek-ai/dsh-tools（~150KB）+ 其依赖，而不是维护这套壳。
 */

const DSH_TOOLS_SHELL = `// Minimal @deepseek-ai/dsh-tools shell written by Lab host-translator spike.
const RANGE = { string: 1, number: 1, integer: 1, boolean: 1, null: 1 };

function own(o, k) { return Object.prototype.hasOwnProperty.call(o, k); }

function nodeToJson(node, at) {
  if (!node || typeof node !== "object") throw new Error("defineTool schema: " + at + " must be an object");
  const out = {};
  if (typeof node.description === "string") out.description = node.description;
  if (Array.isArray(node.oneOf)) {
    out.oneOf = node.oneOf.map(function (n, i) { return nodeToJson(n, at + ".oneOf[" + i + "]").schema; });
    return { schema: out, required: node.required === true };
  }
  if (node.type === "json") return { schema: out, required: node.required === true };
  if (RANGE[node.type]) {
    out.type = node.type;
    if (Array.isArray(node.enum)) out.enum = node.enum.slice();
    if (own(node, "const")) out.const = node.const;
  } else if (node.type === "array") {
    out.type = "array";
    if (node.items) out.items = nodeToJson(node.items, at + ".items").schema;
  } else if (node.type === "object") {
    out.type = "object";
    if (own(node, "additionalProperties")) out.additionalProperties = !!node.additionalProperties;
    const props = {};
    const req = [];
    const map = node.properties || {};
    Object.keys(map).forEach(function (k) {
      const r = nodeToJson(map[k], at + "." + k);
      props[k] = r.schema;
      if (map[k] && map[k].required === true) req.push(k);
    });
    out.properties = props;
    if (req.length) out.required = req;
  } else {
    throw new Error("defineTool schema: " + at + ".type unsupported: " + String(node.type));
  }
  return { schema: out, required: node.required === true };
}

export function parameterSchemaSpecToJsonSchema(spec) {
  const props = {};
  const req = [];
  const map = spec || {};
  Object.keys(map).forEach(function (k) {
    const r = nodeToJson(map[k], "parameters." + k);
    props[k] = r.schema;
    if (map[k] && map[k].required === true) req.push(k);
  });
  const schema = { type: "object", properties: props };
  if (req.length) schema.required = req;
  return schema;
}

export function valueSchemaSpecToJsonSchema(spec) {
  return nodeToJson(spec || { type: "json" }, "schema").schema;
}

function walk(schema, value, at, out) {
  if (!schema || typeof schema !== "object") return out;
  if (Array.isArray(schema.oneOf)) {
    const ok = schema.oneOf.some(function (s) { return walk(s, value, at, []).length === 0; });
    if (!ok) out.push(at + ": must match one of the allowed branches");
    return out;
  }
  const t = schema.type;
  if (t === "string" && typeof value !== "string") { out.push(at + ": expected string"); return out; }
  if (t === "number" && (typeof value !== "number" || !isFinite(value))) { out.push(at + ": expected number"); return out; }
  if (t === "integer" && (typeof value !== "number" || !Number.isInteger(value))) { out.push(at + ": expected integer"); return out; }
  if (t === "boolean" && typeof value !== "boolean") { out.push(at + ": expected boolean"); return out; }
  if (t === "null" && value !== null) { out.push(at + ": expected null"); return out; }
  if (t === "array") {
    if (!Array.isArray(value)) { out.push(at + ": expected array"); return out; }
    if (schema.items) value.forEach(function (v, i) { walk(schema.items, v, at + "." + i, out); });
  } else if (t === "object") {
    if (!value || typeof value !== "object" || Array.isArray(value)) { out.push(at + ": expected object"); return out; }
    const props = schema.properties || {};
    const req = schema.required || [];
    req.forEach(function (k) { if (!own(value, k)) out.push(at + "." + k + ": required"); });
    Object.keys(value).forEach(function (k) {
      if (props[k]) walk(props[k], value[k], at + "." + k, out);
      else if (schema.additionalProperties === false) out.push(at + "." + k + ": unknown property");
    });
  }
  if (Array.isArray(schema.enum) && schema.enum.indexOf(value) < 0) out.push(at + ": must be one of " + schema.enum.join("/"));
  if (own(schema, "const") && value !== schema.const) out.push(at + ": must equal " + String(schema.const));
  return out;
}

export function validateJsonSchemaValue(schema, value, at) {
  return walk(schema, value, at || "", []);
}

export class ToolArgsError extends Error {
  constructor(violations) {
    super("invalid arguments: " + violations.join("; "));
    this.name = "ToolArgsError";
    this.code = "INVALID_ARGS";
    this.violations = violations;
  }
}

export function validateArgs(spec, args) {
  return validateJsonSchemaValue(parameterSchemaSpecToJsonSchema(spec), args, "");
}

export function defineTool(options) {
  if (!options || typeof options.name !== "string") throw new Error("defineTool: name is required");
  if (options.timeoutMs !== undefined && (!Number.isFinite(options.timeoutMs) || options.timeoutMs <= 0)) {
    throw new Error("defineTool(" + options.name + "): timeoutMs must be a positive finite number");
  }
  const parameters = parameterSchemaSpecToJsonSchema(options.parameters);
  const output = options.output || {};
  const render = typeof output.render === "function" ? output.render : function () { return []; };
  const tool = {
    name: options.name,
    description: options.description || "",
    parameters: parameters,
    output: { schema: valueSchemaSpecToJsonSchema(output.schema || { type: "json" }), render: render },
    async execute(args, exec) {
      const violations = validateJsonSchemaValue(parameters, args, "");
      if (violations.length > 0) throw new ToolArgsError(violations);
      return options.execute(args, exec);
    }
  };
  if (options.timeoutMs !== undefined) tool.timeoutMs = options.timeoutMs;
  if (typeof options.finalizeContent === "function") tool.finalizeContent = options.finalizeContent;
  if (typeof options.presentCall === "function") tool.presentCall = options.presentCall;
  if (typeof options.presentResult === "function") tool.presentResult = options.presentResult;
  if (typeof options.isConcurrencySafe === "function") tool.isConcurrencySafe = options.isConcurrencySafe;
  return tool;
}
`;

const SCHEMASTERY_SHELL = `// Minimal @deepseek-ai/schemastery shell written by Lab host-translator spike.
// Supports the declarative chain used by host plugins: z.object({ k: z.string().default(x) }).
function make(type, extra) {
  const meta = Object.assign({ type: type }, extra || {});
  const schema = function (value) { return resolve(schema, value); };
  schema.__schema = true;
  schema.meta = meta;
  schema.description = function (s) { meta.description = s; return schema; };
  schema.default = function (v) { meta.default = v; return schema; };
  schema.required = function () { meta.required = true; return schema; };
  schema.hidden = function () { return schema; };
  schema.role = function () { return schema; };
  schema.min = function () { return schema; };
  schema.max = function () { return schema; };
  schema.pattern = function () { return schema; };
  schema.step = function () { return schema; };
  schema.collapse = function () { return schema; };
  return new Proxy(schema, {
    get: function (target, prop) {
      if (prop in target) return target[prop];
      if (typeof prop !== "string" || prop === "then") return undefined;
      return function () { return schema; };
    }
  });
}

function resolve(schema, value) {
  const meta = schema.meta || {};
  if (meta.type === "object") {
    const dict = meta.dict || {};
    if (value === undefined) value = {};
    if (value === null || typeof value !== "object") return value === undefined ? meta.default : value;
    const out = {};
    Object.keys(dict).forEach(function (k) {
      const v = value[k] !== undefined ? value[k] : resolve(dict[k], undefined);
      if (v !== undefined) out[k] = v;
    });
    Object.keys(value).forEach(function (k) { if (!(k in out) && !(k in dict)) out[k] = value[k]; });
    return out;
  }
  if (value === undefined) return meta.default;
  if (meta.type === "array" && Array.isArray(value) && meta.inner) {
    return value.map(function (v) { return resolve(meta.inner, v); });
  }
  return value;
}

const z = {
  object: function (dict) { return make("object", { dict: dict || {} }); },
  string: function () { return make("string"); },
  number: function () { return make("number"); },
  boolean: function () { return make("boolean"); },
  any: function () { return make("any"); },
  array: function (inner) { return make("array", { inner: inner }); },
  dict: function (inner) { return make("dict", { inner: inner }); },
  union: function (list) { return make("union", { list: list || [] }); },
  const: function (v) { return make("const", { value: v }); },
  is: function (v) { return !!(v && v.__schema); }
};

export default z;
export { z };
`;

const CORDIS_SHELL = `// Minimal @deepseek-ai/cordis shell written by Lab host-translator spike.
// Host plugins that only import Service to declare their own service class get as far
// as constructing it; service registration on ctx is not a Cordis kernel here.
export class Service {
  constructor(ctx, name) {
    this.ctx = ctx;
    if (name) this.name = name;
  }
}
export class Context {}
export default { Service, Context };
`;

export const SHELL_PACKAGES = {
  "dsh-tools": { json: { name: "@deepseek-ai/dsh-tools", version: "0.0.0-spike-shell", type: "module", main: "index.js", exports: { ".": "./index.js" } }, source: DSH_TOOLS_SHELL },
  schemastery: { json: { name: "@deepseek-ai/schemastery", version: "0.0.0-spike-shell", type: "module", main: "index.js", exports: { ".": "./index.js" } }, source: SCHEMASTERY_SHELL },
  cordis: { json: { name: "@deepseek-ai/cordis", version: "0.0.0-spike-shell", type: "module", main: "index.js", exports: { ".": "./index.js" } }, source: CORDIS_SHELL },
};

/**
 * 把 `@deepseek-ai/*` 模块壳写进 `<workDir>/node_modules/`（已存在的同名包不覆盖——
 * 插件自带依赖优先，和 DSH 的 node_modules 解析一致）。
 */
export function writeModuleShells(workDir, fs, path) {
  for (const [pkg, def] of Object.entries(SHELL_PACKAGES)) {
    const dir = path.join(workDir, "node_modules", "@deepseek-ai", pkg);
    const pkgJson = path.join(dir, "package.json");
    if (fs.existsSync(pkgJson)) continue;
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(pkgJson, JSON.stringify(def.json, null, 2) + "\n", "utf8");
    fs.writeFileSync(path.join(dir, "index.js"), def.source, "utf8");
  }
}
