# NetApp Instaclustr Code Samples

## Description

This repository is where we share code samples from our blog posts, YouTube videos, conference presentations, and more. While this code is not supported and you should make sure to read and understand the code before executing in your own environments, it is an easy way for users to try new demos and learn more about the technologies.

## Projects

Each technology has its own folder hierarchy. Multi-tech demos that span multiple technologies are committed to the folder of the primary technology, with the README defining the additional technologies used.

| Technology | Project | Description |
|------------|---------|-------------|
| **AI** | [A2A](./AI/A2A/) | Scaling agent systems with Apache Kafka and the Agent2Agent (A2A) protocol |
| **AI** | [A2A_Kafka_V2](./AI/A2A_Kafka_V2/) | Experimental custom A2A v1.0 protocol binding over Apache Kafka using the official `a2a-java` SDK |
| **AI** | [StreamingBreakingNews](./AI/StreamingBreakingNews/) | Local streaming AI news router and breaking news detector using Kafka, Kafka Streams, and Ollama |
| **Cadence** | [CadenceKafka](./Cadence/CadenceKafka/) | Cadence-Kafka integration using signals and activity completions |
| **Cadence** | [CadenceKafkaDroneDeliveryDemo](./Cadence/CadenceKafkaDroneDeliveryDemo/) | Drone delivery demo with Cadence workflows and Kafka messaging |
| **Cassandra** | [cassandra-hybrid-retrieval-demo](./Cassandra/cassandra-hybrid-retrieval-demo/) | Local Cassandra 5 hybrid retrieval demo combining SAI keyword matching and JVector ANN |
| **Cassandra** | [cassandra-vector-demo](./Cassandra/cassandra-vector-demo/) | Local Cassandra 5 ANN retrieval demo (JVector, no LLM) |
| **ClickHouse** | [Stream Processing Part 1](./ClickHouse/stream%20processing/part%201/) | ClickHouse as a stream processor with SQL joins and time windows |
| **Kafka** | [KIP-1034-KafkaStreams-GenAI-news-demo](./Kafka/KIP-1034-KafkaStreams-GenAI-news-demo/) | Free-form news processing with KIP-1034 Dead Letter Queue (DLQ) in Kafka Streams |
| **Kafka** | [KIP-1034-blog](./Kafka/KIP-1034-blog/) | Notes and examples for KIP-1034 Dead Letter Queue (DLQ) in Kafka Streams |
| **Kafka** | [KafkaConnectClickHousePipeline](./Kafka/KafkaConnectClickHousePipeline/) | Terraform streaming analytics pipeline with Kafka, Kafka Connect, and ClickHouse on AWS VPC |
| **Kafka** | [KafkaConnectPostgresqlSinkConnector](./Kafka/KafkaConnectPostgresqlSinkConnector/) | Custom Kafka Connect sink connector for JSON to PostgreSQL |
| **Kafka** | [KafkaIcebergClickHouse](./Kafka/KafkaIcebergClickHouse/) | Sample scripts and IAM policies for streaming events from Kafka to Apache Iceberg on S3 and querying with ClickHouse |
| **Kafka** | [KafkaML](./Kafka/KafkaML/) | Streaming CSV data for incremental ML experiments with concept drift |
| **Kafka** | [Kafka_4.0](./Kafka/Kafka_4.0/) | Kafka 4.0 next-generation Consumer Rebalance Protocol examples |
| **Kafka** | [MCP_Kafka_Terraform](./Kafka/MCP_Kafka_Terraform/) | Terraform configuration provisioning an Instaclustr Apache Kafka cluster wired to an MCP Gateway |
| **Kafka** | [TieredStorage](./Kafka/TieredStorage/) | Interactive sizing calculators for Kafka tiered storage |
| **Kafka** | [data-processing-pipeline](./Kafka/data-processing-pipeline/) | Zero-code real-time Tide Data Processing Pipeline with Kafka Connect |
| **Kafka** | [rack-aware-assignor-sample](./Kafka/rack-aware-assignor-sample/) | Java example of a KIP-1101 style rack-aware partition assignment strategy |
| **MCP-Gateway** | [shoe-store-support-chatbot](./MCP-Gateway/shoe-store-support-chatbot/) | AWS Bedrock + Streamlit chatbot connected to NetApp Instaclustr MCP Gateway over Streamable HTTP |
| **MCP-Gateway** | [shoe-store-support-chatbot-rate-limiting](./MCP-Gateway/shoe-store-support-chatbot-rate-limiting/) | MCP Gateway token-bucket rate limiting sample for AI agents |
| **MCP-Gateway** | [shoe-store-support-chatbot-rbac](./MCP-Gateway/shoe-store-support-chatbot-rbac/) | MCP Gateway role-based access control (RBAC) sample using Auth0 Bearer tokens |
| **OpenSearch** | [2026-opensearchcon-fix-your-retrieval-gpu-cluster](./OpenSearch/2026-opensearchcon-fix-your-retrieval-gpu-cluster/) | OpenSearchCon 2026: four-stage RAG retrieval demo for a Recipe & Dietary Safety Assistant |
| **OpenSearch** | [2026-opensearchcon-solving-context-shuffle](./OpenSearch/2026-opensearchcon-solving-context-shuffle/) | OpenSearchCon 2026: mitigating permutation-induced hallucinations ("context shuffle") with OpenSearch |
| **PostgreSQL** | [Postgres-ANF](./Postgres/Postgres-ANF/) | Performance test scripts for PostgreSQL on Azure NetApp Files |
| **ZooKeeper** | [Dining Philosophers](./Zookeeper/zookeeper-meets-Dining-Philosophers/) | Classic Dining Philosophers solved with ZooKeeper distributed locks |

## Getting Started

Each code sample has its own README with a getting-started section, prerequisites, and examples to help you use the code.

## Additional Materials

Each README also includes links to related blog posts, YouTube videos, or conference presentations for more context and additional information.

## Authors

See the list of [MAINTAINERS](https://github.com/instaclustr/code-samples/blob/main/Maintainer.md) who participate in projects in this repository.

## License

See individual project READMEs for license details. Projects use either the MIT License or Apache 2.0 License.

## About

If you find an issue with a code sample, please feel free to create an issue and a team member will address it.
