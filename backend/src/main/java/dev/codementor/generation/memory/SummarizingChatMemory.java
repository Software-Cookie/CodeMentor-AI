package dev.codementor.generation.memory;

import dev.codementor.common.LlmJson;
import dev.codementor.config.AppProperties;
import dev.codementor.llm.ModelRouter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

// Conversation memory that is JDBC-backed, WINDOWED and SUMMARISED (implements Spring AI's ChatMemory, so the
// stock MessageChatMemoryAdvisor can use it).
//   get(): [System("summary of older turns")] + the last `memoryWindow` messages verbatim
//   add(): persist; when more than `summarizeAfter` messages are unsummarised, fold the older ones into the
//          rolling summary on a background virtual thread (keeps the prompt small without blocking the answer).
// Bounded prompt size => bounded cost and latency for long conversations, while still remembering early context.
@Component
public class SummarizingChatMemory implements ChatMemory {

    private static final Logger log = LoggerFactory.getLogger(SummarizingChatMemory.class);

    private final ConversationRepository repo;
    private final ModelRouter router;
    private final ExecutorService background;
    private final int window;
    private final int summarizeAfter;
    private final Set<UUID> summarizing = ConcurrentHashMap.newKeySet();

    // Window sizes come from app.chat.*.
    public SummarizingChatMemory(ConversationRepository repo, ModelRouter router,
                                 @Qualifier("backgroundExecutor") ExecutorService background, AppProperties props) {
        this.repo = repo;
        this.router = router;
        this.background = background;
        this.window = props.chat().memoryWindow();
        this.summarizeAfter = props.chat().summarizeAfter();
    }

    // Persists user/assistant messages (system and tool messages are not part of the conversation history).
    @Override
    public void add(String conversationId, List<Message> messages) {
        UUID id = UUID.fromString(conversationId);
        for (Message m : messages) {
            if (m.getMessageType() == MessageType.USER || m.getMessageType() == MessageType.ASSISTANT) {
                String text = m.getText() == null ? "" : LlmJson.stripThinking(m.getText());
                repo.addMessage(id, m.getMessageType().name(), text);
            }
        }
        maybeSummarizeAsync(id);
    }

    // Returns the summary (if any) followed by the most recent window of messages.
    @Override
    public List<Message> get(String conversationId) {
        UUID id = UUID.fromString(conversationId);
        var conversation = repo.find(id).orElse(null);
        if (conversation == null) {
            return List.of();
        }
        List<ConversationRepository.StoredMessage> recent = repo.messagesAfter(id, conversation.summarizedUpto());
        List<ConversationRepository.StoredMessage> windowed =
                recent.size() > window ? recent.subList(recent.size() - window, recent.size()) : recent;
        List<Message> result = new ArrayList<>();
        if (conversation.summary() != null && !conversation.summary().isBlank()) {
            result.add(new SystemMessage("Summary of the earlier conversation: " + conversation.summary()));
        }
        for (ConversationRepository.StoredMessage m : windowed) {
            result.add("USER".equals(m.role()) ? new UserMessage(m.content()) : new AssistantMessage(m.content()));
        }
        return result;
    }

    // Removes the conversation's messages.
    @Override
    public void clear(String conversationId) {
        repo.clear(UUID.fromString(conversationId));
    }

    // Starts summarisation in the background if needed (at most one per conversation at a time).
    private void maybeSummarizeAsync(UUID id) {
        if (!summarizing.add(id)) {
            return;
        }
        background.submit(() -> {
            try {
                summarizeIfNeeded(id);
            } catch (RuntimeException e) {
                log.info("Conversation summarisation skipped: {}", e.getMessage());
            } finally {
                summarizing.remove(id);
            }
        });
    }

    // Folds everything except the newest `window` messages into the rolling summary.
    void summarizeIfNeeded(UUID id) {
        var conversation = repo.find(id).orElse(null);
        if (conversation == null) {
            return;
        }
        List<ConversationRepository.StoredMessage> pending = repo.messagesAfter(id, conversation.summarizedUpto());
        if (pending.size() <= summarizeAfter) {
            return;
        }
        List<ConversationRepository.StoredMessage> toFold = pending.subList(0, pending.size() - window);
        StringBuilder transcript = new StringBuilder();
        if (conversation.summary() != null) {
            transcript.append("Previous summary: ").append(conversation.summary()).append("\n\n");
        }
        for (ConversationRepository.StoredMessage m : toFold) {
            transcript.append(m.role()).append(": ").append(m.content()).append('\n');
        }
        String prompt = """
                Summarise this conversation between a developer and a code assistant in at most 120 words.
                Keep file paths, class/method names, decisions and open questions. Output only the summary.

                """ + transcript;
        String summary = LlmJson.stripThinking(router.call(new Prompt(new UserMessage(prompt))).getResult().getOutput().getText());
        repo.updateSummary(id, summary, toFold.get(toFold.size() - 1).id());
    }
}
