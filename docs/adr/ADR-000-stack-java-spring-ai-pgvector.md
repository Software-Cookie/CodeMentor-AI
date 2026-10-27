# ADR-000: Java 21 + Spring Boot 3.5 + Spring AI 1.1, with PostgreSQL + pgvector

- Status: Accepted
- Date: 2026-10-26

## Context
We need an LLM application (RAG + agent + MCP server) that a Java/Spring backend engineer can own in production,
running entirely on free tiers. Requirements: tool calling, streaming, pluggable model providers, local embeddings,
vector + keyword search with metadata filters, transactional job state, auth, and observability.

## Decision
1. **Java 21 + Spring Boot 3.5.16.** Virtual threads for I/O-heavy ingestion, records for DTOs, mature security,
   Micrometer/OpenTelemetry, Testcontainers. The team's existing skills transfer directly.
2. **Spring AI 1.1.8** (newest release compatible with Boot 3). Spring AI 2.x requires Spring Boot 4, and the spec
   requires Boot 3.x. We use: `ChatClient` + advisors, tool calling (`@Tool`, `ToolCallingChatOptions`),
   `TransformersEmbeddingModel` (ONNX), and the MCP server starter (Streamable HTTP).
3. **PostgreSQL 16 + pgvector** instead of a dedicated vector database (Pinecone, Qdrant, Weaviate):
   - one system for relational state (users, repos, jobs, traces), raw files, vectors **and** full-text search;
   - vector and keyword search run in the same transaction scope with the same metadata filters;
   - free managed offerings exist (Neon, Supabase) and the Docker image is `pgvector/pgvector:pg16`;
   - HNSW indexes give sub-20 ms k-NN at our scale (thousands to low millions of chunks).
4. **Plain JDBC (`JdbcTemplate`) + Flyway** instead of JPA: queries are explicit (HNSW, tsvector, CTEs), easy to
   tune and to explain in interviews; Flyway migrations V1-V5 document schema evolution per phase.

## Consequences
- Positive: single datastore to operate and back up; transactional consistency between chunks and files; no vendor lock-in.
- Negative: at very large scale (hundreds of millions of vectors, high QPS) a dedicated, horizontally sharded vector
  engine (or pgvector with partitioning/Citus) becomes necessary; HNSW memory grows with the dataset.
- Spring AI 1.x will need a migration to 2.x together with a future Spring Boot 4 upgrade.

## Alternatives considered
| Option | Why not |
|---|---|
| Python + LangChain | Not the target stack; weaker typing; the goal is to show production Java skills. |
| Spring AI 2.0.x | Requires Spring Boot 4 (spec mandates Boot 3.x). |
| Dedicated vector DB | Extra service, extra cost/limits, no SQL joins/filters with the rest of the data. |
| Elasticsearch/OpenSearch for BM25 | Another heavy service; Postgres full-text + our BM25 scoring is sufficient here. |
