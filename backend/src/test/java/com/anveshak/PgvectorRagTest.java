package com.anveshak;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.anveshak.DTOs.ChatMessageRequest;
import com.anveshak.DTOs.LiteratureReviewRequest;
import com.anveshak.DTOs.NewChatSessionRequest;
import com.anveshak.DTOs.NewPaperRequest;
import com.anveshak.DTOs.PaperLookupRequest;
import com.anveshak.DTOs.UpdatePaperRequest;
import com.anveshak.Exception.EmbeddingServiceException;
import com.anveshak.Exception.ResearchPaperNotFoundException;
import com.anveshak.client.EmbeddingServiceClient;
import com.anveshak.model.User;
import com.anveshak.repository.PaperChunkRepository;
import com.anveshak.repository.PaperSummaryRepository;
import com.anveshak.repository.UserRepository;
import com.anveshak.service.FileStorageService;
import com.anveshak.service.GeminiService;
import com.anveshak.service.PaperChatService;
import com.anveshak.service.PaperChunkService;
import com.anveshak.service.PaperSummaryService;
import com.anveshak.service.PdfService;
import com.anveshak.service.PromptService;
import com.anveshak.service.ResearchPaperService;
import com.pgvector.PGvector;

@DataJpaTest(showSql = false, properties = {"spring.jpa.show-sql=false", "spring.jpa.hibernate.ddl-auto=validate"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PdfService.class, PaperChatService.class, PaperChunkService.class, PaperSummaryService.class,
        PromptService.class, ResearchPaperService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "ANVESHAK_TEST_DB_URL", matches = ".+")
class PgvectorRagTest {
    @Autowired JdbcTemplate sql;
    @Autowired UserRepository users;
    @Autowired PaperChunkRepository chunks;
    @Autowired PaperSummaryRepository summaries;
    @Autowired ResearchPaperService papers;
    @Autowired PaperSummaryService review;
    @Autowired PaperChatService chat;
    @MockitoBean EmbeddingServiceClient encoder;
    @MockitoBean GeminiService gemini;
    @MockitoBean FileStorageService storage;

    private static final String SUMMARY = """
            {"objective":"Measure outcomes.","methodology":"Random allocation.","dataset":"24 subjects.",
            "keyFindings":"Outcome improved.","limitations":"Small trial.","futureWork":"Not stated."}
            """;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> System.getenv("ANVESHAK_TEST_DB_URL"));
        properties.add("spring.datasource.username", () -> System.getenv("ANVESHAK_TEST_DB_USER"));
        properties.add("spring.datasource.password", () -> System.getenv("ANVESHAK_TEST_DB_PASSWORD"));
    }

    @Test
    void appliesFlywayIndexAndFindsOnlyMatchingPagesInTheRequestedPaper() throws Exception {
        var index = sql.queryForObject("select indexdef from pg_indexes where indexname='paper_chunks_embedding_idx'",
                String.class);
        assertNotNull(index);
        assertTrue(index.contains("USING hnsw (embeddings vector_cosine_ops)"));
        assertEquals("vector(384)", sql.queryForObject("""
                select format_type(atttypid, atttypmod) from pg_attribute
                where attrelid = 'paper_chunks'::regclass and attname = 'embeddings'
                """, String.class));

        User owner = owner();
        stubIndexing();
        var target = papers.createPaper(owner, request("Trial"), pdf("", "Target evidence.", "Irrelevant evidence."));
        var foreign = papers.createPaper(owner(), request("Foreign"), pdf("Foreign evidence."));
        String vector = new PGvector(vector(0)).toString();
        var result = chunks.semanticSearch(target.id(), vector, 0.5, 8);
        assertEquals(1, result.size());
        assertEquals(2, result.getFirst().getPageNumber());
        assertEquals(1.0, result.getFirst().getSimilarity(), 1e-6);
        assertEquals(target.id(), result.getFirst().getPaperId());
        assertNotEquals(foreign.id(), result.getFirst().getPaperId());
        assertEquals(List.of(0, 1), chunks.findByPaperIdOrderByChunkIndexAsc(target.id())
                .stream().map(c -> c.getChunkIndex()).toList());

        List<String> plan = sql.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                WITH scoped AS MATERIALIZED (
                    SELECT id, paper_id, content, page_number, embeddings
                    FROM paper_chunks WHERE paper_id = ? AND embeddings IS NOT NULL AND page_number > 0
                )
                SELECT id, paper_id, page_number, 1 - (embeddings <=> CAST(? AS vector)) AS similarity
                FROM scoped WHERE 1 - (embeddings <=> CAST(? AS vector)) >= 0.5
                ORDER BY embeddings <=> CAST(? AS vector), id LIMIT 8
                """, String.class, target.id(), vector, vector, vector);
        assertTrue(plan.stream().anyMatch(line -> line.contains("Execution Time")));
        System.out.println(String.join("\n", plan));
    }

    @Test
    void legacyReindexAndPdfReplacementAreResumableAndAtomic() throws Exception {
        User owner = owner();
        stubIndexing();
        var created = papers.createPaper(owner, request("Trial"), pdf("Original evidence."));
        var lookup = new PaperLookupRequest(created.id());
        var oldId = chunks.findByPaperIdOrderByChunkIndexAsc(created.id()).getFirst().getId();
        sql.update("update research_papers set rag_index_version=0 where id=?", created.id());
        assertTrue(papers.getPaper(lookup, owner).reindexRequired());
        User stranger = owner();
        assertThrows(ResearchPaperNotFoundException.class, () -> papers.reindex(created.id(), stranger));
        when(storage.download(created.pdfUrl())).thenReturn(new ByteArrayInputStream(pdf("Reindexed evidence.").getBytes()));

        var indexed = papers.reindex(created.id(), owner);
        assertFalse(indexed.reindexRequired());
        var reindexedChunk = chunks.findByPaperIdOrderByChunkIndexAsc(created.id()).getFirst();
        assertNotEquals(oldId, reindexedChunk.getId());
        assertTrue(reindexedChunk.getContent().contains("Reindexed evidence."));
        papers.reindex(created.id(), owner);
        verify(storage, times(1)).download(created.pdfUrl());

        when(encoder.embedBatch(anyList())).thenThrow(new EmbeddingServiceException("Unavailable"));
        assertThrows(EmbeddingServiceException.class,
                () -> papers.updatePaper(lookup, update(), pdf("Replacement evidence."), owner));
        assertEquals(created.pdfUrl(), papers.getPaper(lookup, owner).pdfUrl());
        assertTrue(chunks.existsById(reindexedChunk.getId()));
        verify(storage, times(1)).upload(any());

        stubIndexing();
        when(gemini.generateAnwerInJSON(anyString(), isNull())).thenReturn("invalid JSON");
        assertThrows(ResponseStatusException.class,
                () -> papers.updatePaper(lookup, update(), pdf("Replacement evidence."), owner));
        assertEquals(created.pdfUrl(), papers.getPaper(lookup, owner).pdfUrl());
        assertTrue(chunks.existsById(reindexedChunk.getId()));
        assertEquals("FULL_TEXT", summaries.findById(created.id()).orElseThrow().getStatus());
        verify(storage, never()).delete(created.pdfUrl());

        when(gemini.generateAnwerInJSON(anyString(), isNull())).thenReturn(SUMMARY);
        var replaced = papers.updatePaper(lookup, update(), pdf("Replacement evidence."), owner);
        assertNotEquals(created.pdfUrl(), replaced.pdfUrl());
        assertFalse(chunks.existsById(reindexedChunk.getId()));
        assertTrue(chunks.findByPaperIdOrderByChunkIndexAsc(created.id()).getFirst().getContent().contains("Replacement"));
        assertEquals("FULL_TEXT", replaced.summaryStatus());
        verify(storage).delete(created.pdfUrl());
    }

    @Test
    void scannedPdfHasOnlyMetadataAndReviewRejectsAnotherUsersPaper() throws Exception {
        User owner = owner();
        when(storage.upload(any())).thenReturn(uniqueStorageKey());
        when(encoder.getDocumentEmbedding(anyString(), anyString())).thenReturn(vector(0));
        var created = papers.createPaper(owner, request("Scanned trial"), pdf(""));
        var request = new LiteratureReviewRequest(new String[]{created.id().toString()});
        assertFalse(created.fullTextAvailable());
        assertEquals("METADATA_ONLY", created.summaryStatus());
        assertTrue(chunks.findByPaperIdOrderByChunkIndexAsc(created.id()).isEmpty());
        assertThrows(ResearchPaperNotFoundException.class, () -> review.getPaperReviewResponse(request, owner()));
        assertThrows(ResearchPaperNotFoundException.class,
                () -> papers.downloadPaperPdf(new PaperLookupRequest(created.id()), owner()));
        assertNotNull(review.getPaperReviewResponse(request, owner));
        verifyNoInteractions(gemini);
        verify(encoder, never()).embedBatch(anyList());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ANVESHAK_TEST_ENCODER_URL", matches = ".+")
    void springClientConsumesTheLiveOnnxApi() {
        var client = new EmbeddingServiceClient(System.getenv("ANVESHAK_TEST_ENCODER_URL"));
        var passages = client.chunkPage("A sample of classroom ventilation data.");
        assertEquals(1, passages.size());
        var embeddings = client.embedBatch(List.of(passages.getFirst(), "Satellite imaging."));
        assertEquals(384, embeddings.getFirst().length);
        assertArrayEquals(client.getQueryEmbedding(passages.getFirst()), embeddings.getFirst(), 2e-6f);
        assertEquals(384, client.getDocumentEmbedding("Trial methodology", null).length);
        assertThrows(IllegalArgumentException.class, () -> client.getQueryEmbedding("apple ".repeat(255)));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ANVESHAK_TEST_ENCODER_URL", matches = ".+")
    void onnxAndPgvectorBackAPersistedChatTurn() throws Exception {
        var actualEncoder = new EmbeddingServiceClient(System.getenv("ANVESHAK_TEST_ENCODER_URL"));
        when(encoder.chunkPage(anyString())).thenAnswer(call -> actualEncoder.chunkPage(call.getArgument(0)));
        when(encoder.embedBatch(anyList())).thenAnswer(call -> actualEncoder.embedBatch(call.getArgument(0)));
        when(encoder.getDocumentEmbedding(anyString(), anyString())).thenAnswer(call ->
                actualEncoder.getDocumentEmbedding(call.getArgument(0), call.getArgument(1)));
        when(encoder.getQueryEmbedding(anyString())).thenAnswer(call -> actualEncoder.getQueryEmbedding(call.getArgument(0)));
        when(storage.upload(any())).thenAnswer(call -> uniqueStorageKey());
        when(gemini.generateAnwerInJSON(anyString(), isNull())).thenReturn(SUMMARY);
        when(gemini.generateChatJson(anyString(), anyString(), any(), eq(1024))).thenReturn("""
                {"answerable":true,"answer":"The fans lowered carbon dioxide.","sourceIds":["S1"]}
                """);

        User owner = owner();
        var paper = papers.createPaper(owner, request("Ventilation trial"),
                pdf("Window fans reduced carbon dioxide in classrooms.", "Habitat loss reduced monarch populations."));
        var session = chat.createChatSession(new NewChatSessionRequest(paper.id().toString()), owner);
        UUID sessionId = UUID.fromString(session.sessionId());
        var response = chat.sendMessage(sessionId, new ChatMessageRequest("Did window fans reduce carbon dioxide?"), owner);
        assertEquals("ANSWERED", response.status());
        assertEquals(paper.id(), response.sources().getFirst().paperId());
        assertEquals(1, response.sources().getFirst().pageNumber());
        var history = chat.getMessagesBySessionId(sessionId, owner);
        assertEquals(List.of("assistant", "user"), history.stream().map(m -> m.role()).toList());
        assertEquals(response.sources(), history.getFirst().sources());

        papers.updatePaper(new PaperLookupRequest(paper.id()), update(), pdf("A replacement text."), owner);
        assertEquals("STALE_EVIDENCE", chat.getMessagesBySessionId(sessionId, owner).getFirst().status());
        assertTrue(chat.getMessagesBySessionId(sessionId, owner).getFirst().sources().isEmpty());
    }

    private void stubIndexing() throws Exception {
        doAnswer(call -> {
            List<String> passages = call.getArgument(0);
            return passages.stream().map(text -> vector(text.contains("Irrelevant") ? 1 : 0)).toList();
        }).when(encoder).embedBatch(anyList());
        when(encoder.chunkPage(anyString())).thenAnswer(call -> List.of(call.getArgument(0, String.class)));
        when(encoder.getDocumentEmbedding(anyString(), anyString())).thenReturn(vector(0));
        when(storage.upload(any())).thenAnswer(call -> uniqueStorageKey());
        when(gemini.generateAnwerInJSON(anyString(), isNull())).thenReturn(SUMMARY);
    }

    private User owner() {
        String handle = UUID.randomUUID().toString();
        return users.save(new User("RAG", "Test", handle, handle + "@example.test", true));
    }

    private static String uniqueStorageKey() {
        return "papers/" + UUID.randomUUID() + ".pdf";
    }

    private static float[] vector(int position) {
        float[] vector = new float[384];
        vector[position] = 1;
        return vector;
    }

    private static NewPaperRequest request(String title) {
        return new NewPaperRequest(title, "Test metadata", new String[]{"A Researcher"}, 2026, new String[]{});
    }

    private static UpdatePaperRequest update() {
        return new UpdatePaperRequest(null, null, null, null, null);
    }

    private static MockMultipartFile pdf(String... texts) throws Exception {
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (String text : texts) {
                PDPage page = new PDPage();
                document.addPage(page);
                if (!text.isEmpty()) {
                    try (var content = new PDPageContentStream(document, page)) {
                        content.beginText();
                        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        content.newLineAtOffset(50, 700);
                        content.showText(text);
                        content.endText();
                    }
                }
            }
            document.save(out);
            return new MockMultipartFile("pdfFile", "fixture.pdf", "application/pdf", out.toByteArray());
        }
    }
}
