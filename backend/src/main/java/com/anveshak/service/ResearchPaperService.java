package com.anveshak.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.anveshak.Helper.ByteArrayMultipartFile;

import com.anveshak.DTOs.NewPaperRequest;
import com.anveshak.DTOs.PaperLookupRequest;
import com.anveshak.DTOs.PaperSearchRequest;
import com.anveshak.DTOs.ResearchPaperResponse;
import com.anveshak.DTOs.UpdatePaperRequest;
import com.anveshak.Exception.ResearchPaperNotFoundException;
import com.anveshak.client.EmbeddingServiceClient;
import com.anveshak.model.Author;
import com.anveshak.model.Keyword;
import com.anveshak.model.PaperChunk;
import com.anveshak.model.PaperSummary;
import com.anveshak.model.ResearchPaper;
import com.anveshak.model.User;
import com.anveshak.repository.AuthorRepository;
import com.anveshak.repository.KeywordRepository;
import com.anveshak.repository.ResearchPaperRepository;

import com.pgvector.PGvector;

import com.anveshak.DTOs.ImportPaperRequest;
import com.anveshak.repository.PaperSummaryRepository;
import com.anveshak.repository.PaperChunkRepository;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class ResearchPaperService {
    private static final int RAG_INDEX_VERSION = 1;
    private static final int MAX_PDF_BYTES = 50 * 1024 * 1024;

    private final ResearchPaperRepository researchPaperRepository;
    private final AuthorRepository authorRepository;
    private final KeywordRepository keywordRepository;
    private final FileStorageService fileStorageService;
    private final EmbeddingServiceClient embeddingServiceClient;
    private final PaperChunkService paperChunkService;
    private final PaperSummaryService paperSummaryService;
    private final PaperChunkRepository paperChunkRepository;
    private final PaperSummaryRepository paperSummaryRepository;
    private final HttpClient pdfDownloads = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Value("${arXiv.paper-pdf-base-url}")
    private String arxivPaperPdfBaseUrl;

    public ResearchPaperService(ResearchPaperRepository researchPaperRepository, AuthorRepository authorRepository,
            KeywordRepository keywordRepository, FileStorageService fileStorageService,
            EmbeddingServiceClient embeddingServiceClient, PaperChunkService paperChunkService,
            PaperSummaryService paperSummaryService,
            PaperChunkRepository paperChunkRepository, PaperSummaryRepository paperSummaryRepository) {
        this.researchPaperRepository = researchPaperRepository;
        this.authorRepository = authorRepository;
        this.keywordRepository = keywordRepository;
        this.fileStorageService = fileStorageService;
        this.embeddingServiceClient = embeddingServiceClient;
        this.paperChunkService = paperChunkService;
        this.paperSummaryService = paperSummaryService;
        this.paperChunkRepository = paperChunkRepository;
        this.paperSummaryRepository = paperSummaryRepository;
    }

    @Transactional(rollbackFor = IOException.class)
    public ResearchPaperResponse createPaper(User owner, NewPaperRequest request, MultipartFile pdfFile)
            throws IOException {
        validateOwner(owner);
        validateRequest(request);
        if (pdfFile == null || pdfFile.isEmpty()) {
            throw new IllegalArgumentException("PDF file is required for creating a paper.");
        }
        return saveAndProcessPaper(owner, request.title(), request.abstractText(), request.publicationYear(), request.authors(), request.keywords(), pdfFile);
    }

    private ResearchPaperResponse saveAndProcessPaper(User owner, String title, String abstractText, Integer publicationYear, String[] authors, String[] keywords, MultipartFile pdfFile) throws IOException {
        ResearchPaper paper = new ResearchPaper();
        paper.setOwner(owner);
        paper.setTitle(title.trim());
        paper.setAbstractText(abstractText == null ? "" : abstractText.trim());
        paper.setPublicationYear(publicationYear != null ? publicationYear : Instant.now().atZone(java.time.ZoneId.systemDefault()).getYear());
        paper.setCreatedAt(Instant.now());
        paper.setUpdatedAt(Instant.now());
        paper.setAuthors(resolveAuthors(authors));
        paper.setKeywords(resolveKeywords(keywords));

        if (!isValidPdfBytes(pdfFile.getBytes())) {
            throw new IllegalArgumentException("A valid PDF is required");
        }
        List<PaperChunk> chunks;
        try {
            chunks = paperChunkService.preparePaperChunks(pdfFile, paper);
        } catch (IOException e) {
            log.warn("PDF text could not be extracted; indexing metadata only");
            chunks = List.of();
        }
        paper.setEmbedding(documentEmbedding(paper));
        storeNewPdf(paper, pdfFile);
        researchPaperRepository.save(paper);
        return replaceIndex(paper, chunks, false);
    }

    @Transactional(rollbackFor = IOException.class)
    public ResearchPaperResponse reindex(UUID paperId, User owner) throws IOException {
        ResearchPaper paper = lockOwnedPaper(paperId, owner);
        var existing = paperSummaryRepository.findById(paperId);
        if (paper.getRagIndexVersion() == RAG_INDEX_VERSION && existing.isPresent()
                && !PaperSummaryService.FAILED.equals(existing.get().getStatus())) {
            return toResponse(paper, existing.get().getStatus());
        }
        List<PaperChunk> chunks = List.of();
        if (paper.getPdfUrl() != null && !paper.getPdfUrl().isBlank()) {
            try (InputStream pdf = openOwnedPdf(paper)) {
                byte[] bytes = pdf.readNBytes(MAX_PDF_BYTES + 1);
                if (bytes.length > MAX_PDF_BYTES || !isValidPdfBytes(bytes)) {
                    throw new IllegalArgumentException("The stored PDF is invalid or exceeds the 50 MiB limit");
                }
                MultipartFile file = new ByteArrayMultipartFile(
                        bytes, "pdfFile", "stored.pdf", "application/pdf");
                chunks = paperChunkService.preparePaperChunks(file, paper);
            }
        }
        paper.setEmbedding(documentEmbedding(paper));
        return replaceIndex(paper, chunks, false);
    }

    private ResearchPaperResponse replaceIndex(ResearchPaper paper, List<PaperChunk> chunks, boolean replacingPdf) {
        PaperSummary summary = paperSummaryService.savePaperSummary(chunks, paper);
        if (replacingPdf && PaperSummaryService.FAILED.equals(summary.getStatus())) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Could not regenerate the summary; original PDF retained");
        }
        paperChunkRepository.deleteByPaperId(paper.getId());
        paperChunkRepository.saveAll(chunks);
        paper.setRagIndexVersion(RAG_INDEX_VERSION);
        paper.setFullTextAvailable(!chunks.isEmpty());
        return toResponse(paper, summary.getStatus());
    }

    private float[] documentEmbedding(ResearchPaper paper) {
        if (paper.getTitle() == null || paper.getTitle().isBlank() || paper.getTitle().length() > 800
                || (paper.getAbstractText() != null && paper.getAbstractText().length() > 250_000)) {
            throw new IllegalArgumentException("Title or abstract exceeds the allowed metadata size");
        }
        return embeddingServiceClient.getDocumentEmbedding(paper.getTitle(), paper.getAbstractText());
    }

    private void storeNewPdf(ResearchPaper paper, MultipartFile pdf) throws IOException {
        String oldKey = paper.getPdfUrl();
        String newKey = fileStorageService.upload(pdf);
        paper.setPdfUrl(newKey);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED && !newKey.equals(oldKey)) {
                    deleteStoredPdf(oldKey);
                } else if (status == STATUS_ROLLED_BACK && !newKey.equals(oldKey)) {
                    deleteStoredPdf(newKey);
                }
            }
        });
    }

    private void deleteStoredPdf(String key) {
        if (key != null && key.matches("papers/[0-9a-f-]{36}\\.pdf")) {
            try {
                fileStorageService.delete(key);
            } catch (RuntimeException e) {
                log.warn("Could not remove an unused PDF from object storage");
            }
        }
    }

    @Transactional
    public ResearchPaperResponse importPaper(User owner, ImportPaperRequest request) {
        validateOwner(owner);
        if (request == null || request.title() == null || request.title().isBlank()) {
            throw new IllegalArgumentException("Paper title cannot be empty for import");
        }

        String paperTitle = request.title().trim();

        // 1. Check if paper already exists for this user
        Optional<ResearchPaper> existingPaper = researchPaperRepository.findByOwnerAndTitle(owner, paperTitle);
        if (existingPaper.isPresent()) {
            ResearchPaper p = existingPaper.get();
            return toResponse(p);
        }

        // 2. Resolve external PDF download URL
        String pdfLink = request.pdfUrl();
        if (pdfLink == null || pdfLink.isBlank()) {
            if (request.paperId() != null && !request.paperId().isBlank()) {
                String rawId = request.paperId().trim();
                if (rawId.startsWith("http://") || rawId.startsWith("https://")) {
                    pdfLink = rawId;
                } else {
                    pdfLink = arxivPaperPdfBaseUrl + "/" + rawId + ".pdf";
                }
            }
        }

        // 3. Download the actual PDF bytes from the URL
        byte[] pdfBytes = null;
        if (pdfLink != null && !pdfLink.isBlank()) {
            pdfBytes = fetchPdfBytes(pdfLink);
        }

        // 4. Require valid PDF bytes from source; throw exception if missing or invalid
        if (pdfBytes == null || pdfBytes.length == 0 || !isValidPdfBytes(pdfBytes)) {

            throw new IllegalArgumentException("We can't find PDF from source");
        }

        // 5. Wrap PDF bytes as ByteArrayMultipartFile and execute unified paper processing pipeline
        try {
            String safeFileName = paperTitle.replaceAll("[^a-zA-Z0-9._-]", "_") + ".pdf";
            MultipartFile multipartFile = new ByteArrayMultipartFile(
                    pdfBytes, "pdfFile", safeFileName, "application/pdf");

            String[] authorArray = request.authors() != null && !request.authors().isBlank()
                    ? request.authors().split(",")
                    : new String[] { "Unknown Author" };

            String[] keywordArray = request.categories() != null && !request.categories().isBlank()
                    ? request.categories().split("[\\s,]+")
                    : new String[] { "Research" };

            Integer year = request.publicationYear() != null ? request.publicationYear()
                    : Instant.now().atZone(java.time.ZoneId.systemDefault()).getYear();

            return saveAndProcessPaper(owner, paperTitle, request.abstractText(),
                    year, authorArray, keywordArray, multipartFile);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not store the imported PDF", e);
        }
    }

    private byte[] fetchPdfBytes(String url) {
        try {
            var origin = URI.create(arxivPaperPdfBaseUrl);
            var supplied = URI.create(url.strip());
            String host = supplied.getHost();
            if (!"https".equalsIgnoreCase(supplied.getScheme()) || supplied.getUserInfo() != null
                    || host == null || (supplied.getPort() != -1 && supplied.getPort() != 443)) {
                return null;
            }
            boolean arxiv = host.equalsIgnoreCase("arxiv.org") || host.equalsIgnoreCase("export.arxiv.org");
            boolean configuredHost = host.equalsIgnoreCase(origin.getHost());
            if (!arxiv && !configuredHost) {
                return null;
            }
            String path = supplied.getRawPath();
            String prefix = arxiv ? (path.startsWith("/abs/") ? "/abs/" : "/pdf/")
                    : origin.getRawPath().replaceFirst("/+$", "") + "/";
            if (!path.startsWith(prefix)) {
                return null;
            }
            String id = path.substring(prefix.length()).replaceFirst("\\.pdf$", "");
            if (!id.matches("(?:[a-z][a-z0-9.-]*/)?\\d{4}(?:\\.\\d{4,5}|\\d{3})(?:v\\d+)?")) {
                return null;
            }

            // Canonicalize URLs and do not follow redirects to an unverified destination.
            String base = arxiv ? "https://arxiv.org/pdf" : arxivPaperPdfBaseUrl.replaceFirst("/+$", "");
            var request = HttpRequest.newBuilder(URI.create(base + "/" + id))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "application/pdf")
                    .GET()
                    .build();
            var response = pdfDownloads.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) {
                    return null;
                }
                byte[] bytes = body.readNBytes(MAX_PDF_BYTES + 1);
                return bytes.length <= MAX_PDF_BYTES && isValidPdfBytes(bytes) ? bytes : null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private boolean isValidPdfBytes(byte[] bytes) {
        if (bytes == null || bytes.length < 100) return false;
        return bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-';
    }

    @Transactional(readOnly = true)
    public List<ResearchPaperResponse> listPapers(User owner) {
        validateOwner(owner);
        return researchPaperRepository.findByOwnerOrderByCreatedAtDesc(owner).stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public ResearchPaperResponse getPaper(PaperLookupRequest request, User owner) {
        validateOwner(owner);
        return toResponse(loadOwnedPaper(request, owner));
    }

    @Transactional
    public void deletePaper(PaperLookupRequest request, User owner) {
        ResearchPaper paper = lockOwnedPaper(request.paperId(), owner);
        String key = paper.getPdfUrl();
        researchPaperRepository.delete(paper); // Database foreign keys cascade to derived data.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteStoredPdf(key);
            }
        });
    }

    @Transactional(readOnly = true)
    public InputStream downloadPaperPdf(PaperLookupRequest request, User owner) {
        ResearchPaper paper = loadOwnedPaper(request, owner);
        if (paper.getPdfUrl() == null || paper.getPdfUrl().isBlank()) {
            throw new IllegalArgumentException("Paper does not have a PDF attached");
        }

        return openOwnedPdf(paper);
    }

    private InputStream openOwnedPdf(ResearchPaper paper) {
        String key = paper.getPdfUrl().trim();
        if (researchPaperRepository.existsByPdfUrlAndOwnerNot(paper.getPdfUrl(), paper.getOwner())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This legacy PDF has an ambiguous storage key. Upload the original PDF again to restore full-text access.");
        }
        if (key.startsWith("http://") || key.startsWith("https://")) {
            return downloadExternalPdf(key);
        }
        return fileStorageService.download(key);
    }

    private InputStream downloadExternalPdf(String url) {
        byte[] bytes = fetchPdfBytes(url);
        if (bytes != null && bytes.length > 0) {
            return new ByteArrayInputStream(bytes);
        }
        throw new IllegalArgumentException("Could not fetch the stored PDF");
    }

    @Transactional(rollbackFor = IOException.class)
    public ResearchPaperResponse updatePaper(PaperLookupRequest lookupRequest, UpdatePaperRequest request,
            MultipartFile pdfFile, User owner) throws IOException {
        validateOwner(owner);
        ResearchPaper paper = lockOwnedPaper(lookupRequest.paperId(), owner);
        String originalTitle = paper.getTitle();
        String originalAbstract = paper.getAbstractText();

        if (request.title() != null && !request.title().isBlank()) {
            paper.setTitle(request.title().trim());
        }

        if (request.abstractText() != null) {
            paper.setAbstractText(request.abstractText().trim());
        }

        if (request.publicationYear() != null) {
            paper.setPublicationYear(request.publicationYear());
        }

        if (request.authors() != null) {
            paper.setAuthors(resolveAuthors(request.authors()));
        }

        if (request.keywords() != null) {
            paper.setKeywords(resolveKeywords(request.keywords()));
        }

        boolean replacingPdf = pdfFile != null && !pdfFile.isEmpty();
        boolean metadataChanged = !java.util.Objects.equals(originalTitle, paper.getTitle())
                || !java.util.Objects.equals(originalAbstract, paper.getAbstractText());
        paper.setUpdatedAt(Instant.now());
        if (replacingPdf || metadataChanged) {
            paper.setEmbedding(documentEmbedding(paper));
        }
        if (replacingPdf) {
            var chunks = paperChunkService.preparePaperChunks(pdfFile, paper);
            storeNewPdf(paper, pdfFile);
            return replaceIndex(paper, chunks, true);
        }
        if (metadataChanged && paper.getRagIndexVersion() == RAG_INDEX_VERSION) {
            var summary = paperSummaryService.savePaperSummary(paperChunkService.getChunksByPaperId(paper.getId()), paper);
            return toResponse(paper, summary.getStatus());
        }
        return toResponse(paper);
    }



    @Transactional(readOnly = true)
    public List<ResearchPaperResponse> searchPapers(User owner, PaperSearchRequest request) {
        validateOwner(owner);

        List<ResearchPaper> ownedPapers = researchPaperRepository.findByOwnerOrderByCreatedAtDesc(owner);
        String query = request == null ? null : request.query();
        if (query == null || query.isBlank()) {
            return ownedPapers.stream().map(this::toResponse).toList();
        }

        String normalizedQuery = query.trim().toLowerCase(Locale.ROOT);
        List<ResearchPaperResponse> matches = new ArrayList<>();

        for (ResearchPaper paper : ownedPapers) {
            if (matchesQuery(paper, normalizedQuery)) {
                matches.add(toResponse(paper));
            }
        }

        return matches;
    }

    ResearchPaperResponse toResponse(ResearchPaper paper) {
        return toResponse(paper, null);
    }

    private ResearchPaperResponse toResponse(ResearchPaper paper, String summaryStatus) {
        return new ResearchPaperResponse(
                paper.getId(),
                paper.getTitle(),
                paper.getAbstractText(),
                paper.getAuthors().stream().map(Author::getName).sorted().toList(),
                paper.getKeywords().stream().map(Keyword::getKeyword).sorted().toList(),
                paper.getPublicationYear(),
                paper.getPdfUrl(),
                paper.getCreatedAt(),
                paper.getUpdatedAt(),
                paper.getFullTextAvailable(),
                paper.getRagIndexVersion() != RAG_INDEX_VERSION,
                summaryStatus);
    }

    /** The paper with this id, if it belongs to {@code owner}; otherwise not found. */
    public ResearchPaper findOwnedPaper(UUID paperId, User owner) {
        validateOwner(owner);
        return loadOwnedPaper(new PaperLookupRequest(paperId), owner);
    }

    private ResearchPaper lockOwnedPaper(UUID id, User owner) {
        validateOwner(owner);
        return researchPaperRepository.lockOwnedPaper(id, owner)
                .orElseThrow(() -> new ResearchPaperNotFoundException(id));
    }

    private ResearchPaper loadOwnedPaper(PaperLookupRequest request, User owner) {
        if (request == null || request.paperId() == null) {
            throw new IllegalArgumentException("Paper id cannot be null");
        }

        return researchPaperRepository.findByIdAndOwner(request.paperId(), owner)
                .orElseThrow(() -> new ResearchPaperNotFoundException(request.paperId()));
    }

    private void validateOwner(User owner) {
        if (owner == null) {
            throw new IllegalArgumentException("Owner cannot be null");
        }
    }

    private void validateRequest(NewPaperRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Paper request cannot be null");
        }

        if (request.title() == null || request.title().isBlank()) {
            throw new IllegalArgumentException("title cannot be null or empty");
        }

        if (request.authors() == null || request.authors().length == 0) {
            throw new IllegalArgumentException("At least one author is required");
        }
    }

    private Set<Author> resolveAuthors(String[] authorNames) {
        Set<Author> authors = new HashSet<>();

        for (String rawAuthorName : authorNames) {
            if (rawAuthorName == null || rawAuthorName.isBlank()) {
                continue;
            }

            String authorName = rawAuthorName.trim();
            Author author = authorRepository.findByNameIgnoreCase(authorName)
                    .orElseGet(() -> {
                        Author newAuthor = new Author();
                        newAuthor.setName(authorName);
                        return authorRepository.save(newAuthor);
                    });
            authors.add(author);
        }

        if (authors.isEmpty()) {
            throw new IllegalArgumentException("At least one valid author is required");
        }

        return authors;
    }

    private Set<Keyword> resolveKeywords(String[] keywordNames) {
        Set<Keyword> keywords = new HashSet<>();

        if (keywordNames == null) {
            return keywords;
        }

        for (String rawKeywordName : keywordNames) {
            if (rawKeywordName == null || rawKeywordName.isBlank()) {
                continue;
            }

            String keywordName = rawKeywordName.trim();
            Keyword keyword = keywordRepository.findByKeywordIgnoreCase(keywordName)
                    .orElseGet(() -> {
                        Keyword newKeyword = new Keyword();
                        newKeyword.setKeyword(keywordName);
                        return keywordRepository.save(newKeyword);
                    });
            keywords.add(keyword);
        }

        return keywords;
    }

    private boolean matchesQuery(ResearchPaper paper, String normalizedQuery) {
        if (containsIgnoreCase(paper.getTitle(), normalizedQuery)
                || containsIgnoreCase(paper.getAbstractText(), normalizedQuery)
                || containsIgnoreCase(String.valueOf(paper.getPublicationYear()), normalizedQuery)) {
            return true;
        }

        for (Author author : paper.getAuthors()) {
            if (containsIgnoreCase(author.getName(), normalizedQuery)) {
                return true;
            }
        }

        for (Keyword keyword : paper.getKeywords()) {
            if (containsIgnoreCase(keyword.getKeyword(), normalizedQuery)) {
                return true;
            }
        }

        return false;
    }

    private boolean containsIgnoreCase(String value, String normalizedQuery) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(normalizedQuery);
    }

    @Transactional(readOnly = true)
    public List<ResearchPaperResponse> semanticSearch(String query, User owner, double threshold) {
        float[] embedding = embeddingServiceClient.getQueryEmbedding(query);
        List<ResearchPaper> papers = researchPaperRepository.semanticSearch(new PGvector(embedding).toString(), 10, owner.getId(), threshold);

        List<ResearchPaperResponse> matches = new ArrayList<>();

        for (ResearchPaper paper : papers) {
            matches.add(toResponse(paper));
        }

        return matches;
    }

}
