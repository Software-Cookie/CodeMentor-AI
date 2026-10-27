package dev.codementor.generation;

import dev.codementor.common.ApiException;
import dev.codementor.generation.memory.ConversationRepository;
import dev.codementor.security.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

// REST/SSE endpoints for grounded chat.
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ChatService chat;
    private final ConversationRepository conversations;

    // Collaborators are injected.
    public ChatController(ChatService chat, ConversationRepository conversations) {
        this.chat = chat;
        this.conversations = conversations;
    }

    // Body of a chat request.
    public record ChatRequest(
            @NotNull Long repoId,
            @NotBlank @Size(max = 2000) String question,
            UUID conversationId,
            @Size(max = 32) String language,
            @Size(max = 300) String pathPrefix) {

        // Converts to the service input.
        ChatService.ChatInput toInput() {
            return new ChatService.ChatInput(repoId, question.strip(), conversationId, language, pathPrefix);
        }
    }

    // POST /api/chat -> full answer with citations.
    @PostMapping
    public ChatAnswer ask(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest body) {
        return chat.ask(AuthUser.from(jwt), body.toInput());
    }

    // POST /api/chat/stream -> Server-Sent Events (token by token).
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest body) {
        return chat.stream(AuthUser.from(jwt), body.toInput());
    }

    // GET /api/chat/conversations/{id}/messages -> stored history (owner only).
    @GetMapping("/conversations/{id}/messages")
    public List<ConversationRepository.StoredMessage> history(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        AuthUser user = AuthUser.from(jwt);
        var conversation = conversations.find(id).orElseThrow(() -> ApiException.notFound("Conversation"));
        if (conversation.userId() != user.id()) {
            throw ApiException.notFound("Conversation");
        }
        return conversations.messagesAfter(id, 0);
    }
}
