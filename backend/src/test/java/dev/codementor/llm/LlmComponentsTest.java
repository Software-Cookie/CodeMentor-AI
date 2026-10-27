package dev.codementor.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.codementor.eval.LlmJudge;
import dev.codementor.retrieval.QueryRewriter;
import dev.codementor.retrieval.RetrievedChunk;
import dev.codementor.retrieval.rerank.LlmReranker;
import dev.codementor.retrieval.rerank.NoopReranker;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

// LLM-backed helpers with a mocked router: query rewriting, LLM re-ranking, LLM-as-judge parsing and their
// graceful degradation when the model misbehaves or is unavailable.
class LlmComponentsTest {

    // A router mock that always answers with the given text.
    private static ModelRouter answering(String text) {
        ModelRouter router = mock(ModelRouter.class);
        when(router.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
        return router;
    }

    // Chunk factory.
    private static RetrievedChunk c(long id) {
        return new RetrievedChunk(id, 1, "f" + id + ".java", "java", "METHOD", null, 1, 2, "", "content " + id, 0);
    }

    // Rewrites are parsed from JSON, de-duplicated, and the original question stays first.
    @Test
    void rewritesQueries() {
        QueryRewriter rewriter = new QueryRewriter(answering("```json\n[\"JwtDecoder validation\", \"JWTDECODER validation\", \"alg none\"]\n```"));
        assertThat(rewriter.rewrite("where is jwt validated", 3))
                .containsExactly("where is jwt validated", "JwtDecoder validation", "alg none");
        assertThat(QueryRewriter.parse("{\"queries\":[\"a\",\"b\"]}", 1)).containsExactly("a");
        assertThat(QueryRewriter.parse("garbage", 2)).isEmpty();
        assertThat(rewriter.rewrite("q", 0)).containsExactly("q");
    }

    // A failing LLM degrades to "original question only".
    @Test
    void rewriterDegradesOnFailure() {
        ModelRouter router = mock(ModelRouter.class);
        when(router.call(any(Prompt.class))).thenThrow(new LlmUnavailableException("down", null));
        assertThat(new QueryRewriter(router).rewrite("q", 2)).containsExactly("q");
    }

    // The LLM re-ranker orders by score and breaks ties by original rank; failures keep first-stage order.
    @Test
    void llmRerankerOrdersByScore() {
        LlmReranker reranker = new LlmReranker(answering("{\"scores\":[{\"id\":1,\"score\":2},{\"id\":2,\"score\":9},{\"id\":3,\"score\":9}]}"));
        assertThat(reranker.rerank("q", List.of(c(10), c(20), c(30)), 2)).extracting(RetrievedChunk::id).containsExactly(20L, 30L);
        assertThat(reranker.name()).isEqualTo("llm");
        assertThat(reranker.rerank("q", List.of(), 2)).isEmpty();

        ModelRouter failing = mock(ModelRouter.class);
        when(failing.call(any(Prompt.class))).thenThrow(new LlmUnavailableException("down", null));
        assertThat(new LlmReranker(failing).rerank("q", List.of(c(1), c(2), c(3)), 2)).extracting(RetrievedChunk::id)
                .containsExactly(1L, 2L);
        assertThat(new NoopReranker().rerank("q", List.of(c(1), c(2)), 1)).extracting(RetrievedChunk::id).containsExactly(1L);
    }

    // Judge output is normalised from 1..5 to 0..1; unparseable output returns null (excluded from averages).
    @Test
    void judgeParsesRubricScores() {
        LlmJudge judge = new LlmJudge(answering("<think>ok</think>{\"faithfulness\": 5, \"relevance\": 3, \"reason\": \"fine\"}"));
        LlmJudge.Verdict v = judge.judge("q", "ctx", "answer", "ref");
        assertThat(v.faithfulness()).isEqualTo(1.0);
        assertThat(v.relevance()).isEqualTo(0.5);
        assertThat(v.reason()).isEqualTo("fine");
        assertThat(new LlmJudge(answering("no idea")).judge("q", "c", "a", "r")).isNull();
    }
}
