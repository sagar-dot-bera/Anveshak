package com.anveshak.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import com.anveshak.model.PaperChunk;

public interface PaperChunkRepository extends JpaRepository<PaperChunk, UUID> {
    interface Match {
        UUID getId();
        UUID getPaperId();
        String getContent();
        Integer getPageNumber();
        double getSimilarity();
    }

    // Exact within the authorized paper. The paper-id index keeps this efficient even
    // when the global HNSW candidate set would miss chunks after filtering.
    @Query(value = """
            WITH scoped AS MATERIALIZED (
                SELECT id, paper_id, content, page_number, embeddings
                FROM paper_chunks
                WHERE paper_id = :paperId AND embeddings IS NOT NULL AND page_number > 0
            )
            SELECT id, paper_id AS "paperId", content, page_number AS "pageNumber",
                   1 - (embeddings <=> CAST(:embedding AS vector)) AS similarity
            FROM scoped
            WHERE 1 - (embeddings <=> CAST(:embedding AS vector)) >= :threshold
            ORDER BY embeddings <=> CAST(:embedding AS vector), id
            LIMIT :limit
            """, nativeQuery = true)
    List<Match> semanticSearch(UUID paperId, String embedding, double threshold, int limit);

    @Query("select c.id from PaperChunk c where c.paper.id = :paperId and c.pageNumber > 0 and c.id in :ids")
    List<UUID> findCurrentSourceIds(UUID paperId, List<UUID> ids);

    @Modifying
    @Query("delete from PaperChunk c where c.paper.id = :paperId")
    void deleteByPaperId(UUID paperId);

    List<PaperChunk> findByPaperIdOrderByChunkIndexAsc(UUID paperId);
}
