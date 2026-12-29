package ru.safeai.gateway.chat.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.safeai.gateway.chat.service.MessageErasureRequests;
import ru.safeai.gateway.chat.service.MessageErasureRequests.Capability;
import ru.safeai.gateway.chat.service.MessageErasureRequests.View;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.io.IOException;
import java.util.UUID;

@RestController
@RequestMapping("/api/chats")
@PreAuthorize("hasAnyRole('ADMIN','USER') and !hasRole('SUPER_ADMIN')")
public class MessageErasureController {
    private static final String TARGET = "/{chatId}/messages/{messageId}/erasure";
    private final MessageErasureRequests service;

    public MessageErasureController(MessageErasureRequests service) {
        this.service = service;
    }

    @GetMapping("/message-erasure/capability")
    public ResponseEntity<Capability> capability(
            @AuthenticationPrincipal(errorOnInvalidType = true) SafeAiUserPrincipal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.capability(actor));
    }

    @GetMapping(TARGET)
    public ResponseEntity<View> status(@PathVariable UUID chatId, @PathVariable UUID messageId,
            @AuthenticationPrincipal(errorOnInvalidType = true) SafeAiUserPrincipal actor) {
        return response(service.status(actor, chatId, messageId));
    }

    @PostMapping(TARGET)
    public ResponseEntity<View> submit(@PathVariable UUID chatId, @PathVariable UUID messageId,
            @AuthenticationPrincipal(errorOnInvalidType = true) SafeAiUserPrincipal actor,
            HttpServletRequest request) throws IOException {
        return change(actor, chatId, messageId, false, request);
    }

    @PostMapping(TARGET + "/withdraw")
    public ResponseEntity<View> withdraw(@PathVariable UUID chatId, @PathVariable UUID messageId,
            @AuthenticationPrincipal(errorOnInvalidType = true) SafeAiUserPrincipal actor,
            HttpServletRequest request) throws IOException {
        return change(actor, chatId, messageId, true, request);
    }

    private ResponseEntity<View> change(SafeAiUserPrincipal actor, UUID chat, UUID message,
                                         boolean withdraw, HttpServletRequest request) throws IOException {
        if (request.getQueryString() != null || request.getContentLengthLong() > 0
                || request.getInputStream().read() != -1) {
            throw new BadRequestException("Для этой команды не нужны параметры или тело запроса.");
        }
        return response(service.change(actor, chat, message, withdraw,
                single(request, "If-Match"), single(request, "Idempotency-Key")));
    }

    private static String single(HttpServletRequest request, String name) {
        var headers = request.getHeaders(name);
        if (!headers.hasMoreElements()) throw invalidHeaders();
        String value = headers.nextElement();
        if (headers.hasMoreElements()) throw invalidHeaders();
        return value;
    }

    private static BadRequestException invalidHeaders() {
        return new BadRequestException("Укажите по одному значению If-Match и Idempotency-Key.");
    }

    private static ResponseEntity<View> response(View view) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag("\"" + view.revision() + "\"").body(view);
    }
}
