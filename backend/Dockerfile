# CodeMentor AI backend image. Build from the repository root:
#   docker build -f backend/Dockerfile -t codementor-ai-backend .
# Stages: (1) Gradle build + Spring Boot layer extraction, (2) small JRE runtime with the ONNX models baked in,
# so cold starts never download models and the free-tier instance never needs outbound access to Hugging Face.

# ---------- 1. Build ----------
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /workspace
# Copy build scripts first so dependency resolution is cached until the build files change.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY backend/build.gradle.kts ./backend/
RUN chmod +x gradlew && ./gradlew --no-daemon -q :backend:dependencies > /dev/null
COPY backend/src ./backend/src
RUN ./gradlew --no-daemon -q :backend:bootJar -x test \
 && java -Djarmode=tools -jar backend/build/libs/backend-1.0.0.jar extract --layers --launcher --destination /extracted

# ---------- 2. Runtime ----------
FROM eclipse-temurin:21-jre-jammy
ARG EMBEDDING_ONNX_URL=https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/main/onnx/model_qint8_avx512.onnx
ARG EMBEDDING_TOKENIZER_URL=https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/main/tokenizer.json
ARG CROSS_ENCODER_ONNX_URL=https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/main/onnx/model_qint8_avx512.onnx
ARG CROSS_ENCODER_TOKENIZER_URL=https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/main/tokenizer.json

RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --home-dir /app --shell /usr/sbin/nologin app \
 && mkdir -p /app/models /app/eval /tmp/codementor \
 && chown -R app:app /app /tmp/codementor
WORKDIR /app

# int8-quantized models (~23 MB each instead of ~90 MB): they keep the JVM + native memory under 512 MB (ADR-007).
# MALLOC_ARENA_MAX=2 stops glibc from creating one 64 MB malloc arena per thread for native code (ONNX Runtime);
# -XX:TieredStopAtLevel=1 (C1 JIT only) avoids C2's native-memory spikes during warm-up on a tiny instance.
ADD --chown=app:app ${EMBEDDING_ONNX_URL} /app/models/embedding.onnx
ADD --chown=app:app ${EMBEDDING_TOKENIZER_URL} /app/models/embedding-tokenizer.json
ADD --chown=app:app ${CROSS_ENCODER_ONNX_URL} /app/models/cross-encoder.onnx
ADD --chown=app:app ${CROSS_ENCODER_TOKENIZER_URL} /app/models/cross-encoder-tokenizer.json

# Spring Boot layers, least to most frequently changing (better Docker layer caching).
COPY --from=build --chown=app:app /extracted/dependencies/ ./
COPY --from=build --chown=app:app /extracted/spring-boot-loader/ ./
COPY --from=build --chown=app:app /extracted/snapshot-dependencies/ ./
COPY --from=build --chown=app:app /extracted/application/ ./
# Latest evaluation results for the UI dashboard.
COPY --chown=app:app docs/eval/results.json /app/eval/results.json

ENV PORT=8088 \
    SPRING_PROFILES_ACTIVE=gemini,prod \
    EMBEDDING_MODEL_URI=file:/app/models/embedding.onnx \
    EMBEDDING_TOKENIZER_URI=file:/app/models/embedding-tokenizer.json \
    CROSS_ENCODER_MODEL_URI=/app/models/cross-encoder.onnx \
    CROSS_ENCODER_TOKENIZER_URI=/app/models/cross-encoder-tokenizer.json \
    MODEL_CACHE_DIR=/tmp/codementor/models \
    DJL_CACHE_DIR=/tmp/codementor/djl \
    EVAL_RESULTS=/app/eval/results.json \
    MALLOC_ARENA_MAX=2 \
    JAVA_OPTS="-Xmx300m -Xss512k -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:MaxDirectMemorySize=32m -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp/codementor"

USER app
EXPOSE 8088
# exec replaces the shell so the JVM is PID 1 and receives SIGTERM for graceful shutdown.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS org.springframework.boot.loader.launch.JarLauncher"]
