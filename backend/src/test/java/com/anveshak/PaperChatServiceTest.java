package com.anveshak;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import com.anveshak.DTOs.ChatMessageRequest;
import com.anveshak.DTOs.NewChatSessionRequest;
import com.anveshak.Exception.ChatSessionNotFoundException;
import com.anveshak.Exception.EmbeddingServiceException;
import com.anveshak.Exception.ResearchPaperNotFoundException;
import com.anveshak.client.EmbeddingServiceClient;
import com.anveshak.config.RagProperties;
import com.anveshak.model.ChatMessage;
import com.anveshak.model.ChatSession;
import com.anveshak.model.ResearchPaper;
import com.anveshak.model.User;
import com.anveshak.repository.ChatMessageRepository;
import com.anveshak.repository.ChatSessionRepository;
import com.anveshak.repository.PaperChunkRepository;
import com.anveshak.repository.ResearchPaperRepository;
import com.anveshak.service.GeminiService;
import com.anveshak.service.PaperChatService;
import com.anveshak.service.PaperChunkService;
import com.anveshak.service.ResearchPaperService;

@ExtendWith(MockitoExtension.class)
class PaperChatServiceTest {
    @Mock ChatSessionRepository sessions;
    @Mock ChatMessageRepository messages;
    @Mock PaperChunkService chunks;
    @Mock ResearchPaperService researchPapers;
    @Mock ResearchPaperRepository papers;
    @Mock PaperChunkRepository chunkRepository;
    @Mock GeminiService gemini;
    @Mock EmbeddingServiceClient encoder;

    private PaperChatService chat;
    private final User user = new User();
    private final UUID sessionId = UUID.randomUUID();
    private final UUID paperId = UUID.randomUUID();
    private final float[] vector = new float[384];
    private final ResearchPaper paper = new ResearchPaper();
    private final ChatSession session = new ChatSession();

    @BeforeEach
    void setUp() {
        chat = new PaperChatService(sessions, messages, chunks, researchPapers, papers, chunkRepository,
                gemini, encoder, new RagProperties(8, 0.25, 6, 3000, 10_000));
        paper.setId(paperId);
        paper.setFullTextAvailable(true);
        paper.setRagIndexVersion(1);
        session.setId(sessionId);
        session.setPaper(paper);
    }

    @Test
    void cannotCreateSessionOnSomeoneElsesPaper() {
        when(researchPapers.findOwnedPaper(paperId, user)).thenThrow(new ResearchPaperNotFoundException(paperId));
        assertThrows(ResearchPaperNotFoundException.class,
                () -> chat.createChatSession(new NewChatSessionRequest(paperId.toString()), user));
        verifyNoInteractions(sessions);
    }

    @Test
    void cannotReadWriteOrDeleteSomeoneElsesSession() {
        assertThrows(ChatSessionNotFoundException.class, () -> chat.sendMessage(sessionId, new ChatMessageRequest("hi"), user));
        assertThrows(ChatSessionNotFoundException.class, () -> chat.getMessagesBySessionId(sessionId, user));
        assertThrows(ChatSessionNotFoundException.class, () -> chat.deleteChatSession(sessionId, user));
        verify(sessions, times(3)).findByIdAndUser(sessionId, user);
        verifyNoMoreInteractions(sessions);
        verifyNoInteractions(gemini, chunks, messages, papers, encoder);
    }

    @Test
    void rewritesFollowUpUsesChronologicalHistoryAndPersistsVerifiedCitation() {
        ownSession();
        when(messages.findBySessionOrderByCreatedAtDescIdDesc(session, PageRequest.of(0, 12)))
                .thenReturn(List.of(message("assistant", "The Falcon estimator."), message("user", "What is the estimator?")));
        when(encoder.getQueryEmbedding("What limitations does the Falcon estimator have?")).thenReturn(vector);
        PaperChunkRepository.Match match = match();
        when(chunks.semanticSearch(vector, 24, 0.25, paperId)).thenReturn(List.of(match, match));
        when(gemini.generateChatJson(anyString(), anyString(), any(), eq(256)))
                .thenReturn("{\"query\":\"What limitations does the Falcon estimator have?\"}");
        when(gemini.generateChatJson(anyString(), anyString(), any(), eq(1024))).thenReturn(
                "{\"answerable\":true,\"answer\":\"It is sensitive to noise.\",\"sourceIds\":[\"S1\"]}");

        var response = chat.sendMessage(sessionId, new ChatMessageRequest("What are its limitations?"), user);
        assertEquals("ANSWERED", response.status());
        assertEquals(match.getId(), response.sources().getFirst().chunkId());
        assertEquals(3, response.sources().getFirst().pageNumber());

        var prompts = ArgumentCaptor.forClass(String.class);
        verify(gemini, times(2)).generateChatJson(prompts.capture(), anyString(), any(), anyInt());
        for (String prompt : prompts.getAllValues()) {
            assertTrue(prompt.indexOf("What is the estimator?") < prompt.indexOf("The Falcon estimator."));
        }
        String generation = prompts.getAllValues().getLast();
        assertTrue(generation.contains("What are its limitations?"));
        assertTrue(generation.contains("The estimator is sensitive to noise."));
        assertFalse(generation.contains("S2"));
        assertFalse(generation.contains("What limitations does the Falcon estimator have?"));

        var stored = ArgumentCaptor.forClass(ChatMessage.class);
        verify(messages, times(2)).save(stored.capture());
        assertEquals(List.of("user", "assistant"), stored.getAllValues().stream().map(ChatMessage::getRole).toList());
        assertEquals(response.sources(), stored.getValue().getCitations());
    }

    @Test
    void standaloneQuestionWithHistorySkipsRewriteAndInvalidCitationsGetOneRetry() {
        ownSession();
        when(messages.findBySessionOrderByCreatedAtDescIdDesc(session, PageRequest.of(0, 12)))
                .thenReturn(List.of(message("user", "An earlier question")));
        String question = "How large was the sample?";
        when(encoder.getQueryEmbedding(question)).thenReturn(vector);
        var evidence = match();
        when(chunks.semanticSearch(vector, 24, 0.25, paperId)).thenReturn(List.of(evidence));
        when(gemini.generateChatJson(anyString(), anyString(), any(), eq(1024))).thenReturn(
                "{\"answerable\":true,\"answer\":\"A misleading guess\",\"sourceIds\":[\"S999\"]}",
                "{\"answerable\":true,\"answer\":\"See page 42\",\"sourceIds\":[\"S1\"]}");

        var response = chat.sendMessage(sessionId, new ChatMessageRequest(question), user);
        assertEquals("INSUFFICIENT_EVIDENCE", response.status());
        assertFalse(response.message().contains("42"));
        assertEquals(List.of(), response.sources());
        verify(gemini, times(2)).generateChatJson(anyString(), anyString(), any(), anyInt());
        verify(gemini, never()).generateChatJson(anyString(), anyString(), any(), eq(256));
    }

    @Test
    void noEvidenceSkipsGeneration() {
        ownSession();
        when(encoder.getQueryEmbedding("Unrelated query")).thenReturn(vector);

        var response = chat.sendMessage(sessionId, new ChatMessageRequest("Unrelated query"), user);
        assertEquals("INSUFFICIENT_EVIDENCE", response.status());
        verifyNoInteractions(gemini);
    }

    @Test
    void embeddingErrorDoesNotPersistAPartialTurn() {
        ownSession();
        when(encoder.getQueryEmbedding("Question")).thenThrow(new EmbeddingServiceException("Unavailable"));
        assertThrows(EmbeddingServiceException.class,
                () -> chat.sendMessage(sessionId, new ChatMessageRequest("Question"), user));
        verify(messages, never()).save(any());
        verifyNoInteractions(chunks, gemini);
    }

    private void ownSession() {
        when(sessions.findByIdAndUser(sessionId, user)).thenReturn(Optional.of(session));
        when(papers.lockOwnedEvidence(paperId, user)).thenReturn(Optional.of(paper));
        when(sessions.lockOwnedSession(sessionId, user)).thenReturn(Optional.of(session));
    }

    private static ChatMessage message(String role, String text) {
        ChatMessage message = new ChatMessage();
        message.setRole(role);
        message.setContent(text);
        return message;
    }

    private PaperChunkRepository.Match match() {
        var match = mock(PaperChunkRepository.Match.class);
        when(match.getId()).thenReturn(UUID.randomUUID());
        when(match.getPaperId()).thenReturn(paperId);
        when(match.getPageNumber()).thenReturn(3);
        when(match.getSimilarity()).thenReturn(0.8);
        when(match.getContent()).thenReturn("The estimator is sensitive to noise.");
        return match;
    }
}
