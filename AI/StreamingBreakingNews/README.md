# AI Streaming News Router & Breaking News Detector

A local, end-to-end streaming AI demo built with **Apache Kafka**, **Kafka Streams**, **Ollama (`llama3` + `nomic-embed-text`)**, and a zero-dependency **live Web GUI**.

It demonstrates:
1. **Synthetic streaming news generation** using a local LLM (`llama3:latest`), mixing quiet background news with time-compressed **breaking-news bursts**. Each background article is grounded in a random region (for example Nairobi, the MENA region, or "International") so it reads as a distinct local story rather than a generic template.
2. **Content-based routing** in Kafka Streams, dynamically fanning out each article to its matching `news.<category>` topics (20 canonical categories).
3. **Embedded vector search inside Kafka Streams (Option A)** using a RocksDB state store (`breaking-window-store`) and exact cosine similarity over a 2-minute sliding window—with **retroactive alerting** for the first articles in a breaking cluster.
4. **"No cheating" accuracy evaluation** using a physically separate `news-ground-truth` topic that the detector never reads.
5. **Live A/B comparison** of **Vector-Only** vs. **Vector + Stage-2 LLM Verification (`BREAKING_LLM_VERIFY=true`)** on the exact same Kafka stream.
6. **Real-time Web GUI** (`http://localhost:8080`) using Server-Sent Events (SSE) to visualize incoming articles, per-article decision steps, similarity meters, 20 category topics, breaking alerts, live Precision/Recall/F1, and run progress.
7. **AI breaking briefs:** once a cluster is detected, the local LLM writes a headline and short summary from its reports. The brief is published to `news-breaking-summaries` and shown in both GUI views (see [AI Breaking Briefs](#ai-breaking-briefs)).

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
│ (RocksDB / Qdrant / │  │ (single-backend A/B │ │       │
│  pgvector /         │  │  or All 4 backends  │ │       │
│  OpenSearch)        │  │  side-by-side)      │ │       │
└─┬─────────┬─────────┘  └────┬───────────┬────┘ │       │
  │         │                 │           │      │       │
  │ 20x     │                 │           │      │       │
  │ dynamic │                 │           │      │       │
  ▼         ▼                 ▼           ▼      │       │
[news.*] [news-breaking] [news-breaking-llm /    │       │
         [news-detector-  -qdrant / -pgvector /  │       │
          trace]          -opensearch + traces]  │       │
  │         │                 │                  │       │
  └─────────┴────────┬────────┴──────────────────┴───────┘
                     │
       ┌─────────────┴─────────────┐
       ▼                           ▼
AccuracyEvaluatorMain    DemoDashboardServerMain (Web GUI @ localhost:8080)
(CLI Precision/Recall/F1)  │  ▲
                           │  │ SSE: AI Breaking Briefs
                           ▼  │
                   BreakingBriefWriter (Ollama llama3, async)
                           │  ▲
                           ▼  │
                  [news-breaking-summaries]
```

### Key Design Choices

- **Embedded Vector Search in Kafka Streams (Option A):**  
  By default, `BreakingNewsProcessor` embeds each incoming article via Ollama (`/api/embed` using `nomic-embed-text`, falling back to `llama3:latest`) and stores `(NewsItem, float[] embedding, timestamp, emittedAsBreaking)` in a persistent **RocksDB `KeyValueStore`** (`breaking-window-store`). On each new article, it computes exact cosine similarity against all unexpired articles in the sliding window (default `120000` ms = 2 minutes). A 10-second wall-clock punctuator evicts expired entries relative to the highest event time seen so far (`maxEventTimeMs - windowMs`), so search and eviction use the same event-time clock even during replays or consumer lag. The storage and search code sits behind a `VectorWindowStore` interface, so an external vector database can replace RocksDB without changing the detection logic. Qdrant is included as a working example (see [Vector Store Backends](#vector-store-backends)).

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
| `news-breaking-qdrant` | `NewsStreamsApplication` (Qdrant, side-by-side) | `DemoDashboardServerMain` | Breaking alerts from Qdrant in `All 4` side-by-side mode |
| `news-detector-trace-qdrant` | `NewsStreamsApplication` (Qdrant, side-by-side) | `DemoDashboardServerMain` | Decision traces from Qdrant in `All 4` side-by-side mode |
| `news-breaking-pgvector` | `NewsStreamsApplication` (pgvector, side-by-side) | `DemoDashboardServerMain` | Breaking alerts from pgvector in `All 4` side-by-side mode |
| `news-detector-trace-pgvector` | `NewsStreamsApplication` (pgvector, side-by-side) | `DemoDashboardServerMain` | Decision traces from pgvector in `All 4` side-by-side mode |
| `news-breaking-opensearch` | `NewsStreamsApplication` (OpenSearch, side-by-side) | `DemoDashboardServerMain` | Breaking alerts from OpenSearch in `All 4` side-by-side mode |
| `news-detector-trace-opensearch` | `NewsStreamsApplication` (OpenSearch, side-by-side) | `DemoDashboardServerMain` | Decision traces from OpenSearch in `All 4` side-by-side mode |
| `news-breaking-summaries` | `DemoDashboardServerMain` (`BreakingBriefWriter`) | `DemoDashboardServerMain` | AI breaking briefs (headline, summary, source headlines). Re-published with a higher `version` as a cluster grows. Deleted by Reset. |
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

### Vector-Only vs. Vector + LLM Verify A/B Run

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

## How Embeddings Work

Breaking-news detection depends on turning each article into a vector, so that "same story" becomes a geometric question.

1. **Input text.** `NewsItem.embeddingText()` joins the headline and the article body with a blank line. The whole story is embedded, not just the title.
2. **Embedding call.** `OllamaClient` posts that text to Ollama's `/api/embed` endpoint using `nomic-embed-text` (`OLLAMA_EMBED_MODEL`). The response is a `float[]` of 768 values for this model. The call has a 60-second timeout and runs synchronously inside the Kafka Streams processor, before the similarity search.
3. **Fallback.** If the embedding call fails, `OllamaClient` switches to `llama3:latest` for the rest of the run and retries once. Vectors from the two models have different sizes and cannot be compared, so a fallback partway through a run mixes incompatible vectors. Pull `nomic-embed-text` before starting the demo.
4. **Similarity.** `VectorMath.cosineSimilarity` computes the cosine of the angle between two vectors (dot product divided by the product of their lengths). The result is 1.0 for the same direction and near 0 for unrelated text. It returns 0.0 for null, empty, mismatched-length, or zero-length vectors.
5. **Clustering.** Each new article is compared with every unexpired article in the window. Matches at or above `BREAKING_SIMILARITY_THRESHOLD` (0.75) count toward a cluster, and the cluster becomes breaking at `BREAKING_MIN_CLUSTER_SIZE` (3).

In the observed runs, true breaking bursts scored about `0.93–0.96` against each other. The generic background crime stories scored about `0.875`, which is above the threshold and caused the false positives described under [Observed Results](#observed-results).

**Cost and limits of this approach:**

- **Each detector embeds every article.** In **All 3 (side-by-side)** mode, three detectors each call Ollama for every article, so the embedding work is done three times. Embedding once and sharing the vector (for example through an extra Kafka topic) would remove that duplication.
- **Vectors are stored with the article.** RocksDB, Qdrant and pgvector all keep the same vector, so the search backends never call Ollama. Only the embedding step depends on the model.
- **Fixed dimension.** Qdrant collections and pgvector tables are created with the dimension of the first vector. Changing the embedding model later requires a new collection or table.

---

## Per-Article Decision Traces

Every article that reaches the detector produces one `DetectorDecision` record, whether or not it is flagged as breaking. The trace is the detector's explanation of its own decision, and it drives the decision column in the 4-column view and the inspector in the lane view.

**Where it is produced.** `BreakingNewsProcessor.process()` builds the trace at the end of each call, after the article has been stored in the window. It is forwarded as `DetectorOutput.ofDecision(...)` to `news-detector-trace` (or `-llm`, `-qdrant`, `-pgvector` for the other detectors).

**Contents of a trace:**

- **Identity and timing:** `articleId`, `headline`, `evaluatedAtEpochMs` (wall-clock time when the trace was built).
- **Search facts:** `embeddingDim`, `windowMs`, `windowScannedCount`, `bestSimilarity`, `bestMatchArticleId`, and `matches` (each neighbour's ID, headline and similarity, sorted highest first).
- **Decision facts:** `similarityThreshold`, `minClusterSize`, `clusterSize`, `llmVerified`, `llmReason`, `outcome` (`STORED_NOT_BREAKING`, `BREAKING_DETECTED` or `REJECTED_BY_LLM`), and `retroactiveAlertIds`.
- **`steps`:** human-readable strings that walk through the decision.

**The five steps.** The processor records these in order:

1. Embed the headline and body, and record the vector dimension.
2. Search the window, and record how many candidates were scanned, the best cosine similarity and the threshold.
3. Count neighbours at or above the threshold. Cluster size is that count plus one, compared with the minimum.
4. If the cluster is large enough, call the verifier and record its reason. Otherwise record `NOT BREAKING YET (cluster n/3)`.
5. Record the final decision. For a breaking article, this lists any earlier articles promoted retroactively.

With LLM verification off, `OllamaClient.verifyCluster` returns "confirmed" with the reason `Vector-only mode (LLM verify off)`. Step 4 still appears, so the trace has the same shape in both modes.

**Example** (illustrative, not copied from a run): the third article in a burst, with two earlier matches and verification off.

```
1. Embedded headline + body into 768-dim vector
2. Searched 5 candidates in 120s rocksdb-exact window; best cosine similarity = 0.951 (threshold 0.75)
3. Matched 2 neighbor(s) >= 0.75 -> cluster size = 3 (min required = 3)
4. Verification: Vector-only mode (LLM verify off)
5. DECISION: BREAKING -> emitted to news-breaking + retroactively promoted 2 earlier article(s): ...
```

**In the GUI.** The 4-column view's decision column shows the similarity meter against the threshold line, the matched neighbours, cluster progress (for example `2/3`), retroactive badges and the step list. The lane view's inspector shows the same steps and, in LLM mode, the verifier's verdict.

**Design notes:**

- The trace comes from the same code path as the decision, so it cannot disagree with it. It explains the decision but does not independently check it.
- `evaluatedAtEpochMs` uses the wall clock, while the forwarded record uses the article's event time. In a replay or a delayed run, the two can differ.
- `steps` is a list of formatted strings. That keeps the trace readable but hard to query. Structured fields for each decision input would make comparisons between backends easier to automate.

---

## AI Breaking Briefs

Once a cluster is detected, the local LLM writes a short brief for it: a headline and a 2–3 sentence summary written from the reports only. The brief is published to `news-breaking-summaries` and shown in the GUI. It runs separately from detection, so it doesn't slow the detector and doesn't change precision, recall or F1.

How it works:

- **Input:** `BreakingBriefWriter`, running in the dashboard, watches the primary `news-breaking` alerts. Alerts that share article IDs form one cluster, so a retroactive alert joins the cluster it belongs to.
- **Timing:** a cluster waits `BREAKING_BRIEF_DEBOUNCE_MS` (4 seconds by default) after its latest alert, so the brief covers every report that joined. If more reports arrive later, the brief is regenerated with a higher `version`, and the GUI keeps the newest version.
- **Model:** the generator's model (`OLLAMA_MODEL`, `llama3:latest` by default), prompted to use only facts stated in the reports. Each brief uses up to 6 reports, and each report is truncated to 500 characters.
- **Restart safety:** alerts detected before the dashboard started are ignored, so restarting the dashboard does not regenerate old briefs. Existing briefs reload from `news-breaking-summaries`, like the other topics.
- **Clear View keeps the briefs:** the GUI keeps every brief from the current dashboard session, across runs and Clear View. **Reset** deletes them from `news-breaking-summaries` and clears them from the GUI, like the rest of the demo data.
- **Versions:** each cluster is re-published as it grows, so the topic holds every version. The GUI shows only the newest version of each cluster.
- **Scope:** briefs cover only the primary `news-breaking` topic: the RocksDB detector in All 4 mode, or the selected backend's primary detector in single-backend mode. The LLM-verified (`news-breaking-llm`) and side-by-side topics don't get briefs.

In the 4-Column View, the briefs sit above the breaking-alert list in column 4, newest first, in a panel that scrolls. In the Pipeline Lane View, a strip sits between the KPI bar and the lanes and scrolls sideways. Both views show every brief since the last Reset.

Example from a 4-minute run with the RocksDB backend (8 alerts across 2 clusters, F1 100%):

> **Volcanic Eruption in Iceland Grounds Flights Across Northern Europe**
> *Synthesised from 4 reports.* A sudden and powerful volcanic eruption in Iceland sent a massive ash plume into the atmosphere, prompting authorities to ground all commercial flights across northern Europe until further notice.

## Vector Store Backends

### Pluggable Multi-Backend Design

`BreakingNewsProcessor` delegates all window storage and similarity search to a narrow 5-method `VectorWindowStore` interface (`backendName`, `search`, `upsert`, `markEmitted`, `evictOlderThan`). Everything else—Ollama embeddings, cosine threshold clustering, retroactive promotion of earlier cluster members, optional Stage-2 LLM verification, and per-article decision traces—is completely backend-agnostic.

`VectorStoreFactory` selects and constructs the backend from `VECTOR_BACKEND` (or from the GUI's **Backend** dropdown), and tells `NewsRoutingTopology` via `needsKafkaStateStore()` whether to register the RocksDB state store. Adding another vector database (e.g. OpenSearch, Redis/Valkey, Milvus) only requires implementing `VectorWindowStore` and adding one branch to `VectorStoreFactory`.

| Backend | Setting | How search works | Needs |
|---|---|---|---|
| **RocksDB** (default) | `VECTOR_BACKEND=rocksdb` | Exact cosine similarity over every window entry (brute force) in a Kafka Streams state store | Nothing extra |
| **Qdrant** | `VECTOR_BACKEND=qdrant` | Qdrant REST API (`/points/query`) over a cosine collection with indexed `eventTimeMs`. Exact on small collections, approximate (HNSW) on large ones; `wait=true` avoids refresh lag | A Qdrant server at `QDRANT_URL` (no Java client library needed) |
| **PostgreSQL + pgvector** | `VECTOR_BACKEND=pgvector` | Standard JDBC (`org.postgresql:postgresql`) using pgvector's cosine distance operator (`1 - (embedding <=> ?::vector)`) and a B-tree index on `event_time_ms` | PostgreSQL + `pgvector` at `PGVECTOR_JDBC_URL` |
| **OpenSearch** | `VECTOR_BACKEND=opensearch` | OpenSearch REST API (`/_search` with `knn` query + `eventTimeMs` range filter) over a `knn_vector` (`cosinesimil`, Lucene HNSW) index; exact cosine similarity is computed in Java from hit vectors so thresholds match the other backends; `refresh=wait_for` avoids refresh lag | Local OpenSearch (with `opensearch-knn`) or Instaclustr managed OpenSearch at `OPENSEARCH_URL` (no Java client library needed) |
| **All 4 (side-by-side)** | GUI Backend dropdown → `All 4` | Runs RocksDB, Qdrant, pgvector, and OpenSearch simultaneously as 4 independent Kafka Streams apps on the exact same `news-unsorted` stream | Qdrant, PostgreSQL + `pgvector`, and OpenSearch all running |

**Running Qdrant locally** (native macOS binary on Apple Silicon, no Docker needed):

```bash
mkdir -p ~/qdrant-demo && cd ~/qdrant-demo
curl -sL -o qdrant.tar.gz https://github.com/qdrant/qdrant/releases/download/v1.20.4/qdrant-aarch64-apple-darwin.tar.gz
tar -xzf qdrant.tar.gz && mkdir -p storage
QDRANT__STORAGE__STORAGE_PATH=$HOME/qdrant-demo/storage ./qdrant      # leave running; REST on :6333

curl http://localhost:6333/collections                                # {"result":{"collections":[]},"status":"ok",...}
```

Intel Macs should use `qdrant-x86_64-apple-darwin.tar.gz` from the same release. Where Docker is available, `docker run -p 6333:6333 qdrant/qdrant` does the same job.

**Using it.** Set `VECTOR_BACKEND=qdrant` for the detectors. The Web GUI server passes its environment on to the detectors it launches, so starting the dashboard with the variable set is enough:

```bash
VECTOR_BACKEND=qdrant java -cp "$DEMO_CP" local.newsdemo.DemoDashboardServerMain
```

The Streams log shows the backend on startup (`vectorStore=qdrant (...)`), and each decision trace reads `Searched N candidates in 120s qdrant window`. Both Web GUI views show the active backend in the header (for example "Vector store: Qdrant"), taken from `VECTOR_BACKEND` on the dashboard process.

**Notes on the Qdrant backend**

- **Writes wait for completion.** Each article is searchable as soon as it's stored, so there's no index-refresh lag between a burst's first and later articles.
- **One collection per detector.** The default name is `news_window_<STREAMS_APP_ID>`, so the vector-only and LLM detectors never read each other's data.
- **Eviction** deletes points older than the window every 10 seconds, the same as RocksDB.
- **Retroactive alerts** use the `emittedAsBreaking` payload flag, updated in place.
- **Cleanup.** The Web GUI **Reset** clears the Kafka topics but does not delete Qdrant collections yet. Remove old ones with `curl -X DELETE http://localhost:6333/collections/<name>`.

**Running PostgreSQL + pgvector locally (macOS, Homebrew):**

```bash
brew install postgresql@18 pgvector
brew services start postgresql@18
/opt/homebrew/opt/postgresql@18/bin/createdb newsdemo
/opt/homebrew/opt/postgresql@18/bin/psql -d newsdemo -c "CREATE EXTENSION IF NOT EXISTS vector;"
```

Then start the dashboard (or Streams detectors) with `VECTOR_BACKEND=pgvector`:

```bash
VECTOR_BACKEND=pgvector java -cp "$DEMO_CP" local.newsdemo.DemoDashboardServerMain
```

Each detector creates its own `news_window_<STREAMS_APP_ID>` table automatically on the first article (once the embedding dimension is known) and evicts expired rows every 10 seconds.

**Running OpenSearch locally (macOS, Homebrew):**

```bash
brew install opensearch

# Homebrew's core bottle does not bundle opensearch-knn; install the matching version from Maven Central:
/opt/homebrew/opt/opensearch/bin/opensearch-plugin install --batch \
  https://repo1.maven.org/maven2/org/opensearch/plugin/opensearch-knn/3.10.1.0/opensearch-knn-3.10.1.0.zip

brew services start opensearch
curl http://localhost:9200                                            # confirms OpenSearch is up
```

Then start the dashboard (or Streams detectors) with `OPENSEARCH_URL=http://localhost:9200` (local Homebrew OpenSearch serves plain HTTP, whereas the default `OPENSEARCH_URL` is `https://localhost:9200`):

```bash
VECTOR_BACKEND=opensearch OPENSEARCH_URL=http://localhost:9200 \
  java -cp "$DEMO_CP" local.newsdemo.DemoDashboardServerMain
```

**Using Instaclustr Managed OpenSearch:**

Instaclustr managed OpenSearch serves HTTPS on port `9200` with HTTP Basic Auth and includes the `opensearch-knn` plugin out of the box. Allowlist your machine's public IP in the Instaclustr cluster firewall, then pass `OPENSEARCH_URL`, `OPENSEARCH_USER`, and `OPENSEARCH_PASSWORD`:

```bash
VECTOR_BACKEND=opensearch \
OPENSEARCH_URL=https://<your-cluster-host>:9200 \
OPENSEARCH_USER=<user> \
OPENSEARCH_PASSWORD=<password> \
  java -cp "$DEMO_CP" local.newsdemo.DemoDashboardServerMain
```

Each detector creates its own lowercase `news-window-<STREAMS_APP_ID>` k-NN index automatically on the first article, waits for refresh on writes (`refresh=wait_for`), and evicts expired documents every 10 seconds via `_delete_by_query`.

**Testing all backends.** `mvn test` runs the topology scenario on RocksDB. Set `QDRANT_URL`, `PGVECTOR_JDBC_URL`, and/or `OPENSEARCH_URL` to run the same scenario and assertions on those backends too:

```bash
QDRANT_URL=http://localhost:6333 \
PGVECTOR_JDBC_URL=jdbc:postgresql://localhost:5432/newsdemo \
OPENSEARCH_URL=http://localhost:9200 \
  mvn test
```

## Web GUI Guide

The dashboard server (`DemoDashboardServerMain`) serves two views on `http://localhost:8080`, both fed live by Server-Sent Events from Kafka:

| View | URL | Best for |
|---|---|---|
| **4-Column View** | `http://localhost:8080/` | Detailed inspection: routing topics, decision traces, KPIs |
| **Pipeline Lane View** | `http://localhost:8080/lanes` | Presenting: stories visibly moving left to right through the pipeline |

Both views share the same backend state, the same run-status pill, the Detector View dropdown, the Ground Truth toggle and the A/B KPI bar. Use the button in the top bar to switch between them.

### Switching Backends & Side-by-Side Comparison in the Web GUI

Both views (`/` and `/lanes`) include a **Backend** dropdown in the top bar (`POST /api/backend`) with **RocksDB (exact)**, **Qdrant**, **PostgreSQL + pgvector**, **OpenSearch**, and **All 4 (side-by-side)**:

- Switching backends stops any warm detectors so the next **▶ Start** launches the newly selected backend(s), and broadcasts `backendChanged` via SSE to update the header badge and labels across all open tabs.
- The dropdown is disabled while a run is active.
- The **Detector view** dropdown follows the Backend, so it only offers views that have data for the selected backend. In single-backend mode (RocksDB, Qdrant, pgvector or OpenSearch) it offers **Primary (`news-breaking`)** and **Vector + LLM verify (`news-breaking-llm`)**. In **All 4 (side-by-side)** mode it offers **RocksDB (`news-breaking`)**, **Qdrant**, **pgvector** and **OpenSearch**, and the LLM verifier is not offered because the side-by-side run doesn't start an LLM detector. Changing the backend rebuilds the dropdown, and if the current view isn't valid for the new backend it falls back to the primary view. This matters because a view with no matching run shows stories in the Generated column only, since nothing writes to its breaking topic.
- In **All 4 (side-by-side)** mode, **▶ Start** launches 4 Kafka Streams detectors on the same `news-unsorted` stream (`news-breaking` for RocksDB, `news-breaking-qdrant` for Qdrant, `news-breaking-pgvector` for pgvector, `news-breaking-opensearch` for OpenSearch). The KPI comparison card automatically switches to show **RocksDB · Qdrant · pgvec · OS** F1 scores side by side, and the **Detector view** dropdown lets you inspect any backend's decisions and alerts.
- **When the LLM verifier runs:** In **single-backend mode** (`RocksDB`, `Qdrant`, `pgvector`, or `OpenSearch`), **▶ Start** launches 2 detectors: the primary vector-only detector (`news-breaking`) and a second Stage-2 LLM verifier (`news-breaking-llm`, `BREAKING_LLM_VERIFY=true`). In **All 4 (side-by-side)** mode, **▶ Start** launches 4 vector-only detectors—one per backend—and does **not** start an LLM verifier (so the LLM metrics show 0% and are ignored in that mode).
- **Backend health checks & preflight status (`BackendHealthChecker`, `GET /api/backends/health`):**
  - The **Vector store** pill in the top bar (next to the title and run-status pill) turns **green** (`● Vector store: …`) when the selected backend(s) are healthy, or **red** (`● Vector store: … (<name> down)`) when any required backend is unreachable or misconfigured. Hovering shows the status of all 4 backends (`✓` / `✗` + detail); **clicking the pill** re-runs the health checks on demand.
  - Each option in the **Backend** dropdown is annotated with `✓` or `✗ (down)`, and **All 4 (side-by-side)** shows how many backends are ready (e.g. `All 4 (side-by-side) — 4/4 ready`).
  - Pressing **▶ Start** runs a preflight check (`RocksDB` always ready; `Qdrant` `GET /collections`; `pgvector` JDBC + `vector` extension check; `OpenSearch` `GET /_cat/plugins` + `opensearch-knn` plugin check). If a required backend is down or misconfigured, the server refuses the run with HTTP `409` and the GUI displays the exact reason instead of starting a silent 0% F1 run.

### Run Controls (Start / Pause / Stop)

Both views have run buttons in the top bar, so a demo can be started from the browser without a terminal:

| Button | What it does |
|---|---|
| **▶ Start** | Runs backend health preflight checks, starts the required Kafka Streams detectors if they are not already running (2 detectors in single-backend mode: vector-only + vector + LLM; or 4 vector-only detectors in All 4 mode, with no LLM verifier), waits until they are `RUNNING`, then launches the generator for a 4-minute run at 12 articles/min. Start is disabled while a run is active. |
| **❚❚ Pause / ▶ Resume** | Suspends the generator process with `SIGSTOP` and resumes it with `SIGCONT`. No new articles are published while paused; the detectors keep processing what is already in the topics. |
| **■ Stop** | Terminates the generator immediately and publishes `STOPPED` to `news-run-status`. The run-status pill turns red. |
| **↺ Reset** | Returns to a clean slate. After a confirmation prompt, it stops the generator and both detectors, deletes every record from all demo topics (including `news-ground-truth`, `news-run-status` and `news-breaking-summaries`), and clears the view and the AI briefs. The next Start begins from empty topics with fresh detector state. |

Notes:

- The detectors stay warm between runs. The first Start takes roughly 10–20 seconds while the Streams apps reach `RUNNING`; later Starts are immediate.
- Start clears the dashboard view before the new run begins, but it does not touch the Kafka topics. Records from earlier runs stay in the topics, so the topics accumulate across runs. Use **Clear View** to empty the screen only, or **Reset** to wipe the screen and the Kafka topics. Reset is destructive and cannot be undone.
- AI breaking briefs stay on screen across Start, Stop and Clear View. Only **Reset** removes them, from both the screen and the `news-breaking-summaries` topic.
- After **Stop**, the stopped run's cards stay on screen until the next Start or Clear View. Start is available again. Pause, Resume and Stop are disabled until a new run starts.
- Run controls are served by the dashboard server (`POST /api/run/start`, `/api/run/pause`, `/api/run/resume`, `/api/run/stop`, `/api/run/reset`). Generator logs go to `$TMPDIR/news-demo-run/generator-<runId>.log`, and detector logs to `streams-vector-<ts>.log` and `streams-llm-<ts>.log` in the same folder.
- The dashboard server must be running (`DemoDashboardServerMain`) and the Kafka broker and Ollama must be up, as in the normal demo setup.

### Pipeline Lane View (`/lanes`)

Three lanes, left to right:

1. **Generated** (`news-unsorted`): stories land here as Llama3 writes them. Each story is held here for a configurable **Hold** time (0s, 2.5s, 5s default, or 8s) so viewers can read it before it moves. While a story is waiting, it shows a pulsing amber **`classifying…`** badge, which stays on until its decision arrives and the hold time has passed.
2. **Classified & Routed** (`news.<category>` plus the RocksDB window): stories slide in once Kafka Streams has evaluated them, showing their cosine similarity, cluster progress (`c1/3`, `c2/3`) and routed category badges.
3. **Breaking Detected** (`news-breaking` or `news-breaking-llm`): a story moves here when a cluster reaches the minimum size. The triggering story is marked `TRIGGERED`, and earlier cluster members that are promoted retroactively are marked `RETROACTIVE`, with a red glow.

Click any story to open the **inspector** at the bottom of the page. It shows the full text, ground-truth label (if the toggle is on), the decision steps, and in LLM mode the verifier's verdict.

Use the **Detector view** dropdown to switch the lanes between detectors. Its options follow the Backend (see above): vector-only and vector + LLM in single-backend mode, or RocksDB, Qdrant, pgvector and OpenSearch in All 4 mode. Use the **Show Ground Truth** toggle to hide or reveal the answer key.

Above the lanes, an **AI Breaking Briefs** strip shows one card per detected cluster (headline, summary, and collapsible source headlines). The strip sits between the KPI bar and the lanes, and only scrolls sideways when the cards don't fit the window width. Apart from that strip, the Pipeline Lane View is designed for projection. The lanes have no scrolling panels and use animation only for live events. Initial page loads show existing stories in their current lane without replaying the animations.

### 4-Column View (`/`)



- **Top Bar:**
  - **Run Status Pill:** transitions from `IDLE` → `LIVE · X / 48 articles` (green) → `FINISHED · 48 / 48 articles` (blue) via `news-run-status`.
  - **Detector View Dropdown:** switches Columns 2 & 4 between the detectors for the selected Backend. In single-backend mode that is **Vector-only (`news-breaking`)** or **Vector + LLM verify (`news-breaking-llm`)**, which also displays each purple **LLM verdict** box. In All 4 mode it is **RocksDB**, **Qdrant**, **pgvector** or **OpenSearch** (`news-breaking-<backend>`).
  - **Show Ground Truth (No Cheating) Toggle:** hides/reveals ground-truth badges (`TRUTH: BREAKING`, `TRUE POSITIVE`, `FALSE POSITIVE`) and the per-story scorecard.
  - **Clear View:** clears the in-memory dashboard state between runs. AI breaking briefs stay on screen; only **Reset** removes them.
- **KPI Strip:** live **Articles**, **Precision**, **Recall**, **F1**, **Confusion Matrix (TP/FP/FN/TN)**, **Breaking Stories**, and the **A/B: Vector vs. LLM** F1 comparison card.
- **4-Column Live View:**
  1. **Generated News Stream (`news-unsorted`)** — click any article to highlight it across all columns.
  2. **Detector Decision Steps (`news-detector-trace`)** — cosine similarity meter vs. threshold line, matched neighbors, cluster progress (`1/3` → `3/3`), retroactive promotion badges, and step-by-step trace.
  3. **Content-Based Routing (20 `news.<category>` topics)** — live topic tiles that flash green on arrival; click any tile to inspect routed articles.
  4. **Detected Breaking News (`news-breaking`)** — an **AI Breaking Briefs** panel at the top (headline, summary, and a collapsible list of source headlines for each cluster, newest first; hidden until the first brief arrives), then the per-story detection latency scorecard + direct & retroactive alerts.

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
| `VECTOR_BACKEND` | `rocksdb` | Streams | Window storage and search: `rocksdb` (embedded), `qdrant`, `pgvector`, or `opensearch` |
| `QDRANT_URL` | `http://localhost:6333` | Streams | Qdrant REST endpoint (used when `VECTOR_BACKEND=qdrant`) |
| `QDRANT_COLLECTION` | `news_window_<STREAMS_APP_ID>` | Streams | Qdrant collection name; the default keeps the two detectors separate |
| `QDRANT_CANDIDATE_LIMIT` | `200` | Streams | Maximum neighbours Qdrant returns per search |
| `PGVECTOR_JDBC_URL` | `jdbc:postgresql://localhost:5432/newsdemo` | Streams | PostgreSQL JDBC URL (used when `VECTOR_BACKEND=pgvector`) |
| `PGVECTOR_USER` | current OS user | Streams | PostgreSQL username |
| `PGVECTOR_PASSWORD` | *(empty)* | Streams | PostgreSQL password |
| `PGVECTOR_TABLE` | `news_window_<STREAMS_APP_ID>` | Streams | Table name; the default keeps the two detectors separate |
| `PGVECTOR_CANDIDATE_LIMIT` | `200` | Streams | Maximum neighbours pgvector returns per search |
| `OPENSEARCH_URL` | `https://localhost:9200` | Streams | OpenSearch REST endpoint (use `http://localhost:9200` for local Homebrew OpenSearch, or `https://<host>:9200` for Instaclustr) |
| `OPENSEARCH_USER` | *(empty)* | Streams | HTTP Basic Auth username (required for Instaclustr managed OpenSearch; omit for unauthenticated local OpenSearch) |
| `OPENSEARCH_PASSWORD` | *(empty)* | Streams | HTTP Basic Auth password |
| `OPENSEARCH_INDEX` | `news-window-<STREAMS_APP_ID>` | Streams | Lowercase k-NN index name; the default keeps detectors separate |
| `OPENSEARCH_CANDIDATE_LIMIT` | `200` | Streams | Maximum neighbours OpenSearch returns per search |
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
| `BREAKING_BRIEF_DEBOUNCE_MS` | `4000` | Dashboard | Wait after the latest alert in a cluster before its AI brief is written |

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

**Regional background prompts (current generator, `All 4 (side-by-side)`, 4-minute run, 48 articles, 2 breaking bursts):**

| Backend | TP | FP | FN | TN | Precision | Recall | F1 |
|---|---:|---:|---:|---:|---:|---:|---:|
| RocksDB (exact) | 8 | 0 | 0 | 40 | 100.0% | 100.0% | 100.0% |
| Qdrant | 8 | 0 | 0 | 40 | 100.0% | 100.0% | 100.0% |
| pgvector | 8 | 0 | 0 | 40 | 100.0% | 100.0% | 100.0% |
| OpenSearch | 8 | 0 | 0 | 40 | 100.0% | 100.0% | 100.0% |

The background articles now name a region and local places, for example *"Kenyan Police Arrest Suspects in Theft of Medical Supplies from Nairobi Hospital"*. The change was motivated by a small offline test with `llama3` and `nomic-embed-text`, using one article per city across 8 cities in each arm. Mean pairwise similarity among background crime stories fell from `0.840` with no location, to `0.720` with a city name, to `0.670` with city-level local detail (only 1 of 28 pairs stayed above the `0.75` threshold, against 27 of 28 with no location). Burst articles about one event still scored `0.865–0.938` with local detail, so clustering held. This is a single run with two breaking stories, so the 100% scores are one sample rather than a benchmark. Runs vary, and more runs are needed before drawing firm conclusions.

**Live 3-way backend comparison (`All 3 (side-by-side)`, 2-minute run, 24 articles, 1 breaking burst of 4 articles):**

| Backend | Decisions | Breaking Alerts | TP | FP | FN | F1 |
|---|---:|---:|---:|---:|---:|---:|
| **RocksDB (exact)** | 24 | 4 | 4 | 0 | 0 | **100.0%** |
| **Qdrant** | 24 | 4 | 4 | 0 | 0 | **100.0%** |
| **PostgreSQL + pgvector** | 24 | 4 | 4 | 0 | 0 | **100.0%** |

All three backends agreed on the exact same 4 breaking article IDs. At demo window sizes (~24 articles), Qdrant and pgvector search exhaustively and match exact RocksDB; differences in ANN recall and search latency only emerge at much larger window sizes (thousands to hundreds of thousands of vectors).

---

## Code Size & Kafka Streams Complexity

**Languages:** Java 17 (backend: Kafka Streams, generator, evaluator, dashboard server), vanilla HTML/CSS/JavaScript (Web GUI, no framework or build step), Bash (topic creation), Maven (build).

| Area | Files | Lines |
|---|---:|---:|
| Java main code | 29 | 3,797 |
| Java unit test | 1 | 151 |
| Web GUI (JS, CSS, HTML) | 5 | 2,904 |
| Bash topic script | 1 | 54 |
| **Total source** | | **6,906** |
| `pom.xml` | 1 | 84 |

Line counts include comments and blank lines. The largest Java files are `DemoDashboardServerMain.java` (713), `DemoRunController.java` (384) and `NewsGeneratorProducerMain.java` (295). `BreakingBriefWriter.java` (179) holds the AI brief logic. `OpenSearchVectorWindowStore.java` (258), `QdrantVectorWindowStore.java` (237), `PgVectorWindowStore.java` (219) and `BreakingNewsProcessor.java` (225) hold the vector-search backends and processor logic.

**How complex is the Kafka Streams DSL part?**

- **DSL (`NewsRoutingTopology.java`, 147 lines including comments and setup):** about a dozen DSL calls: a `stream()` source, a `flatMap` that validates and dedupes categories, a dynamic-topic `to()` using a `TopicNameExtractor`, a `process()` hookup, and two filter-then-`to()` chains for breaking alerts and decision traces. The only custom serde is the 49-line `JsonSerde`.
- **Processor API (`BreakingNewsProcessor.java`, 225 lines):** this is where the complexity lives. It asks a pluggable `VectorWindowStore` for similar articles (a RocksDB scan of the whole window by default, or Qdrant with `VECTOR_BACKEND=qdrant`), forwards records manually (including retroactive alerts for earlier cluster members), schedules window eviction with a wall-clock punctuator, and builds a per-article decision trace. Keeping storage behind an interface means the topology's Processor API code didn't need to change when Qdrant was added.

Kafka Streams' built-in windowed aggregations can't express "find vectors similar to this one within the window," so the custom processor is needed. The DSL handles routing and wiring; the processor is where the logic and most of the debugging effort sit.

## Kafka Streams vs. Kafka Clients

Kafka offers two ways to write a consuming application. **Kafka Streams** is a library that manages state, timers, and recovery for you. **Kafka clients** (the plain producer and consumer APIs) give you the log and leave the rest to your code. This project uses Streams for the detector by default and keeps the external vector stores for comparison.

| Concern | Kafka Streams | Kafka clients |
|---|---|---|
| Windowed state | Built in (RocksDB state store per partition) | You build it, or use an external store |
| State recovery | Automatic, from a changelog topic | Replay the input topic (`offsetsForTimes`) or restore from your own store |
| Timers | Punctuators (event time or wall clock) | `ScheduledExecutorService` or a check in the poll loop |
| Exactly-once | Built in (`processing.guarantee=exactly_once_v2`) | Kafka-to-Kafka only, via transactions; external writes are not covered |
| Partition assignment and rebalancing | Managed | Managed by the consumer group, but state handling on rebalance is yours |
| Dynamic routing (20 category topics) | One `flatMap` with a `TopicNameExtractor` | A few lines of producer code |
| Blocking calls (Ollama, HTTP, JDBC) | Run on stream threads, so slow calls can trigger rebalances | Full control: batch, run concurrently, or use async I/O |
| Language | JVM only | Any language with a Kafka client |
| Testing | `TopologyTestDriver` runs without a broker | Usually needs a broker or a mock |

**Pros of Kafka Streams**

- Window state, timers, recovery and exactly-once come built in, and they are the hard parts to get right.
- The DSL makes routing and simple transforms short and readable.
- Standby replicas and changelog-backed state give fast failover.
- `TopologyTestDriver` allows fast unit tests with no broker.

**Cons of Kafka Streams**

- State is partition-local, so a global similarity search across partitions needs either a single key or an external store.
- The Processor API is verbose, and the topology is harder to debug than straight-line code.
- Blocking calls to Ollama or a vector DB sit on stream threads. Under load they can exceed `max.poll.interval.ms` and cause rebalances.
- The framework has a large configuration surface, and RocksDB tuning and disk I/O are yours to manage.
- Calls to external systems fall outside the exactly-once guarantee.

**Pros of Kafka clients**

- You control threading, batching and async I/O, so embedding and search can run in parallel.
- Shared external state is simple to set up across instances.
- The model is explicit: no hidden state, timers or topology.
- Any language can use them, and the footprint is smaller.

**Cons of Kafka clients**

- You build windowing, eviction, recovery and rebalance handling yourself, which is where bugs like the mixed time-base issue tend to appear.
- Exactly-once covers only Kafka-to-Kafka writes.
- There is more code to write and test, and no built-in fault-tolerant state.

**For this project:** the detector's window is small and fits in one partition, so Streams with RocksDB is the simplest correct option. Clients would make more sense if the detector had to run across many instances against a shared store, or if embedding and search needed async concurrency.

---

## Plain Kafka Client Sketch (pgvector)

This is a sketch of how the detector would look as a plain Kafka client with pgvector holding the window. It is **not** implemented in this repository. The project's Streams detector uses `PgVectorWindowStore`, which runs the same SQL. Helper methods such as `embed`, `toVectorLiteral`, `toJson`, `markEmitted`, `alertRecord` and `traceRecord` are left undefined.

```java
// Setup: one JDBC connection (or a pool) and the Kafka consumer/producer.
Connection db = DriverManager.getConnection(jdbcUrl, user, password);
consumer.subscribe(List.of("news-unsorted"));   // no ConsumerRebalanceListener needed for state
ScheduledExecutorService evictor = Executors.newSingleThreadScheduledExecutor();
long[] maxEventSeen = {0L};                      // event-time watermark, used for eviction

while (running) {
    for (ConsumerRecord<String, NewsItem> rec : consumer.poll(Duration.ofMillis(500))) {
        NewsItem item = rec.value();
        long eventTime = rec.timestamp();
        maxEventSeen[0] = Math.max(maxEventSeen[0], eventTime);
        float[] vec = embed(item.embeddingText());          // Ollama call (blocking)
        String vecLit = toVectorLiteral(vec);               // "[0.12,-0.03,...]"

        // 1. Search the shared window (global across partitions and instances)
        List<Hit> hits = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT article_id, emitted_as_breaking, item_json, 1 - (embedding <=> ?::vector) AS sim "
              + "FROM news_window WHERE event_time_ms >= ? AND article_id <> ? "
              + "ORDER BY embedding <=> ?::vector LIMIT 200")) {
            ps.setString(1, vecLit);
            ps.setLong(2, eventTime - windowMs);
            ps.setString(3, item.articleId());
            ps.setString(4, vecLit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getDouble(4) >= threshold) {
                        hits.add(new Hit(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getDouble(4)));
                    }
                }
            }
        }
        int clusterSize = hits.size() + 1;
        boolean breaking = clusterSize >= minClusterSize;

        // 2. Store the article (idempotent: keyed by article_id)
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO news_window (article_id, event_time_ms, emitted_as_breaking, item_json, embedding) "
              + "VALUES (?, ?, ?, ?, ?::vector) ON CONFLICT (article_id) DO UPDATE SET "
              + "emitted_as_breaking = EXCLUDED.emitted_as_breaking, embedding = EXCLUDED.embedding")) {
            ps.setString(1, item.articleId());
            ps.setLong(2, eventTime);
            ps.setBoolean(3, breaking);
            ps.setString(4, toJson(item));
            ps.setString(5, vecLit);
            ps.executeUpdate();
        }

        // 3. Retroactive promotion and alerts (mark first, then send)
        if (breaking) {
            for (Hit h : hits) {
                if (!h.emitted()) {
                    markEmitted(db, h.articleId());          // UPDATE ... SET emitted_as_breaking = TRUE
                    producer.send(alertRecord(h.articleId(), /* retroactive */ true));
                }
            }
            producer.send(alertRecord(item.articleId(), /* retroactive */ false));
        }
        producer.send(traceRecord(item, hits, clusterSize, breaking));
    }

    consumer.commitSync();                              // commit only after the DB writes above
}

// 4. Eviction, driven by the event-time watermark rather than the wall clock
evictor.scheduleAtFixedRate(() -> {
    try (PreparedStatement ps = db.prepareStatement(
            "DELETE FROM news_window WHERE event_time_ms < ?")) {
        ps.setLong(1, maxEventSeen[0] - windowMs);
        ps.executeUpdate();
    } catch (SQLException e) { throw new IllegalStateException(e); }
}, 10, 10, TimeUnit.SECONDS);
```

**What this version shows:**

- **No replay on restart.** The consumer resumes from its committed offset, and the window is already in the table. This is the main simplification over the plain-client RocksDB version.
- **The window is global.** Every instance searches the same table, so a burst split across partitions still clusters. The trade-off is a race: two instances can each miss the other's article if their inserts have not committed yet.
- **Commit after writing.** Committing offsets after the database writes gives at-least-once processing. A crash can replay some articles. The upserts are idempotent, but alerts can be sent twice. Sending the alert after `markEmitted` makes duplicates more likely than dropped alerts, which suits a demo. Exactly-once would need the alerts and the offsets in one transaction, and the Postgres write sits outside it.
- **Eviction uses the event-time watermark.** The cutoff and the search both use event time, matching the fix in `BreakingNewsProcessor`. The watermark only moves forward, so a lagging consumer evicts less, not more.
- **No vector index.** The table has only a B-tree on `event_time_ms`, so `ORDER BY embedding <=> ...` is an exact scan over the rows in the window. An HNSW index would make the search approximate and faster at large sizes, which is a separate decision.

---

## What We Learned

Building this demo showed that the difficult part of a streaming AI system is not the plumbing. It is defining what "similar" and "breaking" mean, and measuring whether the system gets that right.

1. **Kafka Streams doesn't do similarity search, so the logic moves into the Processor API.** The DSL handles routing well: one `flatMap`, a dynamic `TopicNameExtractor` for the 20 categories, and a few filter-and-send chains. "Find articles similar to this one in the last two minutes" does not fit windowed aggregations, so `BreakingNewsProcessor` holds most of the logic.

2. **Putting the vector store behind an interface made backends easy to swap.** Adding Qdrant and pgvector did not change the topology or the detection logic. The changes were new `VectorWindowStore` implementations and one branch in the factory. The shared unit scenario passes on all three backends.

3. **The similarity threshold matters more than the database.** Generic crime articles scored about `0.875` against each other, while true bursts scored `0.93–0.96`. With a threshold of `0.75`, "same category" clears the cutoff and is counted as "same event", which caused the false positives. Vector similarity measures topical closeness, not whether two articles describe the same event. The Stage-2 LLM verifier did not fix this, because a loose question gets a loose answer.

4. **Ground truth on a separate topic keeps the evaluation honest.** Because labels never reach the detector, precision and recall are real measurements. The same design also shows where the numbers flatter the system: the synthetic bursts are very distinct from the background. A 100% F1 on 24 articles says little about production accuracy.

5. **At demo scale, the three backends produce identical results.** With about 24 vectors in the window, Qdrant and pgvector search exhaustively and match RocksDB exactly. The differences that matter (approximate recall, latency, operational cost) appear only at much larger window sizes, which have not been tested. The comparison shows the abstraction works, not which backend is better.

6. **Embedding is a shared, expensive step, and it is duplicated.** In All 4 mode, each detector calls Ollama for every article. The vectors also lock the system to one model: changing the model changes the dimension, which breaks existing Qdrant collections and pgvector tables. A better design is one embedding stage that writes `(articleId, vector)` to a topic, which the detectors then consume.

7. **Window semantics must be defined explicitly in every store.** Eviction is driven by the event-time watermark (see item 10), not the wall clock. The 7 vectors missing from the Qdrant run were the 2-minute window working as intended, but confirming that took analysis. Each store has its own window behaviour, so the definition should be written down once and enforced everywhere.

8. **Retroactive alerts need state and have a cost.** Promoting earlier articles requires them to still be in the window. Downstream consumers must also handle alerts that are sent and later superseded.

9. **Observability was part of the design.** The per-article decision traces and the lane view were the most useful debugging tools. Streaming systems are hard to understand from logs alone, so making the flow visible was necessary, not decorative.

10. **Search and eviction must share one clock. We got this wrong, then fixed it.** The search used each article's event time, but eviction ran on the wall clock (`wallClock - windowMs`). Normal demo runs keep up in real time, so the two clocks agree and the bug stays hidden. If the detector falls behind, or replays old records after a restart, the wall clock runs ahead of the event times being processed, and articles still inside the window get evicted early. That causes missed clusters. The fix was to track an event-time watermark (the highest event time seen so far) and evict relative to it, so both operations use the same clock. Lesson: when a window is defined by time, decide which clock defines it and use that clock everywhere, and test with lagging or replayed timestamps, not just live-paced data.

**A caution on the vector database.** At about 12 articles per minute and a 2-minute window, an in-memory list would work. An external store is justified by shared state across instances and by scale, and this demo tests neither.

**Next steps:**

- Build a hard-negative test set: same-category stories that are not the same event.
- Benchmark at scale with precomputed vectors (for example 1k, 10k and 100k) to measure recall and latency.
- Move embedding into its own stage, so the three detectors share it.

---

## Limitations & Next Steps

- **Single-partition state store:** the RocksDB `breaking-window-store` is partition-local in Kafka Streams. All topics use `1` partition here. Scaling out would need either a shared external vector index (the Qdrant backend, `VECTOR_BACKEND=qdrant`, is a candidate but has not been tested across partitions) or a global or repartitioned clustering strategy.
- **Qdrant cleanup in Reset:** the Web GUI **Reset** does not yet delete Qdrant collections, so they accumulate across runs.
- **Direct similarity only (no transitive chaining):** Retroactive alerts match articles directly similar to the triggering article; they do not perform multi-hop graph clustering.
- **Fixed scenario order:** `NewsGeneratorProducerMain` cycles through 5 built-in breaking scenarios in order (randomizing slot positions and LLM wording each run).
- **Prompt & threshold tuning:** Raising `BREAKING_SIMILARITY_THRESHOLD` (e.g. `0.88–0.90`) or tightening the Stage-2 LLM prompt to require shared named entities/locations/incidents—and adding deliberate "hard negative" background stories—are natural next experiments.
- **Embedding cost in side-by-side mode:** each detector embeds every article independently, so `All 4` quadruples the Ollama embedding calls. A shared embedding step would fix this.
- **AI briefs can add wording that isn't in the reports:** the prompt forbids it, but the model can still slip in a detail. Expand "Source headlines" on a brief before relying on it, and see the Sources list for what it was based on.
- **No persistence across restarts in the Web GUI:** `DemoDashboardServerMain` holds its view state in memory and rebuilds from Kafka on restart (`DASHBOARD_OFFSET_RESET=earliest`).
