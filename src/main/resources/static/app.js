// ============================================================================
// AliGo 智能差旅助手 - 前端逻辑
// 对话 + 实时思考链 + 卡片 + 内嵌调试（火焰图/流程图/Prompt/记忆）
// ============================================================================
const $ = (id) => document.getElementById(id);
const chat = $("chat");
const tenantSelect = $("tenant");
const sessionKey = tenant => "aligo_session:" + tenant;
let curSession = localStorage.getItem(sessionKey(tenantSelect.value)) || "";
const pendingRequests = new Map();
let es = null;
let curAgentMsg = null;      // 当前 assistant 消息容器 {agentKey: {msgEl, bodyEl, textEl, thinkEl}}
let taskNodes = new Map();   // taskId -> node
let lastTraceId = null;
let textQueue = [];          // 打字机队列
let typeTimer = null;
let historyVersion = 0;
let lastFlameTrace = null;
const FLAME_COLORS = { AGENT: "#4f9cf9", LLM: "#a06ee0", TOOL: "#3fc785", ROUTER: "#f9b44f", INTENT: "#f97070", SESSION: "#666" };
function debugUrl(path) {
  const query = new URLSearchParams({ tenantId: $("tenant").value }).toString();
  return `/api/debug/${path}${path.includes("?") ? "&" : "?"}${query}`;
}

// ---------- provider badge ----------
fetch("/api/debug/provider").then(async response => {
  const b = $("providerBadge");
  if (response.redirected) {
    const login = document.createElement("a");
    login.href = "/login";
    login.textContent = "登录后开始对话";
    b.replaceChildren(login);
    return;
  }
  if (!response.ok) throw new Error("模型状态读取失败");
  const j = await response.json();
  b.textContent = "LLM: " + (j.provider === "mock" ? "剧本模型(mock)" : "通义千问(dashscope)");
  b.className = "badge " + j.provider;
}).catch(() => { $("providerBadge").textContent = "模型状态未知"; });

// ---------- 快捷演示 ----------
function demo(btn, lane) {
  const text = btn.textContent.replace(/快车道|慢车道多意图|Handoffs|RAG/g, "").trim();
  $("input").value = text;
  send();
}

// ---------- 发送 ----------
$("input").addEventListener("keydown", (e) => { if (e.key === "Enter") send(); });
$("sendBtn").addEventListener("click", send);
tenantSelect.addEventListener("change", () => {
  ++historyVersion;
  const tenant = tenantSelect.value;
  curSession = localStorage.getItem(sessionKey(tenant)) || "";
  const pending = pendingRequests.get(tenant);
  $("input").value = pending ? pending.query : "";
  flushType();
  chat.innerHTML = "";
  colsReset();
  resetPanels();
  loadHistory();
});


// ---------- 加载历史（多轮对话回显）----------
async function loadHistory() {
  if (!curSession) return;
  const version = ++historyVersion;
  const session = curSession;
  try {
    const r = await fetch(debugUrl(`memory/${encodeURIComponent(session)}`));
    if (version !== historyVersion || session !== curSession || es) return;
    if (r.status === 403 || r.status === 404) {
      localStorage.removeItem(sessionKey(tenantSelect.value));
      curSession = "";
      return;
    }
    if (!r.ok) throw new Error("历史加载失败（HTTP " + r.status + "）");
    const m = await r.json();
    if (version !== historyVersion || session !== curSession || es) return;
    if (!(m && m.session)) return;
    const msgs = m.messages || [];
    if (!msgs.length) return;
    chat.innerHTML = "";
    const last = { el: null };
    msgs.forEach(x => {
      if (x.role === "user") { addMsg("user", x.text, ""); last.el = null; }
      else if (x.role === "assistant") {
        if (!last.el || last.el.agentKey !== x.agent) {
          const a = addMsg("assistant", "", agentDisplayName(x.agent || "artisan"));
          a.agentKey = x.agent; last.el = a;
        }
        if (x.text) last.el.textEl.textContent += x.text;
        (x.cards || []).forEach(cardJson => {
          try { renderCard(last.el.bodyEl, JSON.parse(cardJson), { historical: true }); }
          catch (e) { var c = document.createElement("div"); c.className="card"; c.textContent=cardJson; last.el.bodyEl.appendChild(c); }
        });
      }
    });
    if (m.itineraryDraft && last.el) {
      try {
        const draft = typeof m.itineraryDraft === "string" ? JSON.parse(m.itineraryDraft) : m.itineraryDraft;
        if (draft && draft._card === "itinerary") {
          const turns = m.turns || [];
          const latest = turns[turns.length - 1];
          const parent = latest?.agents?.includes("itinerary_planning_agent") ? last.el.bodyEl : chat;
          renderCard(parent, draft, { historical: true });
        }
      } catch (err) { console.warn("历史行程草稿解析失败", err); }
    }
    curAgentMsg = last.el;
    chat.scrollTop = chat.scrollHeight;
  } catch (err) {
    if (version === historyVersion && session === curSession) {
      console.warn(err);
      addMsg("assistant", "历史会话读取失败，请稍后刷新重试。", "");
    }
  }
}

function send() {
  const q = $("input").value.trim();
  if (!q || es) return;
  if (q.length > 4000) { alert("问题长度不能超过4000个字符"); return; }
  const tenant = tenantSelect.value;
  let pendingRequest = pendingRequests.get(tenant);
  if (tenant.length > 128 || curSession.length > 128) { alert("会话或租户标识过长"); return; }
  if (pendingRequest && (q !== pendingRequest.query || tenant !== pendingRequest.tenant
      || curSession !== pendingRequest.sessionId)) {
    $("input").value = pendingRequest.query;
    alert("上次请求尚未完成，请先恢复原会话和问题后重试，不能改用旧请求编号提交新内容");
    return;
  }
  if (!pendingRequest) {
    const bytes = new Uint8Array(16);
    crypto.getRandomValues(bytes);
    pendingRequest = {
      id: Array.from(bytes, b => b.toString(16).padStart(2, "0")).join(""),
      query: q,
      tenant,
      sessionId: curSession
    };
    pendingRequests.set(tenant, pendingRequest);
  }
  $("input").value = "";
  $("sendBtn").disabled = true;
  tenantSelect.disabled = true;
  ++historyVersion;
  addMsg("user", q, "");
  resetPanels();
  colsReset();
  const request = pendingRequest;
  const params = new URLSearchParams({ query: request.query, tenantId: request.tenant, requestId: request.id });
  if (request.sessionId) params.set("sessionId", request.sessionId);
  const url = `/api/chat/stream?${params.toString()}`;
  const source = new EventSource(url);
  es = source;
  source.onerror = (e) => {
    if (es !== source || typeof e.data === "string") return;
    $("input").value = request.query;
    addMsg("assistant", "连接已中断。重试会复用同一请求编号，避免重复提交审批。", "");
    closeStream();
  };
  ["session_started","meta","task_update","think","text","card","agent_start","agent_end","warn","error","done"]
    .forEach(t => source.addEventListener(t, e => {
      if (es !== source || typeof e.data !== "string") return;
      try { onEvent(e, request); }
      catch (err) {
        console.error(err);
        $("input").value = request.query;
        addMsg("assistant", "响应解析失败，请重试，系统会复用同一请求编号。", "");
        closeStream();
      }
    }));
}

function onEvent(e, request) {
  const type = e.type;
  const d = JSON.parse(e.data);
  if (type === "session_started") {
    curSession = d.sessionId;
    request.sessionId = curSession;
    localStorage.setItem(sessionKey(request.tenant), curSession);
  } else if (type === "meta") {
    onMeta(d);
  } else if (type === "task_update") {
    taskNodes.set(d.id, d);
    renderThinking();
  } else if (type === "think") {
    agentTarget(d.agent, d.agentName, "think");
    appendThink(d.delta);
  } else if (type === "text") {
    enqueueType(d.delta, d.agent, d.agentName);
  } else if (type === "card") {
    agentTarget(d.agent, agentDisplayName(d.agent), "card");
    renderCard(curAgentMsg.bodyEl, d.data);
  } else if (type === "warn") {
    addMsg("assistant", "⚠ " + d.message, "");
  } else if (type === "error") {
    addMsg("assistant", "出错了：" + d.message, "");
    pendingRequests.delete(request.tenant);
    closeStream();
  } else if (type === "done") {
    lastTraceId = d.traceId;
    pendingRequests.delete(request.tenant);
    loadDebugPanels();
    closeStream();
  }
}

function closeStream() {
  if (es) { es.close(); es = null; }
  $("sendBtn").disabled = false;
  tenantSelect.disabled = false;
  flushType();
}

// ---------- 对话气泡 ----------
const AGENT_NAMES = {
  main: "主规划智能体 main_plan_agent",
  intent: "意图识别智能体 intent_recognition_agent",
  itinerary: "行程规划智能体 itinerary_planning_agent (Routing)",
  info: "信息查询智能体 info_query_agent (Handoffs)",
  knowledge: "知识库问答智能体 rag_knowledge_agent (Routing)",
  approval: "出差申请智能体 approval_agent (Routing)"
};
function agentDisplayName(k) { return AGENT_NAMES[k] || k; }

function addMsg(role, text, agentName) {
  const el = document.createElement("div");
  el.className = "msg " + role;
  if (agentName) {
    const who = document.createElement("div");
    who.className = "who" + (agentName.includes("Handoffs") ? " handoff" : "");
    who.textContent = agentName;
    el.appendChild(who);
  }
  const body = document.createElement("div");
  body.className = "body";
  el.appendChild(body);
  const t = document.createElement("div");
  t.className = "ans";
  t.textContent = text;
  body.appendChild(t);
  chat.appendChild(el);
  chat.scrollTop = chat.scrollHeight;
  return { el, bodyEl: body, textEl: t };
}

function agentTarget(agentKey, agentName, kind) {
  if (!curAgentMsg) {
    curAgentMsg = addMsg("assistant", "", agentDisplayName(agentKey));
    curAgentMsg.agentKey = agentKey;
  }
  if (curAgentMsg.agentKey !== agentKey) {
    curAgentMsg = addMsg("assistant", "", agentDisplayName(agentKey));
    curAgentMsg.agentKey = agentKey;
  }
}
function colsReset() { curAgentMsg = null; textQueue = []; }

function drawFlame(t) {
  lastFlameTrace = t;
  const panel = $("panel-flame");
  if (!panel || panel.style.display === "none") return;
  const cv = $("flame");
  const ctx = cv.getContext("2d");
  const W = cv.width = cv.clientWidth * 2, H = cv.height = 400;
  if (!W) return;
  ctx.clearRect(0, 0, W, H);
  const total = Math.max(t.durationMs, 1);
  const spans = t.spans.slice().sort((a, b) => a.startMs - b.startMs);
  const depthOf = {};
  spans.forEach(s => {
    let d = s.type === "ROUTER" ? 0 : s.type === "AGENT" ? 1 : s.type === "TOOL" || s.type === "LLM" ? 2 : 1;
    s._d = d;
  });
  const rowH = 22, pad = 6;
  cv.__spans = spans;
  spans.forEach((s, i) => {
    const x = (s.startMs / total) * (W - 20) + 10;
    const w = Math.max((s.durationMs / total) * (W - 20), 3);
    const y = 20 + (s._d * (rowH + pad)) + (spans.filter(o => o._d === s._d && o.startMs < s.startMs).length % 3) * 0;
    ctx.fillStyle = FLAME_COLORS[s.type] || "#999";
    ctx.fillRect(x, y, w, rowH);
    ctx.fillStyle = "#0e0f13";
    ctx.font = "11px sans-serif";
    const label = `${s.name} (${s.durationMs.toFixed(0)}ms)`;
    if (ctx.measureText(label).width < w - 6) {
      ctx.save(); ctx.translate(x + 4, y + 15); ctx.fillText(label, 0, 0); ctx.restore();
    }
    s._x = x; s._w = w; s._y = y;
  });
  cv.onclick = (ev) => {
    const r = cv.getBoundingClientRect();
    const mx = (ev.clientX - r.left) * 2, my = (ev.clientY - r.top) * 2;
    const hit = spans.find(s => mx >= s._x && mx <= s._x + s._w && my >= s._y && my <= s._y + rowH);
    if (hit) {
      const tip = $("flameTip");
      tip.style.display = "block";
      tip.innerHTML = `<b>[${escapeHtml(hit.type)}] ${escapeHtml(hit.name)}</b>　${hit.durationMs.toFixed(1)}ms<br>
        ${hit.input ? "in: " + escapeHtml(hit.input.slice(0,300)) + "<br>" : ""}
        ${hit.output ? "out: " + escapeHtml(hit.output.slice(0,300)) : ""}
        ${hit.inputTokens ? "<br>token: " + hit.inputTokens + "/" + hit.outputTokens : ""}`;
    }
  };
}


function appendThink(delta) {
  if (!curAgentMsg.thinkEl) {
    const box = document.createElement("span");
    box.className = "thinkbox";
    box.innerHTML = "💭 思考过程（点击展开）<span class='c'></span>";
    box.onclick = () => box.classList.toggle("open");
    curAgentMsg.bodyEl.insertBefore(box, curAgentMsg.textEl);
    curAgentMsg.thinkEl = box.querySelector(".c");
  }
  curAgentMsg.thinkEl.textContent += delta;
}

// 打字机：mock 单 chunk 也有流式观感
function enqueueType(delta, agent, agentName) {
  textQueue.push({ text: delta, agent, agentName });
  if (!typeTimer) {
    typeTimer = setInterval(() => {
      let chunk = textQueue.shift();
      if (chunk && typeof chunk === "object") {
        agentTarget(chunk.agent, chunk.agentName, "text");
        const text = chunk.text.length > 8 ? chunk.text.slice(0, 8) : chunk.text;
        curAgentMsg.textEl.textContent += text;
        if (chunk.text.length > 8) textQueue.unshift({ ...chunk, text: chunk.text.slice(8) });
        chat.scrollTop = chat.scrollHeight;
      }
      if (textQueue.length === 0) { clearInterval(typeTimer); typeTimer = null; }
    }, 24);
  }
}
function flushType() {
  if (typeTimer) { clearInterval(typeTimer); typeTimer = null; }
  while (textQueue.length) {
    const chunk = textQueue.shift();
    if (!chunk) continue;
    agentTarget(chunk.agent, chunk.agentName, "text");
    curAgentMsg.textEl.textContent += chunk.text;
  }
}

// ---------- 卡片渲染 ----------
function renderCard(parent, data, options = {}) {
  if (!data || typeof data !== "object") return;
  const type = data._card;
  const el = document.createElement("div");
  el.className = "card";
  const e = escapeHtml;
  const rows = (items, render) => Array.isArray(items) ? items.map(render).join("") : "";
  if (type === "flight") {
    el.innerHTML = `<div class="t">✈ 机票候选 · ${e(data.route)} · ${e(data.date)}</div><table>
      <tr><th>航班</th><th>起飞</th><th>到达</th><th>舱位</th><th>价格</th></tr>` +
      rows(data.flights, f => `<tr><td>${e(f && f.flightNo)}</td><td>${e(f && f.dep)}</td><td>${e(f && f.arr)}</td>
        <td>${e(f && f.cabin)}</td><td class="price">¥${e(f && f.price)}</td></tr>`) + `</table>`;
  } else if (type === "hotel") {
    el.innerHTML = `<div class="t">🏨 酒店候选 · ${e(data.city)} · 入住 ${e(data.checkInDate)}（${e(data.nights)} 晚）</div><table>
      <tr><th>酒店</th><th>星级</th><th>最晚入住</th><th>价格/晚</th><th>差标内</th></tr>` +
      rows(data.hotels, h => `<tr><td>${e(h && h.name)}<div class="src">${e(h && h.candidateId)}</div></td>
        <td>${"★".repeat(Math.max(0, Math.min(5, Number(h && h.stars) || 0)))}</td><td>${e(h && h.checkInUntil)}</td>
        <td class="price">¥${e(h && h.price)}</td><td>${h && h.withinPolicy ? "<span class='ok'>✓</span>" : "<span class='no'>✗</span>"}</td></tr>`) + `</table>`;
  } else if (type === "weather") {
    el.innerHTML = `<div class="t">🌤 目的地天气 · ${e(data.city)}</div>
      <div class="kv"><div><b>${e(data.condition)}</b></div><div>温度 <b>${e(data.low)}℃ ~ ${e(data.high)}℃</b></div><div>${e(data.tip)}</div></div>`;
  } else if (type === "time") {
    el.innerHTML = `<div class="t">🕘 时间解析</div>
      <div class="kv"><div>原文 <b>${e(data.expression)}</b></div><div>日期 <b>${e(data.parsedDate)}</b>（${e(data.weekday)}）${e(data.slot)}</div></div>`;
  } else if (type === "itinerary") {
    const quote = q => q ? `<div class="src">${e(q.source)} · ${e(q.quotedAt)} · 模拟报价</div>` : "";
    const issues = rows(data.issues, issue => `<li>${e(issue)}</li>`);
    el.innerHTML = `<div class="t">🧳 行程卡片 · ${e(data.departure)} → ${e(data.destination)} · ${e(data.date)}</div>
      <div class="kv"><div>航班 <b>${e(data.flightNo || "待核实")}</b>
      ${data.flightPrice == null ? "" : `<span class="price">¥${e(data.flightPrice)}</span>`}${quote(data.flightQuote)}</div>
      <div>酒店 <b>${e(data.hotelName || "待核实")}</b>
      ${data.hotelPrice == null ? "" : `<span class="price">¥${e(data.hotelPrice)}/晚</span>`}${quote(data.hotelQuote)}</div>
      <div>机票与住宿预估合计 <b class="price">${data.totalEstimate == null ? "待核实" : "¥" + e(data.totalEstimate)}</b></div></div>` +
      (issues ? `<ul>${issues}</ul>` : "") +
      (options.historical ? `<div class="src">历史报价 · 待复核，请修改条件后重新查询</div>` : "") +
      (!options.historical && data.ready === true ? `<button class="order" onclick="this.textContent='已下单（演示）';this.disabled=true">一键下单（演示）</button>` : "");
  } else if (type === "approval_list") {
    var rowsHtml = rows(data.records, r => `<tr><td>${e(r && r.applyId)}</td><td>${e(r && r.destination)}</td><td>${e(r && r.date)}</td><td>${e(r && r.budget)}</td><td class="ok">${e(r && r.status)}</td></tr>`);
    el.innerHTML = `<div class="t">📂 出差申请记录 · 共 ${e(data.count)} 条</div>` + (rowsHtml ? "<table><tr><th>单号</th><th>目的地</th><th>日期</th><th>预算</th><th>状态</th></tr>" + rowsHtml + "</table>" : "<div class=\"kv\"><div>暂无申请记录</div></div>");
  } else if (type === "approval_confirmation") {
    el.innerHTML = `<div class="t">📝 出差申请待确认</div><table>
      <tr><td>目的地</td><td>${e(data.destination)}</td></tr>
      <tr><td>日期</td><td>${e(data.date)}</td></tr>
      <tr><td>预算</td><td>${e(data.budget)}</td></tr>
      <tr><td>事由</td><td>${e(data.reason)}</td></tr>
      <tr><td>确认编号</td><td>${e(data.confirmationId)}</td></tr>
      <tr><td>状态</td><td>${e(data.status)}</td></tr></table>
      <div class="kv"><div>请在 ${e(data.expiresInSeconds)} 秒内核对并确认；修改参数后需重新确认。</div></div>
      <button class="order" data-confirmation-id="${e(data.confirmationId)}">确认提交</button>`;
    const confirmBtn = el.querySelector("button[data-confirmation-id]");
    confirmBtn.addEventListener("click", () => {
      if (es || confirmBtn.disabled) return;
      $("input").value = "确认 " + confirmBtn.dataset.confirmationId;
      confirmBtn.disabled = true;
      confirmBtn.textContent = "等待确认结果…";
      send();
    });
  } else if (type === "approval") {
    el.innerHTML = `<div class="t">📋 出差申请单</div><table>
      <tr><td>申请单号</td><td>${e(data.applyId)}</td></tr>
      <tr><td>目的地</td><td>${e(data.destination)}</td></tr>
      <tr><td>日期</td><td>${e(data.date)}</td></tr>
      <tr><td>预算</td><td>${e(data.budget)}</td></tr>
      <tr><td>事由</td><td>${e(data.reason)}</td></tr>
      <tr><td>状态</td><td class="ok">${e(data.status)}</td></tr>
      <tr><td>SLA</td><td>${e(data.sla)}</td></tr></table>`;
  } else if (type === "kb") {
    const hits = rows(data.hits, h => `<div><b>${e(h.sectionTitle || h.idx)}</b>
      <div>${e(h.excerpt || h.text)}</div>
      ${h.sourceLocator ? `<div class="src">${e(h.sourceLocator)} · 生效日期 ${e(h.effectiveFrom)}</div>` : ""}</div>`);
    el.innerHTML = `<div class="t">📚 知识库命中 · 租户 ${e(data.tenant)}</div>` +
      (hits || `<div>未找到当前有效的政策依据。</div>`);
  } else {
    el.textContent = JSON.stringify(data);
  }
  parent.appendChild(el);
  chat.scrollTop = chat.scrollHeight;
}
function escapeHtml(s) { const d = document.createElement("div"); d.textContent = s; return d.innerHTML; }

// ---------- 思考链渲染 ----------
function renderThinking() {
  const box = $("thinking");
  $("thinkHint").style.display = taskNodes.size ? "none" : "block";
  box.innerHTML = "";
  [...taskNodes.values()].forEach(n => {
    const el = document.createElement("div");
    el.className = "tnode " + n.status;
    el.style.setProperty("--lv", n.level);
    const icon = n.status === "PENDING" ? "⏸" : n.status === "DOING" ? "▶" : n.status === "DONE" ? "✓" : "✗";
    el.innerHTML = `<div class="head"><span class="status">${icon} ${escapeHtml(n.status)}</span>
      <span class="name">${escapeHtml(n.agentName)}</span><span class="lbl">${escapeHtml(n.label)}</span>
      <span class="time">${n.endMs ? Math.round(n.endMs - n.startMs) + "ms" : "…"}</span></div>`;
    if (n.toolInput || n.output) {
      const io = document.createElement("div");
      io.className = "io";
      let txt = "";
      if (n.toolInput) txt += "▸ 输入 " + n.toolInput + "\n";
      if (n.output) txt += "▸ 输出 " + n.output.slice(0, 400);
      io.textContent = txt;
      el.appendChild(io);
    }
    box.appendChild(el);
  });
}

// 让 DOING 节点的耗时动起来
setInterval(() => {
  document.querySelectorAll(".tnode.DOING .time").forEach(el => {
    el.textContent = "…";
  });
}, 300);

// ---------- 右侧 tab 切换 ----------
function switchTab(tabName) {
  document.querySelectorAll(".right .tabs button").forEach(x => x.classList.toggle("active", x.dataset.tab === tabName));
  ["think","trace","flame","flow","prompt","memory"].forEach(t => {
    $("panel-" + t).style.display = (tabName === t) ? "block" : "none";
  });
  if (tabName === "memory") loadMemory();
  if (tabName === "flame" && lastFlameTrace) drawFlame(lastFlameTrace);
}
document.querySelectorAll(".right .tabs button").forEach(b => {
  b.addEventListener("click", () => switchTab(b.dataset.tab));
});

// ---------- Trace / 火焰图 / 流程图 / Prompt / 记忆 ----------
function onMeta(d) {
  const lane = d.lane === "fast"
    ? "<span class='lane-fast'>快车道 · 规则引擎直接路由</span>"
    : "<span class='lane-slow'>慢车道 · 意图识别智能体（显式推理两段式）</span>";
  $("traceMeta").innerHTML = `<b>意图识别与调度决策</b><br>${lane}<br>
    意图：<code>${escapeHtml((d.intents || []).join(" / "))}</code>　置信度：${escapeHtml(d.confidence)}<br>
    调度：${(d.targets || []).map(t => `<code>${escapeHtml(t.agentName)}</code>(${escapeHtml(t.mode)})`).join("，")}<br>
    改写 query：<code>${escapeHtml(d.rewrittenQuery || "")}</code><br>
    推理过程：${escapeHtml(d.reasoning || "")}`;
}

function resetPanels() {
  lastTraceId = null;
  lastFlameTrace = null;
  const flame = $("flame");
  flame.width = flame.width;
  taskNodes = new Map();
  renderThinking();
  $("thinking").innerHTML = "";
  $("traceMeta").textContent = "发送问题后显示本轮意图与调度。";
  $("traceDetail").innerHTML = "";
  $("promptList").innerHTML = "";
  $("memView").innerHTML = "";
  $("flameTip").style.display = "none";
  $("flowSrc").textContent = "";
  $("flowSvg").innerHTML = "";
}

function loadDebugPanels() { if (lastTraceId) loadTrace(lastTraceId); }
function loadTrace(tid) {
  // Trace 详情
  fetch(debugUrl(`trace/${encodeURIComponent(tid)}`)).then(r => r.json()).then(t => {
    if (tid !== lastTraceId) return;
    const spans = t.spans || [];
    let html = `<div class="meta"><b>Trace ${escapeHtml(t.traceId)}</b><br>
      lane=${escapeHtml(t.lane)}　总耗时=${Math.round(t.durationMs)}ms　span 数=${spans.length}<br>
      Token：输入 ${escapeHtml(t.totalInputTokens)} / 输出 ${escapeHtml(t.totalOutputTokens)}</div>`;
    spans.sort((a,b) => a.startMs - b.startMs);
    html += spans.map(s => `<div class="tnode ${s.status === "OK" ? "DONE" : "FAILED"}" style="--lv:${s.type === "TOOL" ? 2 : s.type === "LLM" ? 2 : s.type === "AGENT" ? 1 : 0}">
      <div class="head"><span class="status">[${escapeHtml(s.type)}]</span><span class="name">${escapeHtml(s.name)}</span>
      <span class="time">${s.startMs | 0}ms → ${s.endMs | 0}ms（${s.durationMs.toFixed(0)}ms）${s.inputTokens ? `　tok ${escapeHtml(s.inputTokens)}/${escapeHtml(s.outputTokens)}` : ""}</span></div>
      ${(s.input || s.output) ? `<div class="io">${s.input ? "in: " + escapeHtml(s.input.slice(0,150)) + "\n" : ""}${s.output ? "out: " + escapeHtml(s.output.slice(0,150)) : ""}</div>` : ""}
      </div>`).join("");
    $("traceDetail").innerHTML = html;
    drawFlame(t);
  });
  // 流程图
  fetch(debugUrl(`trace/${encodeURIComponent(tid)}/flow`)).then(r => r.json()).then(j => {
    if (tid !== lastTraceId) return;
    $("flowSrc").textContent = j.mermaid;
    try {
      if (window.mermaid) {
        mermaid.render("flowG", j.mermaid).then(r2 => {
          if (tid === lastTraceId) $("flowSvg").innerHTML = r2.svg;
        });
      }
    } catch (e) { /* 保留源码显示 */ }
  });
  // Prompt 快照
  fetch(debugUrl(`prompts/${encodeURIComponent(tid)}`)).then(r => r.json()).then(arr => {
    if (tid !== lastTraceId) return;
    $("promptList").innerHTML = (arr || []).map(p =>
      `<div class="tnode DONE" style="--lv:0"><div class="head"><span class="name">${escapeHtml(p.agentKey)}</span>
       <span class="lbl">stage=${escapeHtml(p.stage)} · ${new Date(p.ts).toLocaleTimeString()}</span></div>
       <div class="io" style="max-height:220px">${escapeHtml(p.prompt)}</div></div>`).join("") || "<div class='empty'>无快照</div>";
  });
}

function loadMemory(session = curSession) {
  const tenant = tenantSelect.value;
  if (!session) {
    fetch(debugUrl("sessions")).then(r => r.json()).then(arr => {
      if (tenant !== tenantSelect.value || curSession) return;
      if (arr && arr.length && arr[0].sessionId) loadMemory(arr[0].sessionId);
      else $("memView").innerHTML = "<div class='empty'>尚无会话，请先发送一条消息</div>"; return;
    });
    return;
  }
  fetch(debugUrl(`memory/${encodeURIComponent(session)}`)).then(r => r.json()).then(m => {
    if (tenant !== tenantSelect.value || (curSession && curSession !== session)) return;
    let html = "";
    if (m.session) {
      const tr = m.session.trip;
      html += `<div class="meta"><b>会话管理表</b><br>sessionId=${escapeHtml(m.session.sessionId)}　userId=${escapeHtml(m.session.userId)}　tenant=${escapeHtml(m.session.tenantId)}<br>
        阶段状态机：<b>${escapeHtml(tr.stage)}</b>　槽位：出发=${escapeHtml(tr.departure || "-")} 到达=${escapeHtml(tr.destination || "-")} 日期=${escapeHtml(tr.date || "-")} 预算=${escapeHtml(tr.budget || "-")}</div>`;
    }
    html += `<div class="tnode DONE" style="--lv:0"><div class="head"><span class="name">对话记录表（精简 QA 对）</span></div>
      <div class="io" style="max-height:160px">${(m.turns || []).map(t => `[${escapeHtml(t.intent)}] ${escapeHtml(t.query)} ⇒ ${escapeHtml((t.answer||"").slice(0,120))}`).join("\n") || "空"}</div></div>`;
    html += `<div class="tnode DONE" style="--lv:0"><div class="head"><span class="name">消息存储表（详细记录，含卡片）</span></div>
      <div class="io" style="max-height:200px">${(m.messages || []).map(x => `${escapeHtml(x.role)}(${escapeHtml(x.agent)}): ${escapeHtml((x.text||"").slice(0,120))}${(x.cards || []).length ? " +卡片x" + x.cards.length : ""}`).join("\n") || "空"}</div></div>`;
    $("memView").innerHTML = html;
  });
}

// ---------- 演示直链：?q=... 预填输入框 ----------
const params = new URLSearchParams(location.search);
const autoQ = params.get("q");
const autoTab = params.get("tab");
const autoTrace = params.get("trace");
window.addEventListener("load", async () => {
  if (autoQ && !$("input").value) $("input").value = autoQ;
  await loadHistory();
  if (autoTrace) { lastTraceId = autoTrace; loadTrace(autoTrace); }
  if (autoTab) switchTab(autoTab);
});
