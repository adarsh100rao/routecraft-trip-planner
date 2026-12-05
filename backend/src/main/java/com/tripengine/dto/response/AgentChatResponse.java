package com.tripengine.dto.response;

import java.util.List;

public record AgentChatResponse(
        String reply,
        List<String> actionsTaken,
        TripResponse trip,
        boolean modified
) {}
