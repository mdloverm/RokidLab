package com.rokidlab.phone.ai.session.web

/**
 * Web 查看器的**内嵌单文件页面**（4c-1，对齐 DSH `session/page` 的思路：服务端直接
 * 吐 HTML，PC 浏览器打开即用，无构建链）。
 *
 * ⚠️ **不走 strings.xml 的例外说明**：本页内容是经 HTTP 服务给**外部浏览器**的资产，
 * 与 App 内 UI（Compose）不在同一渲染通道 —— strings.xml 管不到浏览器页面。
 * 措辞保持与 App 内轨迹页/记录图一致（会话 / 事件流 / 模型可见历史 / 加载更多）。
 *
 * 实现约束：JS **不用模板字符串**（Kotlin raw string 会把 `$` 当插值），一律字符串拼接；
 * 数据渲染全部走 `textContent`（事件流里是模型/工具的原文，不能让浏览器把它当 HTML 执行）。
 */
internal object SessionViewerPage {

    internal fun html(): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>RokidLab 会话事件流</title>
<style>
  :root { --bg:#141210; --panel:#1e1b17; --border:#2e2a24; --text:#e8e2d6; --dim:#8a8275; --accent:#d4a55f; --green:#7aa960; --red:#c96a5f; }
  * { box-sizing:border-box; }
  body { margin:0; background:var(--bg); color:var(--text); font:14px/1.5 "Segoe UI",system-ui,sans-serif; display:flex; height:100vh; }
  #side { width:280px; background:var(--panel); border-right:1px solid var(--border); overflow-y:auto; flex-shrink:0; }
  #side h1 { font-size:15px; padding:14px 14px 6px; margin:0; color:var(--accent); }
  #side .hint { padding:0 14px 8px; color:var(--dim); font-size:11px; }
  .sess { padding:9px 14px; cursor:pointer; border-bottom:1px solid var(--border); }
  .sess:hover, .sess.active { background:#2a261f; }
  .sess .t { font-size:13px; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
  .sess .m { font-size:11px; color:var(--dim); }
  #main { flex:1; overflow-y:auto; padding:16px 22px; }
  #summary { color:var(--dim); font-size:12px; margin-bottom:10px; }
  .tabs { margin-bottom:12px; }
  .tabs button { background:var(--panel); color:var(--dim); border:1px solid var(--border); border-radius:14px; padding:4px 14px; margin-right:8px; cursor:pointer; font-size:12px; }
  .tabs button.on { color:var(--text); border-color:var(--accent); }
  .ev { border-bottom:1px solid var(--border); padding:7px 0; }
  .ev .head { display:flex; gap:8px; align-items:baseline; }
  .ev .seq { color:var(--dim); font-size:11px; }
  .ev .type { font-size:11px; font-weight:600; }
  .ev .time { color:var(--dim); font-size:11px; margin-left:auto; }
  .ev .body { color:var(--dim); font-size:12px; white-space:pre-wrap; word-break:break-all; margin-top:3px; max-height:120px; overflow:hidden; cursor:pointer; }
  .ev .body.open { max-height:none; }
  .msg { padding:7px 12px; border-radius:8px; margin-bottom:8px; max-width:860px; white-space:pre-wrap; word-break:break-word; }
  .msg.user { background:#243447; }
  .msg.assistant { background:#22301f; }
  .msg .role { font-size:11px; color:var(--dim); margin-bottom:3px; }
  #more { display:block; margin:14px auto; background:var(--panel); color:var(--accent); border:1px solid var(--border); border-radius:6px; padding:6px 22px; cursor:pointer; }
  #empty { color:var(--dim); padding:40px; text-align:center; }
  #runrow { display:flex; gap:8px; margin:0 0 12px; }
  #runinput { flex:1; background:var(--panel); color:var(--text); border:1px solid var(--border); border-radius:8px; padding:8px 12px; font:14px/1.4 inherit; outline:none; }
  #runinput:focus { border-color:var(--accent); }
  #runbtn { background:var(--panel); color:var(--green); border:1px solid var(--border); border-radius:8px; padding:0 18px; cursor:pointer; font-size:13px; }
  #runbtn:hover { border-color:var(--green); }
  #runbtn:disabled { opacity:0.5; cursor:default; }
</style>
</head>
<body>
<div id="side">
  <h1>会话事件流</h1>
  <div class="hint">点击会话查看事件与模型可见历史 · <a href="javascript:location.reload()" style="color:var(--accent)">刷新</a></div>
  <div id="sesslist"></div>
</div>
<div id="main"><div id="empty">左侧选择一个会话</div></div>
<script>
var TOKEN = new URLSearchParams(location.search).get("token") || "";
var curId = null, afterSeq = 0, tab = "events";

function esc(s) { var d = document.createElement("div"); d.textContent = String(s == null ? "" : s); return d.innerHTML; }
function fmtTime(ms) { if (!ms) return ""; var d = new Date(ms); return ("0"+d.getHours()).slice(-2)+":"+("0"+d.getMinutes()).slice(-2)+":"+("0"+d.getSeconds()).slice(-2); }
function fmtSize(b) { return b >= 1048576 ? (b/1048576).toFixed(1) + " MB" : b >= 1024 ? (b/1024).toFixed(1) + " KB" : b + " B"; }
function fmtDate(ms) { if (!ms) return ""; var d = new Date(ms); return (d.getMonth()+1) + "-" + ("0"+d.getDate()).slice(-2) + " " + fmtTime(ms); }
function api(path) { return fetch(path + (path.indexOf("?") >= 0 ? "&" : "?") + "token=" + encodeURIComponent(TOKEN)); }

var TYPE_COLOR = { turn_start:"var(--dim)", turn_end:"var(--accent)", user:"var(--green)", assistant:"var(--green)", attempt:"var(--red)", tool_call:"var(--accent)", tool_result:"var(--accent)", context:"var(--dim)", compaction_start:"var(--dim)", compaction_summary:"var(--accent)", compaction_end:"var(--dim)", cut:"var(--red)", effect_intent:"var(--red)", reflect:"var(--red)", ptc_dispatch_start:"var(--accent)", ptc_dispatch:"var(--accent)" };
var TYPE_NAME = { turn_start:"轮开始", turn_end:"轮结束", user:"用户", assistant:"回复", attempt:"尝试", tool_call:"工具调用", tool_result:"工具返回", context:"上下文注入", compaction_start:"压缩开始", compaction_summary:"摘要", compaction_end:"压缩结束", cut:"作废", effect_intent:"副作用声明", reflect:"反思", ptc_dispatch_start:"PTC派发开始", ptc_dispatch:"PTC派发" };

function bodyOf(r) {
  if (r.text) return r.text;
  if (r.content) return r.content;
  if (r.detail) return r.detail;
  if (r.name) return r.name + (r.args ? " " + r.args : "") + (r.callId ? "  [" + r.callId + "]" : "");
  return "";
}

function loadSessions() {
  api("/sessions").then(function (res) { return res.json(); }).then(function (j) {
    var list = document.getElementById("sesslist");
    list.innerHTML = "";
    (j.sessions || []).forEach(function (s) {
      var div = document.createElement("div");
      div.className = "sess";
      var t = document.createElement("div"); t.className = "t"; t.textContent = s.title || s.id;
      var m = document.createElement("div"); m.className = "m"; m.textContent = s.id + " · " + fmtSize(s.sizeBytes) + " · " + fmtDate(s.mtimeMs);
      div.appendChild(t); div.appendChild(m);
      div.onclick = function () {
        var all = document.querySelectorAll(".sess");
        for (var i = 0; i < all.length; i++) all[i].classList.remove("active");
        div.classList.add("active");
        openSession(s.id);
      };
      list.appendChild(div);
    });
  });
}

function openSession(id) {
  stopFollow();
  curId = id; afterSeq = 0; tab = "events";
  document.getElementById("main").innerHTML = "";
  api("/session/" + encodeURIComponent(id) + "/view").then(function (res) { return res.json(); }).then(function (v) {
    if (v.error) { document.getElementById("main").innerHTML = "<div id=empty>" + esc(v.error) + "</div>"; return; }
    renderFrame(v);
    renderEvents(true);
  });
}

function renderFrame(v) {
  var main = document.getElementById("main");
  var parts = [];
  parts.push("记录 " + v.totalRecords + " 条 · 可见历史 " + v.history.length + " 条 · " + v.chars + " 字符" + (v.hasDigest ? " · 已压缩" : ""));
  var sum = document.createElement("div"); sum.id = "summary"; sum.textContent = parts.join("");
  var tabs = document.createElement("div"); tabs.className = "tabs";
  var b1 = document.createElement("button"); b1.textContent = "事件流"; b1.onclick = function () { tab = "events"; markTab(); renderEvents(true); };
  var b2 = document.createElement("button"); b2.textContent = "模型可见历史"; b2.onclick = function () { tab = "history"; markTab(); renderHistory(v); };
  var b3 = document.createElement("button"); b3.id = "tab-follow"; b3.textContent = "跟随"; b3.onclick = toggleFollow;
  b1.className = "on"; b1.id = "tab-events"; b2.id = "tab-history";
  tabs.appendChild(b1); tabs.appendChild(b2); tabs.appendChild(b3);
  var body = document.createElement("div"); body.id = "content";
  // 4c-3 远程驱动输入行：text 进 UI 泳道（与手机手打同一通道），回复/工具过程经 SSE 跟随实时回看
  var runrow = document.createElement("div"); runrow.id = "runrow";
  var ri = document.createElement("input"); ri.id = "runinput"; ri.placeholder = "远程驱动：输入指令发给手机 AI 执行（Enter 发送）";
  ri.onkeydown = function (e) { if (e.key === "Enter") sendRun(); };
  var rb = document.createElement("button"); rb.id = "runbtn"; rb.textContent = "执行 ▶"; rb.onclick = sendRun;
  runrow.appendChild(ri); runrow.appendChild(rb);
  main.appendChild(sum); main.appendChild(tabs); main.appendChild(runrow); main.appendChild(body);
  function markTab() {
    document.getElementById("tab-events").className = tab === "events" ? "on" : "";
    document.getElementById("tab-history").className = tab === "history" ? "on" : "";
  }
}

function renderHistory(v) {
  var c = document.getElementById("content");
  c.innerHTML = "";
  if (!v.history.length) { c.innerHTML = "<div id=empty>无可见历史（新会话或记忆关闭）</div>"; return; }
  v.history.forEach(function (m) {
    var d = document.createElement("div"); d.className = "msg " + esc(m.role);
    var r = document.createElement("div"); r.className = "role"; r.textContent = m.role === "user" ? "用户" : "AI";
    var t = document.createElement("div"); t.textContent = m.text;
    d.appendChild(r); d.appendChild(t); c.appendChild(d);
  });
}

function renderEvents(reset) {
  if (tab !== "events") return;
  api("/session/" + encodeURIComponent(curId) + "/events?afterSeq=" + afterSeq + "&limit=300")
    .then(function (res) { return res.json(); })
    .then(function (j) {
      var c = document.getElementById("content");
      if (reset) c.innerHTML = "";
      var more = document.getElementById("more");
      if (more) more.remove();
      (j.records || []).forEach(function (r) { c.appendChild(evRow(r)); });
      // 跟随的游标来源：始终对齐"已显示到的最大 seq"（含未点加载更多的中间态）
      if (j.lastSeq > afterSeq) afterSeq = j.lastSeq;
      if (j.hasMore) {
        var b = document.createElement("button");
        b.id = "more"; b.textContent = "加载更多（已显示 " + c.children.length + " / " + j.total + "）";
        b.onclick = function () { afterSeq = j.lastSeq; renderEvents(false); };
        c.appendChild(b);
      }
      if (!(j.records || []).length && reset) c.innerHTML = "<div id=empty>无事件</div>";
    });
}

function evRow(r) {
  var d = document.createElement("div"); d.className = "ev";
  var head = document.createElement("div"); head.className = "head";
  var seq = document.createElement("span"); seq.className = "seq"; seq.textContent = "#" + r.seq;
  var ty = document.createElement("span"); ty.className = "type"; ty.style.color = TYPE_COLOR[r.type] || "var(--text)"; ty.textContent = TYPE_NAME[r.type] || r.type;
  var tm = document.createElement("span"); tm.className = "time"; tm.textContent = fmtTime(r.ts);
  head.appendChild(seq); head.appendChild(ty); if (r.turn) { var tu = document.createElement("span"); tu.className = "seq"; tu.textContent = "轮" + r.turn; head.appendChild(tu); } head.appendChild(tm);
  var body = document.createElement("div"); body.className = "body"; body.textContent = bodyOf(r);
  body.onclick = function () { body.classList.toggle("open"); };
  d.appendChild(head); d.appendChild(body);
  return d;
}

// ═══ SSE 跟随（4c-2）：/follow 实时追加，与分页共用 evRow 渲染 ═══
var es = null;
function stopFollow() {
  if (es) { es.close(); es = null; }
  var b = document.getElementById("tab-follow");
  if (b) { b.textContent = "跟随"; b.className = ""; }
}
function toggleFollow() {
  if (es) { stopFollow(); return; }
  var b = document.getElementById("tab-follow");
  if (!curId || !b) return;
  b.className = "on"; b.textContent = "停止跟随";
  es = new EventSource("/follow?token=" + encodeURIComponent(TOKEN) + "&session=" + encodeURIComponent(curId) + "&afterSeq=" + afterSeq);
  es.onmessage = function (e) {
    var r = JSON.parse(e.data);
    if (r.seq > afterSeq) afterSeq = r.seq;
    if (tab !== "events") return;
    var c = document.getElementById("content");
    c.appendChild(evRow(r));
    document.getElementById("main").scrollTop = document.getElementById("main").scrollHeight;
  };
  es.onerror = function () { stopFollow(); };
}

// ═══ 远程驱动（4c-3）：POST /run 进 UI 泳道；成功即自动开启跟随看执行过程 ═══
function sendRun() {
  var ri = document.getElementById("runinput");
  var rb = document.getElementById("runbtn");
  var text = (ri.value || "").trim();
  if (!text || rb.disabled) return;
  rb.disabled = true; rb.textContent = "发送中…";
  fetch("/run?token=" + encodeURIComponent(TOKEN), {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ text: text })
  }).then(function (res) { return res.json(); }).then(function (j) {
    rb.disabled = false; rb.textContent = "执行 ▶";
    if (j.accepted) {
      ri.value = "";
      if (!es) toggleFollow();   // 自动开跟随：执行过程立刻可见
    } else {
      alert("拒绝执行：" + (j.error || "busy") + "（手机端正在生成中）");
    }
  }).catch(function () {
    rb.disabled = false; rb.textContent = "执行 ▶";
    alert("发送失败（连接中断？）");
  });
}

loadSessions();
</script>
</body>
</html>
""".trimIndent()
}
