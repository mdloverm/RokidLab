/*
 * P2 宿主翻译器 spike —— YAML 子集解析器（2026-12-16）。
 *
 * 为什么不用 js-yaml：proot 里只有 Node 自带模块（不引入 npm 依赖），
 * 而 `cordis.patch.yml` 实际只用到极小的 YAML 子集：
 *   - 顶层序列 `- insert:` / `- id: ...`
 *   - 嵌套映射（按缩进）
 *   - 标量：单/双引号字符串、整数、浮点、bool、null、行内 `[a, b]`
 *   - 注释（不在引号里的 `#` 到行尾）
 * 不支持：锚点/别名、多行块（`|` / `>`）、多文档。
 *
 * 解析失败会抛错并带行号——翻译器应当**拒绝**而不是猜一个配置跑起来。
 */

/** 去掉行尾注释（引号内的 # 保留） */
function stripComment(line) {
  let quote = null;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (quote) {
      if (ch === "\\" && quote === '"') i++;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') quote = ch;
    else if (ch === "#" && (i === 0 || /\s/.test(line[i - 1]))) return line.slice(0, i);
  }
  return line;
}

function unquote(s) {
  const t = s.trim();
  if (t.length >= 2 && t[0] === "'" && t[t.length - 1] === "'") {
    return t.slice(1, -1).replace(/''/g, "'");
  }
  if (t.length >= 2 && t[0] === '"' && t[t.length - 1] === '"') {
    return t.slice(1, -1).replace(/\\n/g, "\n").replace(/\\t/g, "\t").replace(/\\"/g, '"').replace(/\\\\/g, "\\");
  }
  return t;
}

function parseScalar(raw) {
  const s = raw.trim();
  if (s === "") return null;
  if (s === "[]") return [];
  if (s === "{}") return {};
  if (s.startsWith("[") && s.endsWith("]")) {
    const inner = s.slice(1, -1).trim();
    if (!inner) return [];
    return splitFlow(inner).map(parseScalar);
  }
  if (s.startsWith("{") && s.endsWith("}")) {
    const inner = s.slice(1, -1).trim();
    const obj = {};
    if (!inner) return obj;
    for (const part of splitFlow(inner)) {
      const idx = part.indexOf(":");
      if (idx < 0) continue;
      obj[unquote(part.slice(0, idx))] = parseScalar(part.slice(idx + 1));
    }
    return obj;
  }
  if ((s[0] === "'" && s[s.length - 1] === "'") || (s[0] === '"' && s[s.length - 1] === '"')) {
    return unquote(s);
  }
  if (s === "true" || s === "false") return s === "true";
  if (s === "null" || s === "~") return null;
  if (/^-?\d+$/.test(s)) return Number(s);
  if (/^-?\d+\.\d+$/.test(s)) return Number(s);
  return s;
}

/** 按顶层逗号切分（引号与嵌套括号内的逗号不切） */
function splitFlow(inner) {
  const parts = [];
  let quote = null;
  let depth = 0;
  let start = 0;
  for (let i = 0; i < inner.length; i++) {
    const ch = inner[i];
    if (quote) {
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') quote = ch;
    else if (ch === "[" || ch === "{") depth++;
    else if (ch === "]" || ch === "}") depth--;
    else if (ch === "," && depth === 0) {
      parts.push(inner.slice(start, i));
      start = i + 1;
    }
  }
  parts.push(inner.slice(start));
  return parts;
}

/** 解析 YAML 子集。空文本 → null；注释文件（如 `[]` 前的注释）→ 解析后的值。 */
export function parseYaml(text) {
  const lines = [];
  const rawLines = String(text).split(/\r?\n/);
  rawLines.forEach((raw, n) => {
    const cleaned = stripComment(raw).replace(/\s+$/, "");
    if (!cleaned.trim()) return;
    lines.push({
      no: n + 1,
      indent: cleaned.length - cleaned.trimStart().length,
      text: cleaned.trim(),
    });
  });
  if (lines.length === 0) return null;

  let i = 0;
  const fail = (msg) => {
    const at = lines[Math.min(i, lines.length - 1)];
    throw new Error(`yaml: ${msg} (line ${at ? at.no : "?"})`);
  };

  /** 解析一个块（序列或映射），期望所有行缩进 >= indent；返回解析值 */
  function parseBlock(indent) {
    if (i >= lines.length) return null;
    const cur = lines[i];
    if (cur.indent < indent) return null;
    if (cur.text === "-" || cur.text.startsWith("- ")) return parseSequence(cur.indent);
    return parseMapping(cur.indent);
  }

  function parseSequence(indent) {
    const arr = [];
    while (i < lines.length && lines[i].indent === indent && (lines[i].text === "-" || lines[i].text.startsWith("- "))) {
      const rest = lines[i].text === "-" ? "" : lines[i].text.slice(2).trim();
      const lineIndent = lines[i].indent;
      i++;
      if (rest === "") {
        // `-` 单独一行：值在下一层缩进
        arr.push(i < lines.length && lines[i].indent > lineIndent ? parseBlock(lines[i].indent) : null);
        continue;
      }
      const kv = matchKey(rest);
      if (kv) {
        // 行内映射首项：`- id: image-gen`，后续同层键在 indent = lineIndent + 2
        const obj = {};
        const keyIndent = lineIndent + 2;
        assignKey(obj, kv.key, kv.rest, lineIndent);
        while (i < lines.length && lines[i].indent === keyIndent && !lines[i].text.startsWith("- ")) {
          const m = matchKey(lines[i].text);
          if (!m) fail("expected mapping entry");
          i++;
          assignKey(obj, m.key, m.rest, keyIndent);
        }
        arr.push(obj);
      } else {
        arr.push(parseScalar(rest));
      }
    }
    return arr;
  }

  function parseMapping(indent) {
    const obj = {};
    while (i < lines.length && lines[i].indent === indent && !lines[i].text.startsWith("- ")) {
      const m = matchKey(lines[i].text);
      if (!m) fail("expected key: value");
      i++;
      assignKey(obj, m.key, m.rest, indent);
    }
    return obj;
  }

  /** 把 `key: rest` 写入 obj；rest 为空且下一行缩进更深时，值是一个嵌套块 */
  function assignKey(obj, key, rest, ownerIndent) {
    if (rest !== "") {
      obj[key] = parseScalar(rest);
      return;
    }
    if (i < lines.length && lines[i].indent > ownerIndent) {
      obj[key] = parseBlock(lines[i].indent);
    } else {
      obj[key] = null;
    }
  }

  function matchKey(text) {
    if (text.startsWith("'") || text.startsWith('"')) {
      // 带引号键：'a b': value
      const q = text[0];
      const end = text.indexOf(q, 1);
      if (end > 0 && text[end + 1] === ":") {
        return { key: unquote(text.slice(0, end + 1)), rest: text.slice(end + 2).trim() };
      }
      return null;
    }
    const idx = text.indexOf(":");
    if (idx <= 0) return null;
    // 排除看起来像 URL/时间等非键（键名不允许包含空白或引号开头）
    const key = text.slice(0, idx).trim();
    if (!/^[A-Za-z0-9_.$@\/-]+$/.test(key)) return null;
    return { key, rest: text.slice(idx + 1).trim() };
  }

  const value = parseBlock(lines[0].indent);
  if (i < lines.length) fail("unexpected trailing content");
  return value;
}
