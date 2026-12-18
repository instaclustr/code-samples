const state = {
  mode: "vector",
  holdMs: 5000,
  showGroundTruth: true,
  selectedArticleId: null,
  articles: new Map(),
  groundTruth: new Map(),
  decisions: new Map(),
  decisionsLlm: new Map(),
  decisionsQdrant: new Map(),
  decisionsPgvector: new Map(),
  decisionsOpenSearch: new Map(),
  breakingAlerts: new Map(),
  briefs: new Map(),           // AI breaking briefs (news-breaking-summaries)
  breakingLlmAlerts: new Map(),
  breakingQdrantAlerts: new Map(),
  breakingPgvectorAlerts: new Map(),
  breakingOpenSearchAlerts: new Map(),
  categoriesByArticle: new Map(),
  metrics: null,
  metricsLlm: null,
  metricsQdrant: null,
  metricsPgvector: null,
  metricsOpenSearch: null,
  vectorBackend: null,
  backendHealth: null,
  runStatus: null,
  // Keyed DOM elements so cards move smoothly between lanes without rebuilding
  tokenEls: new Map(),
  tokenStage: new Map(), // articleId -> 1 | 2 | 3
  arrivedAt: new Map(),  // articleId -> Date.now() for live SSE arrivals only
  pendingTimers: new Map(),
};

const els = {
  connDot: document.getElementById("conn-dot"),
  runStatusPill: document.getElementById("run-status-pill"),
  backendPill: document.getElementById("backend-pill"),
  tracePill: document.getElementById("trace-pill"),
  runBtnStart: document.getElementById("btn-run-start"),
  runBtnPause: document.getElementById("btn-run-pause"),
  runBtnStop: document.getElementById("btn-run-stop"),
  runBtnReset: document.getElementById("btn-run-reset"),
  backendSelect: document.getElementById("backend-select"),
  modeSelect: document.getElementById("mode-select"),
  holdSelect: document.getElementById("hold-select"),
  toggleTruth: document.getElementById("toggle-truth"),
  btnClear: document.getElementById("btn-clear"),
  kpiArticles: document.getElementById("kpi-articles"),
  kpiPrecision: document.getElementById("kpi-precision"),
  kpiRecall: document.getElementById("kpi-recall"),
  kpiF1: document.getElementById("kpi-f1"),
  kpiMatrix: document.getElementById("kpi-matrix"),
  kpiLlmAb: document.getElementById("kpi-llm-ab"),
  countStage1: document.getElementById("count-stage-1"),
  countStage2: document.getElementById("count-stage-2"),
  countStage3: document.getElementById("count-stage-3"),
  breakingPill: document.getElementById("breaking-pill"),
  laneGenerated: document.getElementById("lane-generated"),
  laneClassified: document.getElementById("lane-classified"),
  laneBreaking: document.getElementById("lane-breaking"),
  briefPanel: document.getElementById("brief-panel"),
  briefList: document.getElementById("brief-list"),
  inspector: document.getElementById("inspector"),
};

function activeDecisions() {
  if (state.mode === "llm") return state.decisionsLlm;
  if (state.mode === "qdrant") return state.decisionsQdrant;
  if (state.mode === "pgvector") return state.decisionsPgvector;
  if (state.mode === "opensearch") return state.decisionsOpenSearch;
  return state.decisions;
}

function activeBreaking() {
  if (state.mode === "llm") return state.breakingLlmAlerts;
  if (state.mode === "qdrant") return state.breakingQdrantAlerts;
  if (state.mode === "pgvector") return state.breakingPgvectorAlerts;
  if (state.mode === "opensearch") return state.breakingOpenSearchAlerts;
  return state.breakingAlerts;
}

function activeMetrics() {
  if (state.mode === "llm") return state.metricsLlm;
  if (state.mode === "qdrant") return state.metricsQdrant;
  if (state.mode === "pgvector") return state.metricsPgvector;
  if (state.mode === "opensearch") return state.metricsOpenSearch;
  return state.metrics;
}

function esc(str) {
  return String(str ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function fmtPct(v) {
  if (v == null || Number.isNaN(v)) return "—";
  return `${(v * 100).toFixed(1)}%`;
}

function fmtTime(ms) {
  if (!ms) return "";
  return new Date(ms).toLocaleTimeString([], { hour12: false });
}

function computeStage(articleId) {
  if (activeBreaking().has(articleId)) return 3;
  if (activeDecisions().has(articleId)) return 2;
  return 1;
}

function laneForStage(stage) {
  if (stage === 3) return els.laneBreaking;
  if (stage === 2) return els.laneClassified;
  return els.laneGenerated;
}

function renderRunStatus() {
  const rs = state.runStatus;
  const seen = state.articles.size;
  updateRunButtons();
  els.runStatusPill.classList.remove("idle", "live", "paused", "stopped", "finished");
  if (!rs) {
    els.runStatusPill.classList.add("idle");
    els.runStatusPill.textContent = seen > 0 ? `LOADED · ${seen} articles` : "IDLE";
    return;
  }
  if (rs.status === "RUNNING") {
    els.runStatusPill.classList.add("live");
    els.runStatusPill.textContent = `LIVE · ${seen} / ${rs.expectedArticles} articles`;
  } else if (rs.status === "FINISHED") {
    const total = rs.publishedArticles || seen;
    els.runStatusPill.classList.add("finished");
    els.runStatusPill.textContent = `FINISHED · ${total} / ${rs.expectedArticles} articles`;
  } else if (rs.status === "PAUSED") {
    els.runStatusPill.classList.add("paused");
    els.runStatusPill.textContent = `PAUSED · ${seen} / ${rs.expectedArticles} articles`;
  } else if (rs.status === "STOPPED") {
    els.runStatusPill.classList.add("stopped");
    els.runStatusPill.textContent = `STOPPED · ${seen} / ${rs.expectedArticles} articles`;
  } else {
    els.runStatusPill.classList.add("idle");
    els.runStatusPill.textContent = rs.status;
  }
}

function renderMetrics() {
  const m = activeMetrics();
  const v = state.metrics;
  const l = state.metricsLlm;
  const q = state.metricsQdrant;
  const p = state.metricsPgvector;
  const o = state.metricsOpenSearch;
  const topicNames = {
    vector: "news-breaking",
    llm: "news-breaking-llm",
    qdrant: "news-breaking-qdrant",
    pgvector: "news-breaking-pgvector",
    opensearch: "news-breaking-opensearch",
  };
  els.breakingPill.textContent = topicNames[state.mode] || "news-breaking";

  const hasSideBySide = (state.vectorBackend?.id === "all")
    || state.decisionsQdrant.size > 0
    || state.decisionsPgvector.size > 0
    || state.decisionsOpenSearch.size > 0;
  if (hasSideBySide) {
    const rTxt = v ? fmtPct(v.f1) : "—";
    const qTxt = q ? fmtPct(q.f1) : "—";
    const pTxt = p ? fmtPct(p.f1) : "—";
    const oTxt = o ? fmtPct(o.f1) : "—";
    els.kpiLlmAb.textContent = `RocksDB ${rTxt} · Qdrant ${qTxt} · pgvec ${pTxt} · OS ${oTxt}`;
  } else if (v && l && l.articlesSeen > 0 && (v.tp + v.fp + l.tp + l.fp) > 0) {
    els.kpiLlmAb.textContent = `Vector F1 ${fmtPct(v.f1)} · LLM F1 ${fmtPct(l.f1)}`;
  } else {
    els.kpiLlmAb.textContent = "Waiting for run…";
  }

  if (!m || m.articlesSeen === 0) {
    els.kpiArticles.textContent = String(state.articles.size);
    els.kpiPrecision.textContent = "—";
    els.kpiRecall.textContent = "—";
    els.kpiF1.textContent = "—";
    els.kpiMatrix.textContent = "TP 0 · FP 0 · FN 0 · TN 0";
    return;
  }
  els.kpiArticles.textContent = String(Math.max(state.articles.size, m.articlesSeen));
  els.kpiPrecision.textContent = fmtPct(m.precision);
  els.kpiRecall.textContent = fmtPct(m.recall);
  els.kpiF1.textContent = fmtPct(m.f1);
  els.kpiMatrix.textContent = `TP ${m.tp} · FP ${m.fp} · FN ${m.fn} · TN ${m.tn}`;
}

function updateCounts() {
  let c1 = 0, c2 = 0, c3 = 0;
  state.tokenStage.forEach((s) => {
    if (s === 1) c1++;
    else if (s === 2) c2++;
    else if (s === 3) c3++;
  });
  els.countStage1.textContent = String(c1);
  els.countStage2.textContent = String(c2);
  els.countStage3.textContent = String(c3);
}

function updateTokenContent(el, articleId, stage) {
  const item = state.articles.get(articleId);
  if (!item) return;
  const truth = state.groundTruth.get(articleId);
  const dec = activeDecisions().get(articleId);
  const alert = activeBreaking().get(articleId);
  const cats = state.categoriesByArticle.get(articleId) || item.categories || [];

  el.classList.toggle("selected", state.selectedArticleId === articleId);
  el.classList.toggle("truth-breaking", Boolean(state.showGroundTruth && truth?.breaking));
  el.classList.toggle("stage-breaking", stage === 3);

  // "Classifying…" while the story is still in Stage 1: either the decision hasn't arrived yet,
  // or the story is being held in the Generated lane for the configured hold time.
  const isClassifying = stage === 1 && (!dec || state.pendingTimers.has(articleId));
  el.classList.toggle("classifying", isClassifying);

  const badges = [];
  if (isClassifying) {
    badges.push(`<span class="badge badge-classifying">classifying…</span>`);
  }
  if (state.showGroundTruth && truth) {
    if (stage === 3) {
      badges.push(truth.breaking
        ? `<span class="badge badge-stored">TP (${esc(truth.storyId)})</span>`
        : `<span class="badge badge-truth-breaking">FALSE POSITIVE</span>`);
    } else if (truth.breaking) {
      badges.push(`<span class="badge badge-truth-breaking">TRUTH: ${esc(truth.storyId)}</span>`);
    }
  }
  if (dec && stage >= 2) {
    badges.push(`<span class="badge badge-stored">sim ${dec.bestSimilarity.toFixed(2)} · c${dec.clusterSize}/${dec.minClusterSize}</span>`);
  }
  if (alert && stage === 3) {
    const isRetro = dec && dec.outcome !== "BREAKING_DETECTED";
    badges.push(isRetro
      ? `<span class="badge badge-retro">RETROACTIVE</span>`
      : `<span class="badge badge-detected">TRIGGERED</span>`);
  }
  cats.forEach((c) => badges.push(`<span class="badge badge-cat">news.${esc(c)}</span>`));

  el.innerHTML = `
    <div class="token-top">
      <span class="mono">${esc(articleId)}</span>
      <span>${fmtTime(item.publishedAtEpochMs)}</span>
    </div>
    <div class="token-title">${esc(item.headline)}</div>
    <div class="badges">${badges.join("")}</div>
  `;
}

function upsertToken(articleId, animate = true) {
  if (!state.articles.has(articleId)) return;
  let targetStage = computeStage(articleId);

  // Hold live stories in Stage 1 ("Generated") for state.holdMs so viewers see them before they slide
  if (animate && targetStage > 1 && state.holdMs > 0) {
    const arrived = state.arrivedAt.get(articleId);
    if (arrived != null) {
      const remaining = state.holdMs - (Date.now() - arrived);
      if (remaining > 0) {
        targetStage = 1;
        if (!state.pendingTimers.has(articleId)) {
          const timer = setTimeout(() => {
            state.pendingTimers.delete(articleId);
            upsertToken(articleId, true);
          }, remaining);
          state.pendingTimers.set(articleId, timer);
        }
      }
    }
  }

  const prevStage = state.tokenStage.get(articleId);
  let el = state.tokenEls.get(articleId);

  if (!el) {
    el = document.createElement("div");
    el.className = "token";
    el.dataset.id = articleId;
    el.addEventListener("click", () => {
      state.selectedArticleId = state.selectedArticleId === articleId ? null : articleId;
      state.tokenEls.forEach((node, id) => {
        node.classList.toggle("selected", state.selectedArticleId === id);
      });
      renderInspector();
    });
    state.tokenEls.set(articleId, el);
  }

  updateTokenContent(el, articleId, targetStage);

  if (prevStage !== targetStage) {
    const lane = laneForStage(targetStage);
    lane.prepend(el);
    state.tokenStage.set(articleId, targetStage);
    if (animate) {
      el.classList.remove("enter-slide", "promote-pulse");
      void el.offsetWidth; // trigger reflow for CSS animation
      el.classList.add(targetStage === 3 ? "promote-pulse" : "enter-slide");
    }
    updateCounts();
  }

  if (state.selectedArticleId === articleId) {
    renderInspector();
  }
}

function refreshAllTokens(animate = false) {
  els.laneGenerated.innerHTML = "";
  els.laneClassified.innerHTML = "";
  els.laneBreaking.innerHTML = "";
  state.tokenStage.clear();
  state.articles.forEach((_, id) => upsertToken(id, animate));
  updateCounts();
  renderInspector();
}

function renderInspector() {
  const id = state.selectedArticleId;
  if (!id || !state.articles.has(id)) {
    els.inspector.innerHTML = `<div class="inspector-empty">Click any story card above to inspect its full text, routed categories, cosine similarity, and decision steps.</div>`;
    return;
  }
  const item = state.articles.get(id);
  const truth = state.groundTruth.get(id);
  const dec = activeDecisions().get(id);
  const stepsHtml = dec?.steps?.length
    ? `<ul class="steps-list">${dec.steps.map((s) => `<li>${esc(s)}</li>`).join("")}</ul>`
    : `<div style="color:var(--muted)">Waiting for Kafka Streams decision trace…</div>`;
  const llmHtml = state.mode === "llm" && dec?.llmReason && !dec.llmReason.startsWith("Not evaluated")
    ? `<div class="llm-verdict"><strong>LLM verdict:</strong> ${esc(dec.llmReason)}</div>`
    : "";
  const truthLine = state.showGroundTruth && truth
    ? `<div style="margin-top:6px;color:var(--amber);font-size:11.5px;">Ground truth: ${truth.breaking ? `BREAKING (${esc(truth.storyId)} — ${esc(truth.storySummary)})` : "Background"}</div>`
    : "";

  els.inspector.innerHTML = `
    <div class="inspector-grid">
      <div>
        <div class="mono" style="font-size:11px;color:var(--muted)">${esc(id)} · ${fmtTime(item.publishedAtEpochMs)}</div>
        <div style="font-size:14px;font-weight:700;margin:4px 0 6px">${esc(item.headline)}</div>
        <div style="color:#c2ceec;line-height:1.45">${esc(item.article)}</div>
        ${truthLine}
      </div>
      <div>
        <div style="font-size:11px;text-transform:uppercase;letter-spacing:0.04em;color:var(--muted);margin-bottom:4px;">Decision Steps (${state.mode === "llm" ? "Vector + LLM" : "Vector-only"})</div>
        ${stepsHtml}
        ${llmHtml}
      </div>
    </div>
  `;
}

// Detector views depend on the backend: single-backend runs write only news-breaking / news-breaking-llm,
// and All 4 writes one breaking topic per backend (with no LLM detector).
const DETECTOR_VIEW_OPTIONS = {
  single: [
    { value: "vector", label: "Primary (news-breaking)" },
    { value: "llm", label: "Vector + LLM verify (news-breaking-llm)" },
  ],
  all: [
    { value: "vector", label: "RocksDB (news-breaking)" },
    { value: "qdrant", label: "Qdrant (news-breaking-qdrant)" },
    { value: "pgvector", label: "pgvector (news-breaking-pgvector)" },
    { value: "opensearch", label: "OpenSearch (news-breaking-opensearch)" },
  ],
};

// Rebuilds the Detector view dropdown so only views with data for the active backend can be chosen.
function syncDetectorViewOptions() {
  const backend = state.vectorBackend?.id || els.backendSelect?.value || "rocksdb";
  const options = backend === "all" ? DETECTOR_VIEW_OPTIONS.all : DETECTOR_VIEW_OPTIONS.single;
  if (!options.some((o) => o.value === state.mode)) state.mode = "vector";
  els.modeSelect.innerHTML = "";
  for (const o of options) {
    const opt = document.createElement("option");
    opt.value = o.value;
    opt.textContent = o.label;
    els.modeSelect.appendChild(opt);
  }
  els.modeSelect.value = state.mode;
}

// Shows which window storage/search backend the detectors are using (from /api/state).
function applyVectorBackend(info) {
  if (!info) return;
  state.vectorBackend = info;
  els.tracePill.textContent = `news.<category> + ${info.label} window`;
  if (els.backendSelect) els.backendSelect.value = info.id;
  syncDetectorViewOptions();
  renderBackendHealth();
}

function applyBackendHealth(health) {
  if (!health) return;
  state.backendHealth = health;
  renderBackendHealth();
}

function renderBackendHealth() {
  const info = state.vectorBackend;
  const health = state.backendHealth;
  if (!info) return;

  if (els.backendSelect && health) {
    const ids = ["rocksdb", "qdrant", "pgvector", "opensearch"];
    const baseLabels = {
      rocksdb: "RocksDB (exact)",
      qdrant: "Qdrant",
      pgvector: "PostgreSQL + pgvector",
      opensearch: "OpenSearch",
    };
    let okCount = 0;
    for (const id of ids) {
      const h = health[id];
      if (h?.ok) okCount++;
      const opt = els.backendSelect.querySelector(`option[value="${id}"]`);
      if (opt && h) opt.textContent = `${baseLabels[id]} ${h.ok ? "✓" : "✗ (down)"}`;
    }
    const allOpt = els.backendSelect.querySelector('option[value="all"]');
    if (allOpt) allOpt.textContent = `All 4 (side-by-side) — ${okCount}/4 ready`;
  }

  els.backendPill.classList.remove("health-ok", "health-down");
  if (!health) {
    els.backendPill.textContent = `Vector store: ${info.label}`;
    els.backendPill.title = `Window storage and similarity search backend (VECTOR_BACKEND=${info.id})`;
    return;
  }

  const required = info.id === "all" ? ["rocksdb", "qdrant", "pgvector", "opensearch"] : [info.id];
  const failing = required.map((id) => health[id]).filter((h) => h && !h.ok);
  const allLines = ["rocksdb", "qdrant", "pgvector", "opensearch"]
    .map((id) => health[id])
    .filter(Boolean)
    .map((h) => `${h.ok ? "✓" : "✗"} ${h.label}: ${h.detail}`)
    .join("\n");

  if (failing.length === 0) {
    els.backendPill.classList.add("health-ok");
    els.backendPill.textContent = `● Vector store: ${info.label}`;
  } else {
    els.backendPill.classList.add("health-down");
    const names = failing.map((h) => h.label).join(", ");
    els.backendPill.textContent = `● Vector store: ${info.label} (${names} down)`;
  }
  els.backendPill.title = `${allLines}\n\nClick to re-check backend health`;
}

async function refreshBackendHealth() {
  try {
    const res = await fetch("/api/backends/health");
    if (res.ok) applyBackendHealth(await res.json());
  } catch { /* ignore */ }
}

if (els.backendPill) {
  els.backendPill.addEventListener("click", refreshBackendHealth);
}

// AI Breaking Briefs: one card per detected cluster, newest first. A higher version replaces an older brief.
function ingestBrief(brief) {
  const existing = state.briefs.get(brief.briefId);
  if (!existing || brief.version >= existing.version) state.briefs.set(brief.briefId, brief);
}

function renderBriefs() {
  const all = [...state.briefs.values()]
    .sort((a, b) => b.generatedAtEpochMs - a.generatedAtEpochMs);
  els.briefPanel.classList.toggle("hidden", all.length === 0);
  els.briefList.innerHTML = all.map((b) => {
    const headlines = b.sourceHeadlines || [];
    const n = headlines.length;
    const when = new Date(b.generatedAtEpochMs).toLocaleTimeString();
    return `<article class="brief-card">
      <div class="brief-meta">Synthesised from ${n} report${n === 1 ? "" : "s"} · ${esc(when)}</div>
      <h3 class="brief-headline">${esc(b.headline)}</h3>
      <p class="brief-summary">${esc(b.summary)}</p>
      <details class="brief-sources"><summary>Source headlines</summary>
        <ul>${headlines.map((h) => `<li>${esc(h)}</li>`).join("")}</ul>
      </details>
    </article>`;
  }).join("");
}

async function loadInitialState() {
  const res = await fetch("/api/state");
  const data = await res.json();
  applyVectorBackend(data.vectorBackend);
  applyBackendHealth(data.backendHealth);

  state.articles.clear();
  (data.articles || []).forEach((a) => state.articles.set(a.articleId, a));

  state.groundTruth.clear();
  Object.entries(data.groundTruth || {}).forEach(([k, v]) => state.groundTruth.set(k, v));

  state.decisions.clear();
  Object.values(data.decisions || {}).forEach((d) => state.decisions.set(d.articleId, d));

  state.decisionsLlm.clear();
  Object.values(data.decisionsLlm || {}).forEach((d) => state.decisionsLlm.set(d.articleId, d));

  state.decisionsQdrant.clear();
  Object.values(data.decisionsQdrant || {}).forEach((d) => state.decisionsQdrant.set(d.articleId, d));

  state.decisionsPgvector.clear();
  Object.values(data.decisionsPgvector || {}).forEach((d) => state.decisionsPgvector.set(d.articleId, d));

  state.decisionsOpenSearch.clear();
  Object.values(data.decisionsOpenSearch || {}).forEach((d) => state.decisionsOpenSearch.set(d.articleId, d));

  state.breakingAlerts.clear();
  Object.values(data.breakingAlerts || {}).forEach((a) => state.breakingAlerts.set(a.articleId, a));

  state.briefs.clear();
  Object.values(data.briefs || {}).forEach(ingestBrief);
  renderBriefs();

  state.breakingLlmAlerts.clear();
  Object.values(data.breakingLlmAlerts || {}).forEach((a) => state.breakingLlmAlerts.set(a.articleId, a));

  state.breakingQdrantAlerts.clear();
  Object.values(data.breakingQdrantAlerts || {}).forEach((a) => state.breakingQdrantAlerts.set(a.articleId, a));

  state.breakingPgvectorAlerts.clear();
  Object.values(data.breakingPgvectorAlerts || {}).forEach((a) => state.breakingPgvectorAlerts.set(a.articleId, a));

  state.breakingOpenSearchAlerts.clear();
  Object.values(data.breakingOpenSearchAlerts || {}).forEach((a) => state.breakingOpenSearchAlerts.set(a.articleId, a));

  state.categoriesByArticle.clear();
  Object.entries(data.categoriesByArticle || {}).forEach(([id, cats]) => {
    state.categoriesByArticle.set(id, [...cats]);
  });

  state.metrics = data.metrics || null;
  state.metricsLlm = data.metricsLlm || null;
  state.metricsQdrant = data.metricsQdrant || null;
  state.metricsPgvector = data.metricsPgvector || null;
  state.metricsOpenSearch = data.metricsOpenSearch || null;
  state.runStatus = data.runStatus || null;

  renderRunStatus();
  renderMetrics();
  refreshAllTokens(false);
}

function connectSse() {
  const es = new EventSource("/events");
  es.onopen = () => els.connDot.classList.add("connected");
  es.onerror = () => els.connDot.classList.remove("connected");

  es.addEventListener("article", (e) => {
    const item = JSON.parse(e.data);
    state.articles.set(item.articleId, item);
    if (!state.arrivedAt.has(item.articleId)) {
      state.arrivedAt.set(item.articleId, Date.now());
    }
    renderRunStatus();
    renderMetrics();
    upsertToken(item.articleId, true);
  });

  es.addEventListener("groundTruth", (e) => {
    const gt = JSON.parse(e.data);
    state.groundTruth.set(gt.articleId, gt);
    upsertToken(gt.articleId, false);
  });

  es.addEventListener("decision", (e) => {
    const d = JSON.parse(e.data);
    state.decisions.set(d.articleId, d);
    if (state.mode === "vector") upsertToken(d.articleId, true);
  });

  es.addEventListener("decisionLlm", (e) => {
    const d = JSON.parse(e.data);
    state.decisionsLlm.set(d.articleId, d);
    if (state.mode === "llm") upsertToken(d.articleId, true);
  });

  es.addEventListener("breaking", (e) => {
    const a = JSON.parse(e.data);
    state.breakingAlerts.set(a.articleId, a);
    if (state.mode === "vector") upsertToken(a.articleId, true);
  });

  es.addEventListener("breakingLlm", (e) => {
    const a = JSON.parse(e.data);
    state.breakingLlmAlerts.set(a.articleId, a);
    if (state.mode === "llm") upsertToken(a.articleId, true);
  });

  es.addEventListener("routed", (e) => {
    const r = JSON.parse(e.data);
    const cats = state.categoriesByArticle.get(r.articleId) || [];
    if (!cats.includes(r.category)) {
      cats.push(r.category);
      state.categoriesByArticle.set(r.articleId, cats);
      upsertToken(r.articleId, false);
    }
  });

  es.addEventListener("metrics", (e) => {
    state.metrics = JSON.parse(e.data);
    renderMetrics();
  });

  es.addEventListener("metricsLlm", (e) => {
    state.metricsLlm = JSON.parse(e.data);
    renderMetrics();
  });

  es.addEventListener("decisionQdrant", (e) => {
    const d = JSON.parse(e.data);
    state.decisionsQdrant.set(d.articleId, d);
    if (state.mode === "qdrant") upsertToken(d.articleId, true);
    renderMetrics();
  });

  es.addEventListener("decisionPgvector", (e) => {
    const d = JSON.parse(e.data);
    state.decisionsPgvector.set(d.articleId, d);
    if (state.mode === "pgvector") upsertToken(d.articleId, true);
    renderMetrics();
  });

  es.addEventListener("decisionOpenSearch", (e) => {
    const d = JSON.parse(e.data);
    state.decisionsOpenSearch.set(d.articleId, d);
    if (state.mode === "opensearch") upsertToken(d.articleId, true);
    renderMetrics();
  });

  es.addEventListener("breakingQdrant", (e) => {
    const a = JSON.parse(e.data);
    state.breakingQdrantAlerts.set(a.articleId, a);
    if (state.mode === "qdrant") upsertToken(a.articleId, true);
  });

  es.addEventListener("breakingPgvector", (e) => {
    const a = JSON.parse(e.data);
    state.breakingPgvectorAlerts.set(a.articleId, a);
    if (state.mode === "pgvector") upsertToken(a.articleId, true);
  });

  es.addEventListener("breakingOpenSearch", (e) => {
    const a = JSON.parse(e.data);
    state.breakingOpenSearchAlerts.set(a.articleId, a);
    if (state.mode === "opensearch") upsertToken(a.articleId, true);
  });

  es.addEventListener("metricsQdrant", (e) => {
    state.metricsQdrant = JSON.parse(e.data);
    renderMetrics();
  });

  es.addEventListener("metricsPgvector", (e) => {
    state.metricsPgvector = JSON.parse(e.data);
    renderMetrics();
  });

  es.addEventListener("metricsOpenSearch", (e) => {
    state.metricsOpenSearch = JSON.parse(e.data);
    renderMetrics();
  });

  es.addEventListener("backendChanged", (e) => {
    applyVectorBackend(JSON.parse(e.data));
    renderMetrics();
    refreshAllTokens(false);
  });

  es.addEventListener("runStatus", (e) => {
    state.runStatus = JSON.parse(e.data);
    renderRunStatus();
  });

  es.addEventListener("brief", (e) => {
    ingestBrief(JSON.parse(e.data));
    renderBriefs();
  });

  es.addEventListener("briefsCleared", () => {
    state.briefs.clear();
    renderBriefs();
  });

  es.addEventListener("cleared", () => {
    state.articles.clear();
    state.groundTruth.clear();
    state.decisions.clear();
    state.decisionsLlm.clear();
    state.decisionsQdrant.clear();
    state.decisionsPgvector.clear();
    state.decisionsOpenSearch.clear();
    state.breakingAlerts.clear();
    state.breakingLlmAlerts.clear();
    state.breakingQdrantAlerts.clear();
    state.breakingPgvectorAlerts.clear();
    state.breakingOpenSearchAlerts.clear();
    state.categoriesByArticle.clear();
    state.tokenEls.clear();
    state.tokenStage.clear();
    state.arrivedAt.clear();
    state.pendingTimers.forEach((t) => clearTimeout(t));
    state.pendingTimers.clear();
    state.metrics = null;
    state.metricsLlm = null;
    state.metricsQdrant = null;
    state.metricsPgvector = null;
    state.metricsOpenSearch = null;
    state.runStatus = null;
    state.selectedArticleId = null;
    els.laneGenerated.innerHTML = "";
    els.laneClassified.innerHTML = "";
    els.laneBreaking.innerHTML = "";
    renderRunStatus();
    renderMetrics();
    updateCounts();
    renderInspector();
  });
}

els.modeSelect.addEventListener("change", (e) => {
  state.mode = e.target.value;
  renderMetrics();
  refreshAllTokens(false);
});

els.holdSelect.addEventListener("change", (e) => {
  state.holdMs = Number(e.target.value) || 0;
});

els.toggleTruth.addEventListener("change", (e) => {
  state.showGroundTruth = e.target.checked;
  state.articles.forEach((_, id) => upsertToken(id, false));
  renderInspector();
});

els.btnClear.addEventListener("click", async () => {
  await fetch("/api/clear", { method: "POST" });
});

// ----- Run controls (Start / Pause / Stop) -----
let runBusy = false;

function updateRunButtons() {
  const s = state.runStatus?.status;
  const active = s === "RUNNING" || s === "PAUSED";
  const paused = s === "PAUSED";
  els.runBtnStart.disabled = runBusy || active;
  els.runBtnStart.textContent = runBusy && !active ? "Starting…" : "▶ Start";
  els.runBtnPause.disabled = runBusy || !active;
  els.runBtnPause.innerHTML = paused ? "&#9654; Resume" : "&#10074;&#10074; Pause";
  els.runBtnStop.disabled = runBusy || !active;
  els.runBtnReset.disabled = runBusy;
  els.runBtnReset.textContent = runBusy ? "Resetting…" : "↺ Reset";
  if (els.backendSelect) els.backendSelect.disabled = runBusy || active;
}

els.backendSelect.addEventListener("change", async (e) => {
  const next = e.target.value;
  runBusy = true;
  updateRunButtons();
  try {
    const res = await fetch("/api/backend", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ backend: next }),
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      alert(data.error || "Failed to switch backend");
      if (state.vectorBackend) els.backendSelect.value = state.vectorBackend.id;
    } else {
      applyVectorBackend(data);
      renderMetrics();
      refreshAllTokens(false);
    }
  } catch (err) {
    alert(`Failed to switch backend: ${err}`);
    if (state.vectorBackend) els.backendSelect.value = state.vectorBackend.id;
  } finally {
    runBusy = false;
    updateRunButtons();
  }
});

async function runCommand(action, body) {
  runBusy = true;
  updateRunButtons();
  try {
    const res = await fetch(`/api/run/${action}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: body ? JSON.stringify(body) : undefined,
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) alert(data.error || `Run ${action} failed`);
  } catch (err) {
    alert(`Run ${action} failed: ${err}`);
  } finally {
    runBusy = false;
    updateRunButtons();
  }
}

els.runBtnStart.addEventListener("click", () => runCommand("start", { minutes: 4, articlesPerMinute: 12 }));
els.runBtnPause.addEventListener("click", () => {
  const paused = state.runStatus?.status === "PAUSED";
  runCommand(paused ? "resume" : "pause");
});
els.runBtnStop.addEventListener("click", () => runCommand("stop"));
els.runBtnReset.addEventListener("click", () => {
  const ok = confirm(
    "Reset everything?\n\n" +
    "This stops the generator and both detectors, and permanently deletes all demo topic data " +
    "(articles, ground truth, decisions, routing, breaking alerts and run status). The view is cleared too."
  );
  if (ok) runCommand("reset");
});

loadInitialState().then(connectSse);
