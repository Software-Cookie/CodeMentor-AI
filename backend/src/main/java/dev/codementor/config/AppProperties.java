package dev.codementor.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

// Strongly typed view of every "app.*" setting in application.yml.
// All defaults live in application.yml so there is exactly one place to read/tune them;
// profiles (gemini, groq, ollama, prod, test, eval) override only what differs.
@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Llm llm,
        Embedding embedding,
        Ingestion ingestion,
        Github github,
        Retrieval retrieval,
        Chat chat,
        Agent agent,
        Cache cache,
        Guardrails guardrails,
        Security security,
        RateLimit rateLimit,
        Redis redis,
        Demo demo,
        Eval eval) {

    // LLM provider chain used by the ModelRouter: order = fallback order, providers = connection details.
    public record Llm(
            List<String> order,
            int maxRetries,
            Duration initialBackoff,
            Duration maxBackoff,
            Duration requestTimeout,
            Duration cooldown,
            Map<String, Provider> providers) {
    }

    // One OpenAI-compatible endpoint (Gemini, Groq and Ollama all expose this protocol).
    public record Provider(
            String baseUrl,
            String completionsPath,
            String apiKey,
            String model,
            boolean requiresKey,
            double temperature,
            int maxTokens,
            double inputPricePerMillion,
            double outputPricePerMillion) {
    }

    // Local ONNX embedding model settings (all-MiniLM-L6-v2, 384 dimensions).
    public record Embedding(
            String provider,
            String modelUri,
            String tokenizerUri,
            String cacheDir,
            int dimensions,
            int batchSize,
            int maxTokens) {
    }

    // Limits and chunking parameters for the ingestion pipeline.
    public record Ingestion(
            int maxConcurrentJobs,
            int maxFiles,
            long maxFileBytes,
            long maxArchiveBytes,
            long maxTotalBytes,
            int codeMaxTokens,
            double codeOverlap,
            int docTargetTokens,
            int docMinTokens,
            int docMaxTokens,
            double docOverlap,
            List<String> skipDirectories) {
    }

    // GitHub REST API access (token optional; raises the rate limit from 60 to 5000 req/h).
    public record Github(String apiUrl, String token, Duration timeout) {
    }

    // Retrieval knobs: candidate sizes, RRF k, HNSW ef_search, re-ranker choice, multi-query.
    public record Retrieval(
            int vectorCandidates,
            int keywordCandidates,
            int rrfK,
            int rerankCandidates,
            int finalTopK,
            int maxChunksPerFile,
            double testFilePenalty,
            int hnswEfSearch,
            String hnswIterativeScan,
            String reranker,
            boolean rerankBlend,
            boolean multiQueryEnabled,
            int multiQueryCount,
            CrossEncoder crossEncoder) {
    }

    // Local cross-encoder (ms-marco-MiniLM-L6-v2 ONNX) used for re-ranking.
    public record CrossEncoder(String modelUri, String tokenizerUri, String cacheDir, int maxLength, int batchSize) {
    }

    // Chat settings: conversation memory window, summarisation threshold, and the token budget for retrieved context.
    public record Chat(int memoryWindow, int summarizeAfter, int maxQuestionChars, int maxContextTokens, Duration streamTimeout) {
    }

    // Agent loop limits.
    public record Agent(int maxSteps, int maxTokens, int maxToolResultChars, int readFileMaxLines, int maxContextChars) {
    }

    // Semantic cache settings.
    public record Cache(boolean enabled, double similarityThreshold, int maxEntriesPerRepo, Duration ttl) {
    }

    // Guardrail thresholds for prompt-injection scoring.
    public record Guardrails(double blockUserInputScore, double quarantineContextScore) {
    }

    // JWT and CORS settings.
    public record Security(
            String jwtSecret,
            boolean requireJwtSecret,
            String issuer,
            Duration tokenTtl,
            Duration mcpTokenTtl,
            List<String> adminEmails,
            List<String> corsAllowedOrigins,
            boolean publicMetrics) {
    }

    // Token-bucket parameters for expensive endpoints and auth endpoints, plus a daily per-user cap.
    public record RateLimit(boolean enabled, Bucket llm, Bucket auth, int dailyLlmRequests) {
    }

    // A token bucket: holds up to `capacity` tokens and refills `refillPerMinute` tokens per minute.
    public record Bucket(int capacity, double refillPerMinute) {
    }

    // Whether Redis is available; when false, in-memory implementations are used (single instance only).
    public record Redis(boolean enabled) {
    }

    // Demo mode: pre-index a public sample repository that every user can query.
    public record Demo(boolean enabled, String repoUrl, String ref) {
    }

    // Evaluation harness configuration.
    public record Eval(String datasetPath, String baselinePath, String reportPath, String resultsPath, double maxRecallDrop) {
    }
}
