package com.anveshak.service;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.anveshak.DTOs.InnerPaperSummaryDTO;
import com.anveshak.DTOs.LiteratureReviewRequest;
import com.anveshak.DTOs.LiteratureReviewResponse;
import com.anveshak.Exception.ResearchPaperNotFoundException;
import com.anveshak.model.PaperChunk;
import com.anveshak.model.PaperSummary;
import com.anveshak.model.ResearchPaper;
import com.anveshak.model.User;
import com.anveshak.repository.PaperSummaryRepository;
import com.anveshak.repository.ResearchPaperRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class PaperSummaryService {
    public static final String FAILED = "FAILED";
    private static final String METADATA_ONLY = "METADATA_ONLY";
    private static final String FULL_TEXT = "FULL_TEXT";
    private static final String NOT_STATED = "Not stated in the provided context";

    private final PaperSummaryRepository paperSummaryRepository;
    private final ResearchPaperRepository researchPaperRepository;
    private final GeminiService geminiService;
    private final PromptService promptService;
    private final ObjectMapper json = new ObjectMapper();

    public PaperSummary savePaperSummary(List<PaperChunk> chunks, ResearchPaper paper) {
        PaperSummary summary = paperSummaryRepository.findById(paper.getId()).orElseGet(PaperSummary::new);
        summary.setPaper(paper);
        if (chunks.isEmpty()) {
            fillFallback(summary, METADATA_ONLY);
        } else {
            try {
                JsonNode result = json.reader()
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(geminiService.generateAnwerInJSON(
                        promptService.buildSummaryPrompt(paper, chunks), geminiService.buildSummarySchema()));
                String objective = field(result, "objective");
                String methodology = field(result, "methodology");
                String dataset = field(result, "dataset");
                String findings = field(result, "keyFindings");
                String limitations = field(result, "limitations");
                String futureWork = field(result, "futureWork");
                summary.setObjective(objective);
                summary.setMethodology(methodology);
                summary.setDataset(dataset);
                summary.setKeyFindings(findings);
                summary.setLimitations(limitations);
                summary.setFutureWork(futureWork);
                summary.setStatus(FULL_TEXT);
            } catch (Exception e) {
                // No model response, request body or upstream credentials in logs.
                log.warn("Full-text summary generation failed for paper {}", paper.getId());
                fillFallback(summary, FAILED);
            }
        }
        return paperSummaryRepository.save(summary);
    }

    private static String field(JsonNode result, String key) {
        if (result == null || !result.isObject() || !result.path(key).isTextual()) {
            throw new IllegalArgumentException("Missing summary field");
        }
        String value = result.path(key).asText().strip();
        if (value.isEmpty() || value.length() > 2000) {
            throw new IllegalArgumentException("Invalid summary field");
        }
        return value;
    }

    private static void fillFallback(PaperSummary summary, String status) {
        String metadata = summary.getPaper().getAbstractText();
        summary.setObjective(metadata == null || metadata.isBlank() ? NOT_STATED
                : metadata.substring(0, Math.min(2000, metadata.length())));
        summary.setMethodology(NOT_STATED);
        summary.setDataset(NOT_STATED);
        summary.setKeyFindings(NOT_STATED);
        summary.setLimitations(NOT_STATED);
        summary.setFutureWork(NOT_STATED);
        summary.setStatus(status);
    }

    List<PaperSummary> getAllPaperSummaries(List<ResearchPaper> ownedPapers) {
        return ownedPapers.stream().map(paper -> {
            if (paper.getRagIndexVersion() > 0) {
                var saved = paperSummaryRepository.findById(paper.getId());
                if (saved.isPresent()) {
                    return saved.get();
                }
            }
            PaperSummary metadata = new PaperSummary();
            metadata.setId(paper.getId());
            metadata.setPaper(paper);
            fillFallback(metadata, paper.getRagIndexVersion() == 0 ? "REINDEX_REQUIRED" : METADATA_ONLY);
            return metadata;
        }).toList();
    }

    @Transactional
    public LiteratureReviewResponse getPaperReviewResponse(LiteratureReviewRequest request, User user) {
        List<UUID> ids = paperIds(request.paperIdStrings());
        // Authorize the entire selection before loading any private evidence.
        var papers = ids.stream().map(id -> researchPaperRepository.findByIdAndOwner(id, user)
                .orElseThrow(() -> new ResearchPaperNotFoundException(id))).toList();
        var dtos = getAllPaperSummaries(papers).stream()
                .map(summary -> new InnerPaperSummaryDTO(summary.getObjective(), summary.getMethodology(),
                        summary.getDataset(), summary.getKeyFindings(), summary.getLimitations(),
                        summary.getFutureWork(), summary.getStatus())).toList();
        return new LiteratureReviewResponse(dtos);
    }

    static List<UUID> paperIds(String[] ids) {
        if (ids == null || ids.length == 0 || ids.length > 10) {
            throw new IllegalArgumentException("Select between 1 and 10 papers");
        }
        return Arrays.stream(ids).map(UUID::fromString).toList();
    }
}
