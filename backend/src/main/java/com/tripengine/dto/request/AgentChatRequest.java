package com.tripengine.dto.request;

import jakarta.validation.constraints.NotBlank;

import java.util.List;

public record AgentChatRequest(
        @NotBlank(message = "Message is required") String message,
        Integer activeDay,
        List<ChatTurn> history
) {
    public record ChatTurn(String role, String text) {}
}
