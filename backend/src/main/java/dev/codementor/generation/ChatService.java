package dev.codementor.generation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codementor.cache.SemanticCache;
import dev.codementor.common.ApiException;
import dev.codementor.common.LlmJson;
import dev.codementor.config.AppProperties;
import dev.codementor.embedding.EmbeddingService;
import dev.codementor.generation.memory.ConversationRepository;
import dev.codementor.guardrails.CitationValidator;
import dev.codementor.guardrails.GuardrailService;
import dev.codementor.ingestion.Repo;
import dev.codementor.ingestion.RepoAccess;
import dev.codementor.llm.ModelRouter;
import dev.codementor.observability.AppMetrics;
import dev.codementor.retrieval.RetrievalResult;
import dev.codementor.retrieval.RetrievedChunk;
import dev.codementor.retrieval.SearchFilters;
import dev.codementor.security.AuthUser;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

// Orchestrates one question end to end:
//   input guardrails -> conversation ownership -> semantic cache -> ChatClient(memory advisor + RAG advisor)
//   -> strip reasoning -> citation validation -> cache write -> metrics.
// Offers a blocking API (POST /api/chat) and a streaming one (SSE, POST /api/chat/stream).
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ChatClient chatClient;
    private final MessageChatMemoryAdvisor memoryAdvisor;
    private final GroundedRagAdvisor ragAdvisor;
    private final RepoAccess access;
    private final GuardrailService guardrails;
    private final ConversationRepository conversations;
    private final SemanticCache cache;
    private final EmbeddingService embeddings;
    private final AppMetrics metrics;
    private final AppProperties props;
    private final ObjectMapper mapper;

    // Validated chat input.
    public record ChatInput(long repoId, String question, UUID conversationId, String language, String pathPrefix) {
    }

    // State prepared before calling the model (shared by blocking and streaming paths).
    private record Prepared(Repo repo, String question, UUID conversationId, boolean cacheable, float[] embedding,
                            RagContext rag, long startNanos) {
    }

    // Collaborators are injected; the memory advisor wraps our JDBC summarising memory.
    public ChatService(ChatClient chatClient, ChatMemory chatMemory, GroundedRagAdvisor ragAdvisor, RepoAccess access,
                       GuardrailService guardrails, ConversationRepository conversations, SemanticCache cache,
                       EmbeddingService embeddings, AppMetrics metrics, AppProperties props, ObjectMapper mapper) {
        this.chatClient = chatClient;
        this.memoryAdvisor = MessageChatMemoryAdvisor.builder(chatMemory).build();
        this.ragAdvisor = ragAdvisor;
        this.access = access;
        this.guardrails = guardrails;
        this.conversations = conversations;
        this.cache = cache;
        this.embeddings = embeddings;
        this.metrics = metrics;
        this.props = props;
        this.mapper = mapper;
    }

    // Blocking question answering.
    public ChatAnswer ask(AuthUser user, ChatInput input) {
        Prepared p = prepare(user, input);
        Optional<ChatAnswer> hit = cacheHit(p);
        if (hit.isPresent()) {
            return hit.get();
        }
        ChatClientResponse response = request(p).call().chatClientResponse();
        ChatResponse chat = response.chatResponse();
        String raw = chat == null || chat.getResult() == null ? "" : chat.getResult().getOutput().getText();
        String provider = chat == null || chat.getMetadata() == null ? null : chat.getMetadata().get(ModelRouter.PROVIDER_KEY);
        return finish(p, LlmJson.stripThinking(raw), provider);
    }

    // Streaming question answering over Server-Sent Events.
    // Events: "meta" (conversationId + sources, sent with the first token), "token" ({"t": text}),
    //         "done" (full validated ChatAnswer), "error" ({"message": ...}).
    public SseEmitter stream(AuthUser user, ChatInput input) {
        Prepared p = prepare(user, input);
        SseEmitter emitter = new SseEmitter(props.chat().streamTimeout().toMillis());
        Optional<ChatAnswer> hit = cacheHit(p);
        if (hit.isPresent()) {
            send(emitter, "meta", Map.of("conversationId", p.conversationId(), "sources", hit.get().sources(), "cached", true));
            send(emitter, "token", Map.of("t", hit.get().answer()));
            send(emitter, "done", hit.get());
            emitter.complete();
            return emitter;
        }
        StringBuilder full = new StringBuilder();
        ThinkTagFilter filter = new ThinkTagFilter();
        AtomicBoolean metaSent = new AtomicBoolean(false);
        AtomicReference<String> provider = new AtomicReference<>();
        Disposable subscription = request(p).stream().chatClientResponse().subscribe(
                r -> {
                    if (metaSent.compareAndSet(false, true)) {
                        send(emitter, "meta", Map.of("conversationId", p.conversationId(), "sources", sources(p.rag().chunks()), "cached", false));
                    }
                    ChatResponse chat = r.chatResponse();
                    if (chat == null || chat.getResult() == null || chat.getResult().getOutput() == null) {
                        return;
                    }
                    if (chat.getMetadata() != null && chat.getMetadata().get(ModelRouter.PROVIDER_KEY) != null) {
                        provider.set(chat.getMetadata().get(ModelRouter.PROVIDER_KEY));
                    }
                    String text = chat.getResult().getOutput().getText();
                    if (text != null && !text.isEmpty()) {
                        String visible = filter.accept(text);
                        if (!visible.isEmpty()) {
                            full.append(visible);
                            send(emitter, "token", Map.of("t", visible));
                        }
                    }
                },
                error -> {
                    log.warn("Streaming answer failed: {}", error.getMessage());
                    send(emitter, "error", Map.of("message", "The answer could not be completed. Please retry."));
                    emitter.complete();
                },
                () -> {
                    String rest = filter.flush();
                    if (!rest.isEmpty()) {
                        full.append(rest);
                        send(emitter, "token", Map.of("t", rest));
                    }
                    if (metaSent.compareAndSet(false, true)) {
                        send(emitter, "meta", Map.of("conversationId", p.conversationId(), "sources", sources(p.rag().chunks()), "cached", false));
                    }
                    send(emitter, "done", finish(p, full.toString().strip(), provider.get()));
                    emitter.complete();
                });
        emitter.onTimeout(subscription::dispose);
        emitter.onError(e -> subscription.dispose());
        return emitter;
    }

    // Shared pre-processing: guardrails, access, conversation, cache eligibility.
    private Prepared prepare(AuthUser user, ChatInput input) {
        long start = System.nanoTime();
        Repo repo = access.requireQueryable(user, input.repoId());
        String question = guardrails.checkUserInput(input.question());
        UUID conversationId = input.conversationId() == null ? UUID.randomUUID() : input.conversationId();
        boolean newConversation;
        var existing = conversations.find(conversationId);
        if (existing.isPresent()) {
            if (existing.get().userId() != user.id() || existing.get().repoId() != repo.id()) {
                throw ApiException.notFound("Conversation");
            }
            newConversation = conversations.countMessages(conversationId) == 0;
        } else {
            conversations.create(conversationId, user.id(), repo.id());
            newConversation = true;
        }
        SearchFilters filters = new SearchFilters(input.language(), input.pathPrefix());
        // Only stand-alone questions are cacheable: a follow-up ("and where is it tested?") depends on history.
        boolean cacheable = props.cache().enabled() && newConversation && filters.language() == null && filters.pathPrefix() == null;
        float[] embedding = cacheable ? embeddings.embedQuery(question) : null;
        RagContext rag = new RagContext(repo.id(), repo.name(), question, filters);
        return new Prepared(repo, question, conversationId, cacheable, embedding, rag, start);
    }

    // Looks up the semantic cache; on a hit, records the turn in memory and returns the cached answer.
    private Optional<ChatAnswer> cacheHit(Prepared p) {
        if (!p.cacheable()) {
            return Optional.empty();
        }
        Optional<SemanticCache.Hit> hit = cache.lookup(p.repo().id(), p.repo().indexVersion(), p.embedding());
        metrics.recordCacheLookup(hit.isPresent());
        if (hit.isEmpty()) {
            return Optional.empty();
        }
        try {
            ChatAnswer cached = mapper.readValue(hit.get().payloadJson(), ChatAnswer.class);
            long elapsedMs = Duration.ofNanos(System.nanoTime() - p.startNanos()).toMillis();
            conversations.addMessage(p.conversationId(), "USER", p.question());
            conversations.addMessage(p.conversationId(), "ASSISTANT", cached.answer());
            metrics.recordAnswerLatency(true, Duration.ofNanos(System.nanoTime() - p.startNanos()));
            return Optional.of(cached.asCacheHit(p.conversationId(), hit.get().similarity(), elapsedMs));
        } catch (JsonProcessingException e) {
            log.warn("Unreadable cache entry ignored: {}", e.getMessage());
            return Optional.empty();
        }
    }

    // Builds the ChatClient request with both advisors and their parameters.
    private ChatClient.ChatClientRequestSpec request(Prepared p) {
        return chatClient.prompt()
                .user(p.question())
                .advisors(memoryAdvisor, ragAdvisor)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, p.conversationId().toString())
                        .param(GroundedRagAdvisor.CONTEXT_KEY, p.rag()));
    }

    // Validates citations, assembles the response, writes the cache and records latency.
    private ChatAnswer finish(Prepared p, String rawAnswer, String provider) {
        List<RetrievedChunk> chunks = p.rag().chunks();
        CitationValidator.Result check = guardrails.checkOutput(rawAnswer, GuardrailService.evidenceOf(chunks), chunks);
        RetrievalResult retrieval = p.rag().retrieval();
        long totalMs = Duration.ofNanos(System.nanoTime() - p.startNanos()).toMillis();
        Map<String, Long> timings = new LinkedHashMap<>();
        if (retrieval != null) {
            timings.putAll(retrieval.timingsMs());
        }
        long retrievalMs = timings.values().stream().mapToLong(Long::longValue).sum();
        long generateMs = Math.max(0, totalMs - retrievalMs);
        timings.put("generate", generateMs);
        metrics.recordStage("generate", Duration.ofMillis(generateMs));
        ChatAnswer answer = new ChatAnswer(p.conversationId(), check.sanitizedAnswer(), check.citations(), sources(chunks),
                false, null, provider, retrieval == null ? null : retrieval.strategy().label(),
                retrieval == null ? List.of() : retrieval.queries(), timings, totalMs);
        boolean refusal = check.sanitizedAnswer().startsWith(GroundedPrompt.I_DONT_KNOW);
        // Only answers that are grounded (>= 1 citation, all valid) are worth caching and re-serving.
        boolean grounded = !check.citations().isEmpty() && check.invalidCount() == 0;
        if (p.cacheable() && grounded && !refusal) {
            try {
                cache.put(p.repo().id(), p.repo().indexVersion(), p.question(), p.embedding(), mapper.writeValueAsString(answer));
            } catch (JsonProcessingException e) {
                log.warn("Could not serialise answer for cache: {}", e.getMessage());
            }
        }
        metrics.recordAnswerLatency(false, Duration.ofMillis(totalMs));
        return answer;
    }

    // Source references for the UI.
    static List<ChatAnswer.SourceRef> sources(List<RetrievedChunk> chunks) {
        return chunks.stream().map(c -> new ChatAnswer.SourceRef(c.id(), c.path(), c.startLine(), c.endLine(),
                c.symbol(), c.language(), c.score())).toList();
    }

    // Sends one SSE event as JSON; a client that disconnected simply stops receiving.
    private static void send(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE client gone: {}", e.getMessage());
        }
    }
}
