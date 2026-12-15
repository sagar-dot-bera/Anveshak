package com.anveshak.service;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.anveshak.client.EmbeddingServiceClient;
import com.anveshak.model.PaperChunk;
import com.anveshak.model.ResearchPaper;
import com.anveshak.repository.PaperChunkRepository;
import com.pgvector.PGvector;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PaperChunkService {
    private final PdfService pdfService;
    private final PaperChunkRepository paperChunkRepository;
    private final EmbeddingServiceClient embeddingService;

    /** Prepare every passage and vector before replacing any indexed evidence. */
    public List<PaperChunk> preparePaperChunks(MultipartFile file, ResearchPaper paper) throws IOException {
        List<PaperChunk> chunks = new ArrayList<>();
        for (PdfService.Page page : pdfService.extractPages(file)) {
            for (String text : embeddingService.chunkPage(page.text())) {
                PaperChunk chunk = new PaperChunk();
                chunk.setContent(text);
                chunk.setPageNumber(page.number());
                chunk.setChunkIndex(chunks.size());
                chunk.setPaper(paper);
                chunk.setCreatedAt(Instant.now());
                chunks.add(chunk);
            }
        }
        for (int start = 0; start < chunks.size(); start += EmbeddingServiceClient.BATCH_SIZE) {
            var batch = chunks.subList(start, Math.min(chunks.size(), start + EmbeddingServiceClient.BATCH_SIZE));
            var vectors = embeddingService.embedBatch(batch.stream().map(PaperChunk::getContent).toList());
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).setEmbeddings(vectors.get(i));
            }
        }
        return chunks;
    }

    public List<PaperChunk> getChunksByPaperId(UUID paperId) {
        return paperChunkRepository.findByPaperIdOrderByChunkIndexAsc(paperId);
    }

    public List<PaperChunkRepository.Match> semanticSearch(float[] embedding, int limit, double threshold, UUID paperId) {
        return paperChunkRepository.semanticSearch(paperId, new PGvector(embedding).toString(), threshold, limit);
    }
}
