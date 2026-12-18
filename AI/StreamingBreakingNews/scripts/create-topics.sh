#!/usr/bin/env bash
set -euo pipefail

KAFKA_BIN="${KAFKA_BIN:-/Users/pbrebner/Applications/Experiments/kafka_2.13-4.0.0/bin}"
BOOTSTRAP="${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}"

TOPICS=(
  "news-unsorted"
  "news-breaking"
  "news-breaking-llm"
  "news-ground-truth"
  "news-detector-trace"
  "news-detector-trace-llm"
  "news-breaking-qdrant"
  "news-detector-trace-qdrant"
  "news-breaking-pgvector"
  "news-detector-trace-pgvector"
  "news-breaking-opensearch"
  "news-detector-trace-opensearch"
  "news-breaking-summaries"
  "news-run-status"
  "news.world"
  "news.politics"
  "news.business"
  "news.finance"
  "news.technology"
  "news.science"
  "news.health"
  "news.environment"
  "news.weather"
  "news.sports"
  "news.entertainment"
  "news.culture"
  "news.education"
  "news.travel"
  "news.food"
  "news.crime"
  "news.energy"
  "news.space"
  "news.transport"
  "news.cybersecurity"
)

for topic in "${TOPICS[@]}"; do
  echo "Creating topic: $topic"
  "$KAFKA_BIN/kafka-topics.sh" \
    --bootstrap-server "$BOOTSTRAP" \
    --create --if-not-exists \
    --topic "$topic" \
    --partitions 1 \
    --replication-factor 1
done

echo "Done creating ${#TOPICS[@]} topics."
