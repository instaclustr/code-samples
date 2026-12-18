const state = {
  mode: "vector", // "vector" | "llm": which detector the decision + breaking columns show
  categories: [],
  articles: new Map(),
  articleOrder: [],
  groundTruth: new Map(),
  decisions: new Map(),        // primary traces (news-detector-trace)
  decisionsLlm: new Map(),     // vector + LLM traces (news-detector-trace-llm)
  decisionsQdrant: new Map(),  // Qdrant side-by-side traces
  decisionsPgvector: new Map(),// pgvector side-by-side traces
  decisionsOpenSearch: new Map(),// OpenSearch side-by-side traces
  breakingAlerts: new Map(),   // primary alerts (news-breaking)
  briefs: new Map(),           // AI breaking briefs (news-breaking-summaries)
  breakingLlmAlerts: new Map(),// vector + LLM alerts (news-breaking-llm)
  breakingQdrantAlerts: new Map(),
  breakingPgvectorAlerts: new Map(),
  breakingOpenSearchAlerts: new Map(),
  routedByCategory: new Map(),
  categoriesByArticle: new Map(),
  metrics: null,               // primary scores
  metricsLlm: null,            // vector + LLM scores
  metricsQdrant: null,         // Qdrant side-by-side scores
  metricsPgvector: null,       // pgvector side-by-side scores
  metricsOpenSearch: null,     // OpenSearch side-by-side scores
  vectorBackend: null,         // { id, label }
  backendHealth: null,         // { rocksdb: {ok, detail}, qdrant: ..., pgvector: ..., opensearch: ... }
  runStatus: null,             // { runId, status: "RUNNING"|"FINISHED", expectedArticles, publishedArticles }
  selectedArticleId: null,
  selectedCategory: null,
  showGroundTruth: true,
};

const els = {
  connDot: document.getElementById("conn-dot"),
  runStatusPill: document.getElementById("run-status-pill"),
  backendPill: document.getElementById("backend-pill"),
  backendLabel: document.getElementById("backend-label"),
  runBtnStart: document.getElementById("btn-run-start"),
  runBtnPause: document.getElementById("btn-run-pause"),
  runBtnStop: document.getElementById("btn-run-stop"),
  runBtnReset: document.getElementById("btn-run-reset"),
  toggleTruth: document.getElementById("toggle-truth"),
  backendSelect: document.getElementById("backend-select"),
  modeSelect: document.getElementById("mode-select"),
  btnClear: document.getElementById("btn-clear"),
  btnClearCat: document.getElementById("btn-clear-cat"),
  kpiArticles: document.getElementById("kpi-articles"),
  kpiPrecision: document.getElementById("kpi-precision"),
  kpiRecall: document.getElementById("kpi-recall"),
  kpiF1: document.getElementById("kpi-f1"),
  kpiMatrix: document.getElementById("kpi-matrix"),
  kpiStories: document.getElementById("kpi-stories"),
  kpiLlmAb: document.getElementById("kpi-llm-ab"),
  countUnsorted: document.getElementById("count-unsorted"),
  countDecisions: document.getElementById("count-decisions"),
  countRouted: document.getElementById("count-routed"),
  countBreaking: document.getElementById("count-breaking"),
  tracePill: document.getElementById("trace-pill"),
  breakingPill: document.getElementById("breaking-pill"),
  feedUnsorted: document.getElementById("feed-unsorted"),
  feedDecisions: document.getElementById("feed-decisions"),
  categoryGrid: document.getElementById("category-grid"),
  categoryDetailTitle: document.getElementById("category-detail-title"),
  categoryDetailList: document.getElementById("category-detail-list"),
  storyScorecard: document.getElementById("story-scorecard"),
  feedBreaking: document.getElementById("feed-breaking"),
  briefPanel: document.getElementById("brief-panel"),
  briefList: document.getElementById("brief-list"),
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

function fmtTime(ms) {
  if (!ms) return "";
  return new Date(ms).toLocaleTimeString([], { hour12: false });
}

function fmtPct(v) {
  if (v == null || Number.isNaN(v)) return "—";
  return `${(v * 100).toFixed(1)}%`;
}

function selectArticle(articleId) {
  state.selectedArticleId = state.selectedArticleId === articleId ? null : articleId;
  renderAll();
}

function renderMetrics() {
  const m = activeMetrics();
  const v = state.metrics;
  const l = state.metricsLlm;
  const q = state.metricsQdrant;
  const p = state.metricsPgvector;
  const o = state.metricsOpenSearch;

  // KPI bar: 4-way backend comparison when in 'all' mode (or any side-by-side backend has data); otherwise Vector vs LLM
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
    els.kpiLlmAb.title =
      `RocksDB: F1 ${rTxt} (TP ${v?.tp ?? 0} FP ${v?.fp ?? 0})\n` +
      `Qdrant: F1 ${qTxt} (TP ${q?.tp ?? 0} FP ${q?.fp ?? 0})\n` +
      `pgvector: F1 ${pTxt} (TP ${p?.tp ?? 0} FP ${p?.fp ?? 0})\n` +
      `OpenSearch: F1 ${oTxt} (TP ${o?.tp ?? 0} FP ${o?.fp ?? 0})`;
  } else if (v && l && l.articlesSeen > 0 && (v.tp + v.fp + l.tp + l.fp) > 0) {
    els.kpiLlmAb.textContent = `Vector F1 ${fmtPct(v.f1)} · LLM F1 ${fmtPct(l.f1)}`;
    els.kpiLlmAb.title = `Vector: P ${fmtPct(v.precision)} R ${fmtPct(v.recall)} FP ${v.fp}\n`
      + `Vector + LLM: P ${fmtPct(l.precision)} R ${fmtPct(l.recall)} FP ${l.fp}`;
  } else {
    els.kpiLlmAb.textContent = "Waiting for run…";
    els.kpiLlmAb.title = "";
  }

  if (!m || m.articlesSeen === 0) {
    els.kpiArticles.textContent = String(state.articles.size);
    els.kpiPrecision.textContent = "—";
    els.kpiRecall.textContent = "—";
    els.kpiF1.textContent = "—";
    els.kpiMatrix.textContent = "TP 0 · FP 0 · FN 0 · TN 0";
    els.kpiStories.textContent = "0 / 0";
    els.storyScorecard.innerHTML = "";
    return;
  }
  els.kpiArticles.textContent = String(Math.max(state.articles.size, m.articlesSeen));
  els.kpiPrecision.textContent = fmtPct(m.precision);
  els.kpiRecall.textContent = fmtPct(m.recall);
  els.kpiF1.textContent = fmtPct(m.f1);
  els.kpiMatrix.textContent = `TP ${m.tp} · FP ${m.fp} · FN ${m.fn} · TN ${m.tn}`;
  els.kpiStories.textContent = `${m.detectedStories} / ${m.totalStories}`;

  if (!state.showGroundTruth || !m.stories || m.stories.length === 0) {
    els.storyScorecard.innerHTML = "";
    return;
  }
  els.storyScorecard.innerHTML = m.stories.map((s) => {
    const statusBadge = s.detected
      ? `<span class="badge badge-stored">DETECTED (${s.latencySeconds != null ? s.latencySeconds.toFixed(1) + "s" : "—"})</span>`
      : `<span class="badge badge-truth-breaking">PENDING / MISSED</span>`;
    return `
      <div class="story-row">
        <div class="story-row-top">
          <strong class="mono">${esc(s.storyId)}</strong>
          <span>${s.detectedCount}/${s.articleCount} articles ${statusBadge}</span>
        </div>
        <div class="story-summary">${esc(s.storySummary)}</div>
      </div>
    `;
  }).join("");
}

function renderUnsorted() {
  const alerts = activeBreaking();
  els.countUnsorted.textContent = String(state.articleOrder.length);
  if (state.articleOrder.length === 0) {
    els.feedUnsorted.innerHTML = `<div class="empty-state">Waiting for articles on <code>news-unsorted</code>…</div>`;
    return;
  }

  const ordered = [...state.articleOrder].reverse();
  els.feedUnsorted.innerHTML = ordered.map((id) => {
    const item = state.articles.get(id);
    if (!item) return "";
    const truth = state.groundTruth.get(id);
    const alert = alerts.get(id);
    const routedCats = state.categoriesByArticle.get(id) || item.categories || [];
    const selected = state.selectedArticleId === id ? "selected" : "";
    const truthClass = state.showGroundTruth && truth?.breaking ? "is-truth-breaking" : "";
    const alertClass = alert ? "is-breaking-alert" : "";

    let truthBadge = "";
    if (state.showGroundTruth && truth) {
      truthBadge = truth.breaking
        ? `<span class="badge badge-truth-breaking">TRUTH: BREAKING (${esc(truth.storyId)})</span>`
        : `<span class="badge badge-truth-normal">TRUTH: Background</span>`;
    }

    const detectedBadge = alert
      ? `<span class="badge badge-detected">DETECTED BREAKING${state.mode === "llm" ? " (LLM)" : ""}</span>`
      : "";

    const catBadges = routedCats
      .map((c) => `<span class="badge badge-cat">news.${esc(c)}</span>`)
      .join("");

    return `
      <div class="card ${selected} ${truthClass} ${alertClass}" data-id="${esc(id)}">
        <div class="card-meta">
          <span class="mono">${esc(id)}</span>
          <span>${fmtTime(item.publishedAtEpochMs)}</span>
        </div>
        <div class="card-headline">${esc(item.headline)}</div>
        <div class="card-snippet">${esc(item.article)}</div>
        <div class="badges">${truthBadge}${detectedBadge}${catBadges}</div>
      </div>
    `;
  }).join("");

  els.feedUnsorted.querySelectorAll(".card").forEach((el) => {
    el.addEventListener("click", () => selectArticle(el.dataset.id));
  });
}

function renderDecisions() {
  const decisions = activeDecisions();
  const order = [...decisions.keys()];
  els.countDecisions.textContent = String(order.length);
  els.tracePill.textContent = state.mode === "llm" ? "news-detector-trace-llm" : "news-detector-trace";

  if (order.length === 0) {
    els.feedDecisions.innerHTML = `<div class="empty-state">Waiting for Kafka Streams ${state.mode === "llm" ? "vector + LLM" : "vector-search"} evaluations…</div>`;
    return;
  }

  let ordered = [...order].reverse();
  if (state.selectedArticleId && decisions.has(state.selectedArticleId)) {
    ordered = [state.selectedArticleId, ...ordered.filter((x) => x !== state.selectedArticleId)];
  }

  els.feedDecisions.innerHTML = ordered.map((id) => {
    const d = decisions.get(id);
    if (!d) return "";
    const selected = state.selectedArticleId === id ? "selected" : "";
    const isBreaking = d.outcome === "BREAKING_DETECTED";
    const pct = Math.max(0, Math.min(100, d.bestSimilarity * 100));
    const threshPct = Math.max(0, Math.min(100, d.similarityThreshold * 100));
    const barColor = d.bestSimilarity >= d.similarityThreshold ? "var(--red)" : "var(--blue)";

    const outcomeBadge = isBreaking
      ? `<span class="badge badge-detected">BREAKING (cluster ${d.clusterSize}/${d.minClusterSize})</span>`
      : d.outcome === "REJECTED_BY_LLM"
        ? `<span class="badge badge-truth-breaking">REJECTED BY LLM</span>`
        : `<span class="badge badge-stored">STORED (cluster ${d.clusterSize}/${d.minClusterSize})</span>`;

    const retroBadge = d.retroactiveAlertIds && d.retroactiveAlertIds.length > 0
      ? `<span class="badge badge-retro">+${d.retroactiveAlertIds.length} RETROACTIVE</span>`
      : "";

    const llmEvaluated = d.llmReason && !d.llmReason.startsWith("Not evaluated");
    const llmVerdictHtml = state.mode === "llm" && llmEvaluated
      ? `<div class="llm-verdict"><strong>LLM verdict (${d.outcome === "REJECTED_BY_LLM" ? "REJECTED" : "CONFIRMED"}):</strong> ${esc(d.llmReason)}</div>`
      : "";

    const matchesHtml = d.matches && d.matches.length > 0
      ? `<div class="matches-box">
           <div style="color:var(--muted);margin-bottom:3px;">Matched in ${Math.round(d.windowMs / 1000)}s window (&ge; ${d.similarityThreshold.toFixed(2)}):</div>
           ${d.matches.map((m) => `
             <div class="match-row">
               <span>${esc(m.headline)}</span>
               <strong class="mono" style="color:var(--red)">${m.similarity.toFixed(3)}</strong>
             </div>
           `).join("")}
         </div>`
      : "";

    const stepsHtml = (d.steps || []).map((s) => `<li>${esc(s)}</li>`).join("");

    return `
      <div class="card ${selected} ${isBreaking ? "is-breaking-alert" : ""}" data-id="${esc(id)}">
        <div class="card-meta">
          <span class="mono">${esc(id)}</span>
          <span>scanned ${d.windowScannedCount} in window · ${fmtTime(d.evaluatedAtEpochMs)}</span>
        </div>
        <div class="card-headline">${esc(d.headline)}</div>
        <div class="badges">${outcomeBadge}${retroBadge}</div>
        <div class="sim-meter-wrap">
          <div class="sim-meter-label">
            <span>Max cosine similarity</span>
            <strong class="mono">${d.bestSimilarity.toFixed(3)} / thresh ${d.similarityThreshold.toFixed(2)}</strong>
          </div>
          <div class="sim-bar">
            <div class="sim-fill" style="width:${pct}%;background:${barColor}"></div>
            <div class="sim-threshold" style="left:${threshPct}%" title="Threshold ${d.similarityThreshold}"></div>
          </div>
        </div>
        ${matchesHtml}
        ${llmVerdictHtml}
        <ul class="steps-list">${stepsHtml}</ul>
      </div>
    `;
  }).join("");

  els.feedDecisions.querySelectorAll(".card").forEach((el) => {
    el.addEventListener("click", () => selectArticle(el.dataset.id));
  });
}

function renderCategories(flashCategory = null) {
  let totalRouted = 0;
  state.routedByCategory.forEach((arr) => { totalRouted += arr.length; });
  els.countRouted.textContent = String(totalRouted);

  els.categoryGrid.innerHTML = state.categories.map((cat) => {
    const list = state.routedByCategory.get(cat) || [];
    const active = state.selectedCategory === cat ? "active" : "";
    const hasItems = list.length > 0 ? "has-items" : "";
    const flash = flashCategory === cat ? "flash" : "";
    return `
      <div class="cat-tile ${active} ${hasItems} ${flash}" data-cat="${esc(cat)}">
        <span class="cat-name">news.${esc(cat)}</span>
        <span class="cat-count">${list.length}</span>
      </div>
    `;
  }).join("");

  els.categoryGrid.querySelectorAll(".cat-tile").forEach((el) => {
    el.addEventListener("click", () => {
      const cat = el.dataset.cat;
      state.selectedCategory = state.selectedCategory === cat ? null : cat;
      renderCategories();
    });
  });

  if (!state.selectedCategory) {
    els.categoryDetailTitle.textContent = "Click any category topic above to inspect routed articles";
    els.btnClearCat.classList.add("hidden");
    els.categoryDetailList.innerHTML = "";
    return;
  }

  const ids = [...(state.routedByCategory.get(state.selectedCategory) || [])].reverse();
  els.categoryDetailTitle.textContent = `Topic news.${state.selectedCategory} (${ids.length} routed)`;
  els.btnClearCat.classList.remove("hidden");

  if (ids.length === 0) {
    els.categoryDetailList.innerHTML = `<div class="empty-state">No articles routed to <code>news.${esc(state.selectedCategory)}</code> yet.</div>`;
    return;
  }

  els.categoryDetailList.innerHTML = ids.map((id) => {
    const item = state.articles.get(id);
    const headline = item ? item.headline : id;
    return `
      <div class="mini-item" data-id="${esc(id)}">
        <div class="mono" style="font-size:10px;color:var(--muted)">${esc(id)}</div>
        <div>${esc(headline)}</div>
      </div>
    `;
  }).join("");

  els.categoryDetailList.querySelectorAll(".mini-item").forEach((el) => {
    el.addEventListener("click", () => selectArticle(el.dataset.id));
  });
}

function renderBreaking() {
  const alerts = activeBreaking();
  const decisions = activeDecisions();
  const order = [...alerts.keys()];
  els.countBreaking.textContent = String(order.length);
  els.breakingPill.textContent = state.mode === "llm" ? "news-breaking-llm" : "news-breaking";

  if (order.length === 0) {
    els.feedBreaking.innerHTML = `<div class="empty-state">No breaking clusters detected yet…</div>`;
    return;
  }

  const ordered = [...order].reverse();
  els.feedBreaking.innerHTML = ordered.map((id) => {
    const a = alerts.get(id);
    if (!a) return "";
    const selected = state.selectedArticleId === id ? "selected" : "";
    const decision = decisions.get(id);
    const isRetro = decision && decision.outcome !== "BREAKING_DETECTED";
    const truth = state.groundTruth.get(id);

    const modeBadge = isRetro
      ? `<span class="badge badge-retro">RETROACTIVE ALERT</span>`
      : `<span class="badge badge-detected">TRIGGERED CLUSTER (${a.clusterSize})</span>`;

    let truthBadge = "";
    if (state.showGroundTruth && truth) {
      truthBadge = truth.breaking
        ? `<span class="badge badge-stored">TRUE POSITIVE (${esc(truth.storyId)})</span>`
        : `<span class="badge badge-truth-breaking">FALSE POSITIVE</span>`;
    }

    return `
      <div class="card is-breaking-alert ${selected}" data-id="${esc(id)}">
        <div class="card-meta">
          <span class="mono">${esc(id)}</span>
          <span>sim ${Number(a.maxSimilarity).toFixed(3)} · ${fmtTime(a.detectedAtEpochMs)}</span>
        </div>
        <div class="card-headline">${esc(a.article?.headline || id)}</div>
        <div class="badges">${modeBadge}${truthBadge}</div>
      </div>
    `;
  }).join("");

  els.feedBreaking.querySelectorAll(".card").forEach((el) => {
    el.addEventListener("click", () => selectArticle(el.dataset.id));
  });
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

function renderAll(flashCategory = null) {
  renderRunStatus();
  renderMetrics();
  renderUnsorted();
  renderDecisions();
  renderCategories(flashCategory);
  renderBreaking();
}

function ingestArticle(item) {
  if (!state.articles.has(item.articleId)) {
    state.articleOrder.push(item.articleId);
  }
  state.articles.set(item.articleId, item);
}

function ingestDecision(map, d) {
  map.set(d.articleId, d);
}

function ingestBreaking(map, a) {
  map.set(a.articleId, a);
}

function ingestRouted(r) {
  if (!state.routedByCategory.has(r.category)) {
    state.routedByCategory.set(r.category, []);
  }
  const list = state.routedByCategory.get(r.category);
  if (!list.includes(r.articleId)) {
    list.push(r.articleId);
  }
  const cats = state.categoriesByArticle.get(r.articleId) || [];
  if (!cats.includes(r.category)) {
    cats.push(r.category);
    state.categoriesByArticle.set(r.articleId, cats);
  }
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

// Shows which window storage/search backend the detectors are using and its live health.
function applyVectorBackend(info) {
  if (!info) return;
  state.vectorBackend = info;
  els.backendLabel.textContent = `Vector Search (${info.label})`;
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
  state.categories = data.categories || [];

  state.articles.clear();
  state.articleOrder = [];
  (data.articles || []).forEach(ingestArticle);

  state.groundTruth.clear();
  Object.entries(data.groundTruth || {}).forEach(([k, v]) => state.groundTruth.set(k, v));

  state.decisions.clear();
  Object.values(data.decisions || {}).forEach((d) => ingestDecision(state.decisions, d));

  state.decisionsLlm.clear();
  Object.values(data.decisionsLlm || {}).forEach((d) => ingestDecision(state.decisionsLlm, d));

  state.decisionsQdrant.clear();
  Object.values(data.decisionsQdrant || {}).forEach((d) => ingestDecision(state.decisionsQdrant, d));

  state.decisionsPgvector.clear();
  Object.values(data.decisionsPgvector || {}).forEach((d) => ingestDecision(state.decisionsPgvector, d));

  state.decisionsOpenSearch.clear();
  Object.values(data.decisionsOpenSearch || {}).forEach((d) => ingestDecision(state.decisionsOpenSearch, d));

  state.breakingAlerts.clear();
  Object.values(data.breakingAlerts || {}).forEach((a) => ingestBreaking(state.breakingAlerts, a));

  state.briefs.clear();
  Object.values(data.briefs || {}).forEach(ingestBrief);
  renderBriefs();

  state.breakingLlmAlerts.clear();
  Object.values(data.breakingLlmAlerts || {}).forEach((a) => ingestBreaking(state.breakingLlmAlerts, a));

  state.breakingQdrantAlerts.clear();
  Object.values(data.breakingQdrantAlerts || {}).forEach((a) => ingestBreaking(state.breakingQdrantAlerts, a));

  state.breakingPgvectorAlerts.clear();
  Object.values(data.breakingPgvectorAlerts || {}).forEach((a) => ingestBreaking(state.breakingPgvectorAlerts, a));

  state.breakingOpenSearchAlerts.clear();
  Object.values(data.breakingOpenSearchAlerts || {}).forEach((a) => ingestBreaking(state.breakingOpenSearchAlerts, a));

  state.routedByCategory.clear();
  Object.entries(data.routedByCategory || {}).forEach(([cat, ids]) => {
    state.routedByCategory.set(cat, [...ids]);
  });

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
  renderAll();
}

function connectSse() {
  const es = new EventSource("/events");
  es.onopen = () => els.connDot.classList.add("connected");
  es.onerror = () => els.connDot.classList.remove("connected");

  es.addEventListener("article", (e) => {
    ingestArticle(JSON.parse(e.data));
    renderRunStatus();
    renderUnsorted();
    renderMetrics();
  });

  es.addEventListener("runStatus", (e) => {
    state.runStatus = JSON.parse(e.data);
    renderRunStatus();
  });

  es.addEventListener("groundTruth", (e) => {
    const gt = JSON.parse(e.data);
    state.groundTruth.set(gt.articleId, gt);
    renderUnsorted();
    renderBreaking();
  });

  es.addEventListener("decision", (e) => {
    ingestDecision(state.decisions, JSON.parse(e.data));
    renderDecisions();
    renderBreaking();
  });

  es.addEventListener("decisionLlm", (e) => {
    ingestDecision(state.decisionsLlm, JSON.parse(e.data));
    renderDecisions();
    renderBreaking();
  });

  es.addEventListener("breaking", (e) => {
    ingestBreaking(state.breakingAlerts, JSON.parse(e.data));
    renderUnsorted();
    renderBreaking();
  });

  es.addEventListener("breakingLlm", (e) => {
    ingestBreaking(state.breakingLlmAlerts, JSON.parse(e.data));
    renderUnsorted();
    renderBreaking();
  });

  es.addEventListener("routed", (e) => {
    const r = JSON.parse(e.data);
    ingestRouted(r);
    renderUnsorted();
    renderCategories(r.category);
  });

  es.addEventListener("metrics", (e) => {
    state.metrics = JSON.parse(e.data);
    renderMetrics();
    renderBreaking();
  });

  es.addEventListener("metricsLlm", (e) => {
    state.metricsLlm = JSON.parse(e.data);
    renderMetrics();
  });

  es.addEventListener("decisionQdrant", (e) => {
    ingestDecision(state.decisionsQdrant, JSON.parse(e.data));
    if (state.mode === "qdrant") renderDecisions();
    renderMetrics();
  });

  es.addEventListener("decisionPgvector", (e) => {
    ingestDecision(state.decisionsPgvector, JSON.parse(e.data));
    if (state.mode === "pgvector") renderDecisions();
    renderMetrics();
  });

  es.addEventListener("decisionOpenSearch", (e) => {
    ingestDecision(state.decisionsOpenSearch, JSON.parse(e.data));
    if (state.mode === "opensearch") renderDecisions();
    renderMetrics();
  });

  es.addEventListener("breakingQdrant", (e) => {
    ingestBreaking(state.breakingQdrantAlerts, JSON.parse(e.data));
    if (state.mode === "qdrant") {
      renderBreaking();
      renderUnsorted();
    }
  });

  es.addEventListener("breakingPgvector", (e) => {
    ingestBreaking(state.breakingPgvectorAlerts, JSON.parse(e.data));
    if (state.mode === "pgvector") {
      renderBreaking();
      renderUnsorted();
    }
  });

  es.addEventListener("breakingOpenSearch", (e) => {
    ingestBreaking(state.breakingOpenSearchAlerts, JSON.parse(e.data));
    if (state.mode === "opensearch") {
      renderBreaking();
      renderUnsorted();
    }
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
    renderAll();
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
    state.articleOrder = [];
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
    state.routedByCategory.forEach((_, cat) => state.routedByCategory.set(cat, []));
    state.metrics = null;
    state.metricsLlm = null;
    state.metricsQdrant = null;
    state.metricsPgvector = null;
    state.metricsOpenSearch = null;
    state.runStatus = null;
    state.selectedArticleId = null;
    renderAll();
  });
}

els.toggleTruth.addEventListener("change", (e) => {
  state.showGroundTruth = e.target.checked;
  renderAll();
});

els.modeSelect.addEventListener("change", (e) => {
  state.mode = e.target.value;
  state.selectedArticleId = null;
  renderAll();
});

els.btnClear.addEventListener("click", async () => {
  await fetch("/api/clear", { method: "POST" });
});

els.btnClearCat.addEventListener("click", () => {
  state.selectedCategory = null;
  renderCategories();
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
      renderAll();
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
