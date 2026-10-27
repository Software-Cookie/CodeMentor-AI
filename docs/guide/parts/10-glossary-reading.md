## 10. Glossary and further reading

### 10.1 Glossary
| Term | Meaning |
|---|---|
| Advisor (Spring AI) | Interceptor around a `ChatClient` call that can modify the request/response (memory, RAG) |
| ANN | Approximate nearest neighbour search; trades exactness for speed |
| AST | Abstract syntax tree; the parsed structure of source code |
| BM25 | Probabilistic keyword ranking with IDF, term-frequency saturation (k1) and length normalisation (b) |
| Bi-encoder | Encodes query and document separately (embeddings); documents can be pre-computed |
| Chunk | A retrievable unit of text with metadata (path, lines, symbol) |
| Citation | `[path:Lstart-Lend]` reference to evidence lines |
| Cosine similarity | Dot product of length-normalised vectors; 1 = same direction |
| Cross-encoder | Scores a (query, passage) pair jointly; precise but expensive |
| ef_search | HNSW query-time candidate list size; higher = better recall, slower |
| Embedding | Dense vector representation of text |
| Faithfulness | Degree to which an answer's claims are supported by the provided context |
| GIN | Generalised inverted index in Postgres (full-text, trigram) |
| Golden set | Curated questions with known relevant sources/answers for evaluation |
| Grounding | Constraining answers to provided evidence |
| HNSW | Hierarchical Navigable Small World graph index for ANN |
| IDF | Inverse document frequency; rare terms weigh more |
| Index version | Counter bumped when a repository's indexed content changes; used to invalidate caches |
| LLM-as-judge | Using an LLM with a rubric to score outputs |
| MCP | Model Context Protocol; JSON-RPC protocol for exposing tools/resources to AI clients |
| MRR | Mean reciprocal rank of the first relevant result |
| Noisy-OR | Combining independent signals: 1 - product of (1 - w_i) |
| pgvector | Postgres extension adding a vector type, distance operators and ANN indexes |
| Prompt injection | Untrusted text trying to override the model's instructions (direct or indirect) |
| RAG | Retrieval-augmented generation |
| Recall@k | Share of relevant items found in the top k results |
| RRF | Reciprocal Rank Fusion: sum of 1/(k + rank) across rankings |
| Semantic cache | Cache keyed by embedding similarity rather than exact text |
| SSE | Server-Sent Events; one-way HTTP streaming of events |
| Token bucket | Rate limiting with a refilling budget (burst = capacity, rate = refill) |
| tsvector / tsquery | Postgres full-text document / query types |
| Virtual threads | Lightweight JVM threads (Java 21) ideal for blocking I/O |

### 10.2 Further reading
- Lewis et al., *Retrieval-Augmented Generation for Knowledge-Intensive NLP Tasks* (NeurIPS 2020) - the RAG paper.
- Cormack, Clarke and Buettcher, *Reciprocal Rank Fusion outperforms Condorcet and individual rank learning methods* (SIGIR 2009).
- Malkov and Yashunin, *Efficient and robust approximate nearest neighbor search using Hierarchical Navigable Small World graphs* (2016/2018).
- Robertson and Zaragoza, *The Probabilistic Relevance Framework: BM25 and Beyond* (2009).
- Reimers and Gurevych, *Sentence-BERT* (2019) - bi-encoders; Nogueira and Cho, *Passage Re-ranking with BERT* (2019) - cross-encoders.
- Spring AI reference documentation: https://docs.spring.io/spring-ai/reference/ (ChatClient, Advisors, Tool Calling, MCP).
- Model Context Protocol specification: https://modelcontextprotocol.io/specification
- pgvector: https://github.com/pgvector/pgvector (HNSW, IVFFlat, iterative index scans).
- PostgreSQL full-text search: https://www.postgresql.org/docs/current/textsearch.html
- OWASP Top 10 for LLM Applications: https://owasp.org/www-project-top-10-for-large-language-model-applications/
- Zheng et al., *Judging LLM-as-a-Judge with MT-Bench and Chatbot Arena* (2023) - judge biases.
