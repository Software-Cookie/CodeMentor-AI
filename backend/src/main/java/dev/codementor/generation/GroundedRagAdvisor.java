package dev.codementor.generation;

import dev.codementor.config.AppProperties;
import dev.codementor.guardrails.GuardrailService;
import dev.codementor.retrieval.RetrievalPipeline;
import dev.codementor.retrieval.RetrievalResult;
import dev.codementor.retrieval.RetrievedChunk;
import java.util.List;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

// Custom Spring AI advisor that turns a plain chat call into grounded RAG:
//   before the model: hybrid retrieval -> context guardrails -> token budget -> grounded system prompt + numbered <context>
//   short-circuit   : if nothing relevant was retrieved, answer "I don't know" WITHOUT calling the LLM
//                     (saves quota and removes the main hallucination opportunity)
// It runs after the memory advisor (higher order value), so conversation history is stored un-augmented.
@Component
public class GroundedRagAdvisor implements CallAdvisor, StreamAdvisor {

    public static final String CONTEXT_KEY = "codementor_rag_context";

    private final RetrievalPipeline retrieval;
    private final GuardrailService guardrails;
    private final int maxContextTokens;

    // Retrieval, guardrails and the context token budget are injected.
    public GroundedRagAdvisor(RetrievalPipeline retrieval, GuardrailService guardrails, AppProperties props) {
        this.retrieval = retrieval;
        this.guardrails = guardrails;
        this.maxContextTokens = props.chat().maxContextTokens();
    }

    // Advisor name for observability.
    @Override
    public String getName() {
        return "GroundedRagAdvisor";
    }

    // Runs right after the chat-memory advisor.
    @Override
    public int getOrder() {
        return Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER + 100;
    }

    // Blocking path.
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        RagContext ctx = contextOf(request);
        ChatClientRequest augmented = augment(request, ctx);
        if (ctx.chunks().isEmpty()) {
            return idontKnow(request);
        }
        return chain.nextCall(augmented);
    }

    // Streaming path: retrieval (blocking JDBC + ONNX) runs on boundedElastic, never on a reactive event loop.
    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        RagContext ctx = contextOf(request);
        return Mono.fromCallable(() -> augment(request, ctx))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(augmented -> ctx.chunks().isEmpty()
                        ? Flux.just(idontKnow(request))
                        : chain.nextStream(augmented));
    }

    // Retrieves, sanitises and rewrites the prompt.
    private ChatClientRequest augment(ChatClientRequest request, RagContext ctx) {
        RetrievalResult result = retrieval.retrieve(ctx.repoId(), ctx.question(), ctx.filters());
        List<RetrievedChunk> safe = ContextBudget.fit(guardrails.sanitizeContext(result.chunks()), maxContextTokens);
        ctx.complete(result, safe);
        String systemText = GroundedPrompt.system(ctx.repoName());
        Prompt prompt = request.prompt()
                .augmentSystemMessage(sm -> sm.mutate()
                        .text(sm.getText() == null || sm.getText().isBlank() ? systemText : systemText + "\n\n" + sm.getText())
                        .build())
                .augmentUserMessage(um -> um.mutate().text(GroundedPrompt.user(ctx.question(), safe)).build());
        return request.mutate().prompt(prompt).build();
    }

    // Canned refusal response used when retrieval found nothing.
    private static ChatClientResponse idontKnow(ChatClientRequest request) {
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage(GroundedPrompt.I_DONT_KNOW))));
        return ChatClientResponse.builder().chatResponse(response).context(request.context()).build();
    }

    // Reads the RagContext supplied by ChatService.
    private static RagContext contextOf(ChatClientRequest request) {
        Object value = request.context().get(CONTEXT_KEY);
        if (!(value instanceof RagContext ctx)) {
            throw new IllegalStateException("GroundedRagAdvisor requires the '" + CONTEXT_KEY + "' advisor parameter");
        }
        return ctx;
    }
}
