# AI Streaming News Router & Breaking News Detector

A local, end-to-end streaming AI demo built with **Apache Kafka**, **Kafka Streams**, **Ollama (`llama3` + `nomic-embed-text`)**, and a zero-dependency **live Web GUI**.

It demonstrates:
1. **Synthetic streaming news generation** using a local LLM (`llama3:latest`), mixing quiet background news with time-compressed **breaking-news bursts**.
2. **Content-based routing** in Kafka Streams, dynamically fanning out each article to its matching `news.<category>` topics (20 canonical categories).
3. **Embedded vector search inside Kafka Streams (Option A)** using a RocksDB state store (`breaking-window-store`) and exact cosine similarity over a 2-minute sliding window—with **retroactive alerting** for the first articles in a breaking cluster.
4. **"No cheating" accuracy evaluation** using a physically separate `news-ground-truth` topic that the detector never reads.
5. **Live A/B comparison** of **Vector-Only** vs. **Vector + Stage-2 LLM Verification (`BREAKING_LLM_VERIFY=true`)** on the exact same Kafka stream.
6. **Real-time Web GUI** (`http://localhost:8080`) using Server-Sent Events (SSE) to visualize incoming articles, per-article decision steps, similarity meters, 20 category topics, breaking alerts, live Precision/Recall/F1, and run progress.

---

## Architecture & Design

```
                  ┌──────────────────────────────────────────┐
                  │  AI News Generator (Ollama llama3)       │
                  │  NewsGeneratorProducerMain               │
                  └───┬──────────────────┬───────────────┬───┘
                      │                  │               │
        clean NewsItem│    GroundTruth   │ RunStatus     │
        (NO label)    │    (eval only)   │ (RUNNING/     │
                      ▼                  │  FINISHED)    │
             [news-unsorted]             ▼               ▼
                      │         [news-ground-truth] [news-run-status]
         ┌────────────┴────────────┐             │       │
         ▼                         ▼             │       │
┌─────────────────────┐  ┌─────────────────────┐ │       │
│ Kafka Streams (A)   │  │ Kafka Streams (B)   │ │       │
│ Vector-Only         │  │ Vector + LLM Verify │ │       │
│ (default)           │  │ (optional A/B)      │ │       │
└─┬─────────┬─────────┘  └────┬───────────┬────┘ │       │
  │         │                 │           │      │       │
  │ 20x     │                 │           │      │       │
  │ dynamic │                 │           │      │       │
  ▼         ▼                 ▼           ▼      │       │
[news.*] [news-breaking] [news-breaking-llm]     │       │
         [news-detector- [news-detector-         │       │
          trace]          trace-llm]             │       │
  │         │                 │                  │       │
  └─────────┴─────────────────┴──────────────────┴───────┘
                              │
                ┌─────────────┴─────────────┐
                ▼                           ▼
     AccuracyEvaluatorMain       DemoDashboardServerMain
     (CLI Precision/Recall/F1)   (Web GUI @ localhost:8080)
```

### Key Design Choices

- **Embedded Vector Search in Kafka Streams (Option A):**  
  Rather than standing up an external vector database, `BreakingNewsProcessor` embeds each incoming article via Ollama (`/api/embed` using `nomic-embed-text`, falling back to `llama3:latest`) and stores `(NewsItem, float[] embedding, timestamp, emittedAsBreaking)` in a persistent **RocksDB `KeyValueStore`** (`breaking-window-store`). On each new article, it computes exact cosine similarity against all unexpired articles in the sliding window (default `120000` ms = 2 minutes). A wall-clock punctuator evicts expired entries every 10 seconds.

- **Retroactive Cluster Promotion (Handling the 1st & 2nd Articles):**  
  A single article cannot be known to be "breaking" in isolation. When the *N*-th similar article arrives (`BREAKING_MIN_CLUSTER_SIZE`, default `3`) with cosine similarity `>= BREAKING_SIMILARITY_THRESHOLD` (default `0.75`), the processor emits a `BreakingNewsAlert` for the current article **and retroactively emits alerts** for the earlier unemitted articles in that cluster, marking them emitted in RocksDB so they are never duplicated.

- **Strict "No Cheating" Ground-Truth Separation:**  
  `NewsItem` on `news-unsorted` contains **no** `breaking` flag and **no** `storyId`. Those fields exist only in `GroundTruthLabel` on `news-ground-truth`, which is consumed exclusively by `AccuracyEvaluatorMain` and `DemoDashboardServerMain`.

- **Per-Article Decision Traces (`news-detector-trace`):**  
  For every article evaluated (breaking or not), `BreakingNewsProcessor` emits a `DetectorDecision` containing the embedding dimension, number of window articles scanned, best cosine similarity, matched neighbors, cluster size, LLM verification verdict/reason, retroactive IDs, and human-readable step list.

- **Optional Stage-2 LLM Verification & Live A/B Testing:**  
  Setting `BREAKING_LLM_VERIFY=true` asks `llama3` to confirm whether a candidate vector cluster describes the **same unfolding breaking event** vs. unrelated articles in the same general category. Running a second `NewsStreamsApplication` instance with `BREAKING_TOPIC=news-breaking-llm`, `DETECTOR_TRACE_TOPIC=news-detector-trace-llm`, and `ENABLE_CATEGORY_ROUTING=false` lets both detectors evaluate the exact same stream side by side.

---

## Kafka Topics

| Topic | Producer | Consumers | Purpose |
|---|---|---|---|
| `news-unsorted` | `NewsGeneratorProducerMain` | `NewsStreamsApplication`, `DemoDashboardServerMain` | Clean incoming `NewsItem` JSON (no ground-truth labels) |
| `news.<category>` (20 topics) | `NewsStreamsApplication` | `DemoDashboardServerMain` | Content-based routed articles (`world`, `politics`, `business`, `finance`, `technology`, `science`, `health`, `environment`, `weather`, `sports`, `entertainment`, `culture`, `education`, `travel`, `food`, `crime`, `energy`, `space`, `transport`, `cybersecurity`) |
| `news-breaking` | `NewsStreamsApplication` (Vector-Only) | `AccuracyEvaluatorMain`, `DemoDashboardServerMain` | Detected `BreakingNewsAlert` records (direct + retroactive) |
| `news-detector-trace` | `NewsStreamsApplication` (Vector-Only) | `DemoDashboardServerMain` | Per-article `DetectorDecision` traces |
| `news-breaking-llm` | `NewsStreamsApplication` (Vector + LLM) | `DemoDashboardServerMain` | A/B comparison alerts with `BREAKING_LLM_VERIFY=true` |
| `news-detector-trace-llm` | `NewsStreamsApplication` (Vector + LLM) | `DemoDashboardServerMain` | A/B comparison decision traces with LLM verdicts |
| `news-ground-truth` | `NewsGeneratorProducerMain` | `AccuracyEvaluatorMain`, `DemoDashboardServerMain` | `GroundTruthLabel` records (`breaking`, `storyId`, `storySummary`) — never read by detectors |
| `news-run-status` | `NewsGeneratorProducerMain` | `DemoDashboardServerMain` | `RunStatusEvent` (`RUNNING` / `FINISHED`, expected & published counts) |

---

## Prerequisites

- **Java 17+** and **Maven 3.9+**
- **Apache Kafka** running locally on `localhost:9092` (tested with Kafka 4.x KRaft)
- **Ollama** running locally on `http://localhost:11434` with:
  ```bash
  ollama pull llama3:latest
  ollama pull nomic-embed-text
  ```
  *(If `nomic-embed-text` is not pulled, `OllamaClient` automatically falls back to `llama3:latest` for embeddings.)*

### Installing Kafka and Ollama (macOS, Homebrew)

The steps below match the setup used to build and test this project. On Linux or Windows, use the official Ollama installer from [ollama.com](https://ollama.com) and the Apache Kafka quickstart at [kafka.apache.org](https://kafka.apache.org/quickstart) (KRaft mode, with `config/server.properties`).

**1. Install and start Kafka (KRaft, single node):**

```bash
brew install kafka
brew services start kafka

# Confirm the broker answers on localhost:9092 (prints the topic list, which is empty on a fresh broker)
kafka-topics --bootstrap-server localhost:9092 --list
```

Homebrew runs Kafka in KRaft mode (no ZooKeeper) with the config at `$(brew --prefix)/etc/kafka/server.properties`. The broker listens on `localhost:9092`, which is the default for every script in this project.

**2. Install and start Ollama, then pull the models:**

```bash
brew install ollama
brew services start ollama      # runs the Ollama server on http://localhost:11434

# Confirm the server is up (returns a JSON list of installed models)
curl http://localhost:11434/api/tags

ollama pull llama3:latest       # ~4.7 GB, used for article generation and optional LLM verification
ollama pull nomic-embed-text    # ~274 MB, used for embeddings
ollama list                     # both models should be listed
```

Plan for roughly 5 GB of free disk space for the two models. Generation runs on the GPU when one is available (Apple Silicon included) and falls back to the CPU, which is slower. If you prefer not to run Ollama as a background service, `ollama serve` in a terminal does the same job.

---

## Setup & Build

1. **Create all Kafka topics** (set `KAFKA_BIN` to your Kafka `bin/` directory if not using the default):
   ```bash
   chmod +x scripts/create-topics.sh
   KAFKA_BIN=/path/to/kafka/bin ./scripts/create-topics.sh
   ```

2. **Build and run unit tests** (uses Kafka Streams `TopologyTestDriver` with a deterministic fake embedder—no broker or Ollama needed for tests):
   ```bash
   mvn test
   ```

3. *(Optional)* Export the runtime classpath once if you prefer running `java -cp` directly (faster startup than `mvn exec:java`):
   ```bash
   mvn -q dependency:build-classpath -Dmdep.outputFile=/tmp/news-demo-cp.txt
   export DEMO_CP="target/classes:$(cat /tmp/news-demo-cp.txt)"
   ```

---

## Running the Demo

### Standard Single-Detector Run

Open four terminals (or run with `java -cp "$DEMO_CP" <MainClass>`):

1. **Terminal 1 — Kafka Streams Router + Breaking Detector:**
   ```bash
   mvn -q exec:java -Dexec.mainClass=local.newsdemo.NewsStreamsApplication
   ```

2. **Terminal 2 — Independent Accuracy Evaluator (CLI):**
   ```bash
   mvn -q exec:java -Dexec.mainClass=local.newsdemo.AccuracyEvaluatorMain
   ```

3. **Terminal 3 — Live Web GUI (`http://localhost:8080`):**
   ```bash
   mvn -q exec:java -Dexec.mainClass=local.newsdemo.DemoDashboardServerMain
   ```

4. **Terminal 4 — AI News Generator:**
   ```bash
   DEMO_MINUTES=4 ARTICLES_PER_MINUTE=12 BREAKING_EVERY_N_MINUTES=2 BREAKING_ARTICLES_PER_BURST=4 \
     mvn -q exec:java -Dexec.mainClass=local.newsdemo.NewsGeneratorProducerMain
   ```

### Side-by-Side A/B Run (Vector-Only vs. Vector + LLM Verify)

Start a second `NewsStreamsApplication` in an extra terminal alongside Terminal 1 before starting the generator:

```bash
STREAMS_APP_ID=ai-news-llm-verify \
BREAKING_LLM_VERIFY=true \
BREAKING_TOPIC=news-breaking-llm \
DETECTOR_TRACE_TOPIC=news-detector-trace-llm \
ENABLE_CATEGORY_ROUTING=false \
  mvn -q exec:java -Dexec.mainClass=local.newsdemo.NewsStreamsApplication
```

Both detectors consume `news-unsorted` independently and appear side by side in the Web GUI.

---

## Web GUI Guide

The dashboard server (`DemoDashboardServerMain`) serves two views on `http://localhost:8080`, both fed live by Server-Sent Events from Kafka:

| View | URL | Best for |
|---|---|---|
| **4-Column View** | `http://localhost:8080/` | Detailed inspection: routing topics, decision traces, KPIs |
| **Pipeline Lane View** | `http://localhost:8080/lanes` | Presenting: stories visibly moving left to right through the pipeline |

Both views share the same backend state, the same run-status pill, the Detector View dropdown, the Ground Truth toggle and the A/B KPI bar. Use the button in the top bar to switch between them.

### Run Controls (Start / Pause / Stop)

Both views have run buttons in the top bar, so a demo can be started from the browser without a terminal:

| Button | What it does |
|---|---|
| **▶ Start** | Starts both Kafka Streams detectors (vector-only and vector + LLM) if they are not already running, waits until they are `RUNNING`, then launches the generator for a 4-minute run at 12 articles/min. Start is disabled while a run is active. |
| **❚❚ Pause / ▶ Resume** | Suspends the generator process with `SIGSTOP` and resumes it with `SIGCONT`. No new articles are published while paused; the detectors keep processing what is already in the topics. |
| **■ Stop** | Terminates the generator immediately and publishes `STOPPED` to `news-run-status`. The run-status pill turns red. |
| **↺ Reset** | Returns to a clean slate. After a confirmation prompt, it stops the generator and both detectors, deletes every record from all demo topics (including `news-ground-truth` and `news-run-status`), and clears the view. The next Start begins from empty topics with fresh detector state. |

Notes:

- The detectors stay warm between runs. The first Start takes roughly 10–20 seconds while the Streams apps reach `RUNNING`; later Starts are immediate.
- Start clears the dashboard view before the new run begins, but it does not touch the Kafka topics. Records from earlier runs stay in the topics, so the topics accumulate across runs. Use **Clear View** to empty the screen only, or **Reset** to wipe the screen and the Kafka topics. Reset is destructive and cannot be undone.
- After **Stop**, the stopped run's cards stay on screen until the next Start or Clear View. Start is available again. Pause, Resume and Stop are disabled until a new run starts.
- Run controls are served by the dashboard server (`POST /api/run/start`, `/api/run/pause`, `/api/run/resume`, `/api/run/stop`, `/api/run/reset`). Generator logs go to `$TMPDIR/news-demo-run/generator-<runId>.log`, and detector logs to `streams-vector-<ts>.log` and `streams-llm-<ts>.log` in the same folder.
- The dashboard server must be running (`DemoDashboardServerMain`) and the Kafka broker and Ollama must be up, as in the normal demo setup.

### Pipeline Lane View (`/lanes`)

Three lanes, left to right:

1. **Generated** (`news-unsorted`): stories land here as Llama3 writes them. Each story is held here for a configurable **Hold** time (0s, 2.5s, 5s default, or 8s) so viewers can read it before it moves. While a story is waiting, it shows a pulsing amber **`classifying…`** badge, which stays on until its decision arrives and the hold time has passed.
2. **Classified & Routed** (`news.<category>` plus the RocksDB window): stories slide in once Kafka Streams has evaluated them, showing their cosine similarity, cluster progress (`c1/3`, `c2/3`) and routed category badges.
3. **Breaking Detected** (`news-breaking` or `news-breaking-llm`): a story moves here when a cluster reaches the minimum size. The triggering story is marked `TRIGGERED`, and earlier cluster members that are promoted retroactively are marked `RETROACTIVE`, with a red glow.

Click any story to open the **inspector** at the bottom of the page. It shows the full text, ground-truth label (if the toggle is on), the decision steps, and in LLM mode the verifier's verdict.

Use the **Detector view** dropdown to switch the lanes between the vector-only and vector + LLM detectors. Use the **Show Ground Truth** toggle to hide or reveal the answer key.

The Pipeline Lane View is designed for projection. It has no scrolling panels by default and uses animation only for live events. Initial page loads show existing stories in their current lane without replaying the animations.

### 4-Column View (`/`)



- **Top Bar:**
  - **Run Status Pill:** transitions from `IDLE` → `LIVE · X / 48 articles` (green) → `FINISHED · 48 / 48 articles` (blue) via `news-run-status`.
  - **Detector View Dropdown:** switches Columns 2 & 4 between **Vector-only (`news-breaking`)** and **Vector + LLM verify (`news-breaking-llm`)** (which also displays each purple **LLM verdict** box).
  - **Show Ground Truth (No Cheating) Toggle:** hides/reveals ground-truth badges (`TRUTH: BREAKING`, `TRUE POSITIVE`, `FALSE POSITIVE`) and the per-story scorecard.
  - **Clear View:** clears the in-memory dashboard state between runs.
- **KPI Strip:** live **Articles**, **Precision**, **Recall**, **F1**, **Confusion Matrix (TP/FP/FN/TN)**, **Breaking Stories**, and the **A/B: Vector vs. LLM** F1 comparison card.
- **4-Column Live View:**
  1. **Generated News Stream (`news-unsorted`)** — click any article to highlight it across all columns.
  2. **Detector Decision Steps (`news-detector-trace`)** — cosine similarity meter vs. threshold line, matched neighbors, cluster progress (`1/3` → `3/3`), retroactive promotion badges, and step-by-step trace.
  3. **Content-Based Routing (20 `news.<category>` topics)** — live topic tiles that flash green on arrival; click any tile to inspect routed articles.
  4. **Detected Breaking News (`news-breaking`)** — per-story detection latency scorecard + direct & retroactive alerts.

---

## Configuration Reference

| Variable | Default | Used By | Description |
|---|---|---|---|
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | All | Kafka broker address |
| `OLLAMA_BASE_URL` | `http://localhost:11434` | Generator, Streams | Local Ollama HTTP endpoint |
| `OLLAMA_MODEL` | `llama3:latest` | Generator, Streams | Chat/generation model (and LLM verifier) |
| `OLLAMA_EMBED_MODEL` | `nomic-embed-text` | Streams | Embedding model for vector search |
| `STREAMS_APP_ID` | `ai-news-breaking-detector` | Streams | Kafka Streams `application.id` |
| `STREAMS_OFFSET_RESET` | `latest` | Streams | `latest` or `earliest` |
| `BREAKING_WINDOW_MS` | `120000` | Streams | Sliding window size in ms (2 minutes) |
| `BREAKING_SIMILARITY_THRESHOLD` | `0.75` | Streams | Cosine similarity threshold for matching |
| `BREAKING_MIN_CLUSTER_SIZE` | `3` | Streams | Minimum articles in cluster to trigger breaking alert |
| `BREAKING_LLM_VERIFY` | `false` | Streams | Enable Stage-2 LLM cluster verification |
| `BREAKING_TOPIC` | `news-breaking` | Streams | Output topic for breaking alerts |
| `DETECTOR_TRACE_TOPIC` | `news-detector-trace` | Streams | Output topic for decision traces |
| `ENABLE_CATEGORY_ROUTING` | `true` | Streams | Set `false` on secondary A/B Streams instances |
| `DEMO_MINUTES` | `6` | Generator | Number of minutes to generate |
| `ARTICLES_PER_MINUTE` | `6` | Generator | Target publication rate (set `12` for faster demos) |
| `BREAKING_EVERY_N_MINUTES` | `2` | Generator | Inject a breaking burst every N minutes |
| `BREAKING_ARTICLES_PER_BURST` | `4` | Generator | Number of related articles per breaking burst |
| `NEWS_MOCK_MODE` | `false` | Generator | Deterministic mock articles (no Ollama calls) |
| `DASHBOARD_PORT` | `8080` | Dashboard | HTTP port for the Web GUI |
| `DASHBOARD_OFFSET_RESET` | `earliest` | Dashboard | `earliest` replays current topics on startup |

---

## Observed Results

On a clean 4-minute run (`DEMO_MINUTES=4`, `ARTICLES_PER_MINUTE=12`, 48 articles total, 2 breaking bursts of 4 articles each):

| Detector | TP | FP | FN | TN | Precision | Recall | F1 |
|---|---:|---:|---:|---:|---:|---:|---:|
| **Vector-Only** (`threshold=0.75`) | 8 | 3 | 0 | 37 | 72.7% | 100.0% | 84.2% |
| **Vector + LLM Verify** (`llama3`) | 8 | 3 | 0 | 37 | 72.7% | 100.0% | 84.2% |

**What this revealed:**
- Both breaking stories (undersea cable outage and Iceland volcano) were caught with **100% recall** and ~36–47s detection latency from the first article.
- All 3 false positives came from generic background `crime` articles generated by `llama3` (e.g., *"Local Man Arrested for String of Burglaries"* / *"Armed Robberies"* / *"Burglary"*) that scored `~0.875` cosine similarity with each other (vs. `~0.93–0.96` for true breaking bursts).
- With the current verification prompt, `llama3` also confirmed those generic burglary articles as a single event—showing why A/B testing against ground truth is valuable before assuming an LLM verifier automatically fixes false positives.

---

## Code Size & Kafka Streams Complexity

**Languages:** Java 17 (backend: Kafka Streams, generator, evaluator, dashboard server), vanilla HTML/CSS/JavaScript (Web GUI, no framework or build step), Bash (topic creation), Maven (build).

| Area | Files | Lines |
|---|---:|---:|
| Java main code | 19 | 2,171 |
| Java unit test | 1 | 96 |
| Web GUI (JS 1,165, CSS 597, HTML 390) | 5 | 2,152 |
| Bash topic script | 1 | 47 |
| **Total source** | | **4,466** |
| `pom.xml` | 1 | 79 |

Line counts include comments and blank lines. The largest Java files are `DemoDashboardServerMain.java` (569), `DemoRunController.java` (312) and `NewsGeneratorProducerMain.java` (271). `BreakingNewsProcessor.java` (245) is the largest Kafka Streams processor.

**How complex is the Kafka Streams DSL part?**

- **DSL (`NewsRoutingTopology.java`, 124 lines including comments and setup):** about a dozen DSL calls: a `stream()` source, a `flatMap` that validates and dedupes categories, a dynamic-topic `to()` using a `TopicNameExtractor`, a `process()` hookup, and two filter-then-`to()` chains for breaking alerts and decision traces. The only custom serde is the 49-line `JsonSerde`.
- **Processor API (`BreakingNewsProcessor.java`, 245 lines):** this is where the complexity lives. It reads and writes a RocksDB `KeyValueStore`, scans the whole window on every event to compute cosine similarity, forwards records manually (including retroactive alerts for earlier cluster members), evicts expired entries from a wall-clock punctuator, and builds a per-article decision trace.

Kafka Streams' built-in windowed aggregations can't express "find vectors similar to this one within the window," so the custom processor is needed. The DSL handles routing and wiring; the processor is where the logic and most of the debugging effort sit.

## Limitations & Next Steps

- **Single-partition state store:** `breaking-window-store` is partition-local in Kafka Streams. All topics use `1` partition here; scaling to multiple partitions would require either an external vector index (e.g. Qdrant/pgvector) or a global/repartitioned clustering strategy.
- **Direct similarity only (no transitive chaining):** Retroactive alerts match articles directly similar to the triggering article; they do not perform multi-hop graph clustering.
- **Fixed scenario order:** `NewsGeneratorProducerMain` cycles through 5 built-in breaking scenarios in order (randomizing slot positions and LLM wording each run).
- **Prompt & threshold tuning:** Raising `BREAKING_SIMILARITY_THRESHOLD` (e.g. `0.88–0.90`) or tightening the Stage-2 LLM prompt to require shared named entities/locations/incidents—and adding deliberate "hard negative" background stories—are natural next experiments.
- **No persistence across restarts in the Web GUI:** `DemoDashboardServerMain` holds its view state in memory and rebuilds from Kafka on restart (`DASHBOARD_OFFSET_RESET=earliest`).
