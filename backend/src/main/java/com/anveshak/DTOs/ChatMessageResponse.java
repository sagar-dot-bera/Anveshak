package com.anveshak.DTOs;

import java.util.List;
import java.util.UUID;

public record ChatMessageResponse(
        String message,
        String sessionId,
        String role,
        String status,
        List<Source> sources) {

    public record Source(String sourceId, UUID paperId, UUID chunkId, int pageNumber, double similarity) {}
}
