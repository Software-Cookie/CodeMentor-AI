# ADR-007: Fitting the backend into a 512 MB free instance

- Status: Accepted
- Date: 2026-10-26

## Context
Render's free web service has 512 MB RAM and a fraction of a CPU. The JVM, ONNX Runtime (native memory), the
embedding model, Tomcat and the Postgres/Redis clients must fit, including during ingestion bursts.

## Decision
- JVM flags: `-Xmx300m -Xss512k -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=32m
  -XX:TieredStopAtLevel=1 -XX:MaxDirectMemorySize=32m -XX:+ExitOnOutOfMemoryError`.
  Serial GC has the smallest footprint; C1-only JIT avoids C2's native-memory spikes during warm-up (at some cost in
  peak throughput); exit-on-OOM lets the platform restart a broken process.
- `MALLOC_ARENA_MAX=2`: stops glibc creating up to 8 x cores malloc arenas for native code (ONNX Runtime).
- **Embedding batch size 2** in the prod profile (32 elsewhere). ONNX Runtime's arena keeps its peak allocation, and
  attention activations grow with batch x sequence^2.
- **int8-quantised ONNX models** baked into the image (~23 MB each instead of ~90 MB), loaded from local files.
- Cross-encoder disabled by default in the prod profile (ADR-004); it loads lazily, so it costs nothing unless enabled.
- Virtual threads; one concurrent ingestion job; Hikari pool of 4-5 connections (Neon/Supabase free limits).
- PyTorch engine and DJL model zoo excluded from the dependency tree.
- The embedding model is part of the index fingerprint, so the prod index is always built with the prod model.

## Evidence 1: container memory during a full spring-petclinic ingestion (103 files, 356 chunks)

| Configuration | Container limit | Peak memory | Outcome |
|---|---:|---:|---|
| batch 32 (default), C2 JIT, default malloc | 512 MB | 512 MB (380 MB idle after start) | **OOM-killed** |
| batch 8, C1 JIT, `MALLOC_ARENA_MAX=2` | 512 MB | 512 MB | **OOM-killed** |
| batch 8, C1 JIT, `MALLOC_ARENA_MAX=2` | 1 GB | 516 MB (only 14 files re-embedded) | over budget |
| **batch 2**, C1 JIT, `MALLOC_ARENA_MAX=2` | 1 GB | **368 MB** | within budget |
| **batch 2** (final image) | **512 MB** | **354 MB** (103 files, 356 chunks) | **fits, ~150 MB headroom** |

Native Memory Tracking showed the JVM itself committing only ~300 MB (heap 140, metaspace 71, symbols 32, code 17);
the remainder was native memory outside the JVM, essentially ONNX Runtime's arena. The batch size was the lever
that mattered. Lesson: measure memory under the real limit; an image that "starts fine" can still die on the first burst.

## Evidence 2: int8 vs fp32 embeddings on the golden set
| Embedding model | Size | vector R@5 / MRR | hybrid R@5 | hybrid+rerank R@5 | Embedding throughput (laptop CPU) |
|---|---:|---:|---:|---:|---:|
| all-MiniLM-L6-v2 fp32 | 90 MB | 0.86 / 0.774 | 0.84 | 0.82 | 17-24 chunks/s |
| all-MiniLM-L6-v2 int8 (`model_qint8_avx512`) | 23 MB | 0.86 / 0.744 | 0.86 | 0.82 | 8-12 chunks/s |

Quantisation costs no recall here (MRR -0.03 for vector-only). The `avx512` int8 variant was slower on a CPU without
AVX-512 VNNI; on AVX-512 servers it is typically faster. Memory, not speed, is the binding constraint on 512 MB.
Ingestion in the 512 MB container ran at about 6 chunks/s (batch 2, C1 JIT); a 300-file repository indexes in minutes.

## Consequences
- Cold start includes loading the embedding model (seconds) plus Render's wake-up time; demo mode pre-indexes a repo.
- Heavier deployments (Oracle VM) override `JAVA_OPTS` and `APP_EMBEDDING_BATCHSIZE` and enable the cross-encoder.
