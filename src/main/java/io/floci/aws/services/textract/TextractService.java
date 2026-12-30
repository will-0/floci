package io.floci.aws.services.textract;
import io.floci.aws.core.common.AiMockConfigLoader;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsGeometry;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.textract.TextractDocumentReader.Word;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
/**
 * Response builder for Amazon Textract. Stateless for sync operations.
 * Async operations (Start* and Get*) use an in-memory job store.
 * By default no real OCR is performed: every call returns a fixed stub Block list
 * matching the AWS Textract wire format. With {@code floci.services.textract.ocr.enabled}
 * the document is read by {@link TextractDocumentReader}, and its words, lines and pages
 * are returned as Textract's blocks; an async job reads in the background.
 * <p>
 * Callers can override the sync-action default per exact "Bucket/Name" S3Object
 * key via {@link AiMockConfigLoader} — see {@code docs/services/textract.md}
 * "Mock Responses". A Bytes-backed Document has no such key, so mock lookup is
 * simply skipped for it. The async Start and Get action pairs do not support
 * mocking (the mock key would need to be persisted alongside the job id) — out
 * of scope.
 *
 * @see <a href="https://docs.aws.amazon.com/textract/latest/dg/API_Operations.html">Textract API Reference</a>
 */
@ApplicationScoped
public class TextractService implements Resettable {
    static final String MODEL_VERSION = "1.0";
    private static final Logger LOG = Logger.getLogger(TextractService.class);
    private static final String SERVICE_KEY = "textract";
    /** Textract's limits: 10 MB for a sync call's document, 500 MB for an async job's, 1,000 blocks a Get. */
    static final long SYNC_MAX_BYTES = 10L * 1024 * 1024;
    static final long ASYNC_MAX_BYTES = 500L * 1024 * 1024;
    static final int MAX_RESULTS = 1000;
    /** AWS retains asynchronous results for about 7 days; an expired job reads as an invalid job. */
    static final Duration RESULT_RETENTION = Duration.ofDays(7);
    /** Hard cap so a producer that never reads its results cannot grow the store without bound. */
    static final int MAX_RETAINED_JOBS = 10_000;
    private final ObjectMapper objectMapper;
    private final AiMockConfigLoader mockConfigLoader;
    private final Clock clock;
    private final TextractDocumentReader reader;
    private final S3Service s3;
    private final ExecutorService reads = Executors.newFixedThreadPool(2,
            Thread.ofVirtual().name("textract-read").factory());
    /** ClientRequestToken to the job it started, so a retried Start returns the same job. */
    private final ConcurrentHashMap<String, String> jobsByToken = new ConcurrentHashMap<>();
    /** In-memory async job store: jobId to the job's type, creation time, and stable result. */
    private final ConcurrentHashMap<String, AsyncJob> asyncJobs = new ConcurrentHashMap<>();
    @Inject
    public TextractService(ObjectMapper objectMapper, AiMockConfigLoader mockConfigLoader,
                           TextractDocumentReader reader, S3Service s3) {
        this(objectMapper, mockConfigLoader, Clock.systemUTC(), reader, s3);
    }
    TextractService(ObjectMapper objectMapper, AiMockConfigLoader mockConfigLoader, Clock clock) {
        this(objectMapper, mockConfigLoader, clock, null, null);
    }
    TextractService(ObjectMapper objectMapper, AiMockConfigLoader mockConfigLoader, Clock clock,
                    TextractDocumentReader reader, S3Service s3) {
        this.objectMapper = objectMapper;
        this.mockConfigLoader = mockConfigLoader;
        this.clock = clock;
        this.reader = reader;
        this.s3 = s3;
    }
    public void clear() {
        asyncJobs.clear();
        jobsByToken.clear();
    }
    @PreDestroy
    void shutdown() {
        reads.shutdownNow();
    }
    /** A completed async job, retained until {@link #RESULT_RETENTION} elapses. */
    record AsyncJob(String jobType, Instant createdAt, ObjectNode result) {}
    /**
     * DetectDocumentText — returns a stub PAGE + LINE + WORD block hierarchy.
     * Response shape: https://docs.aws.amazon.com/textract/latest/dg/API_DetectDocumentText.html
     */
    public Response detectDocumentText(String mockKey, JsonNode document) {
        Optional<JsonNode> mock = mockConfigLoader.lookup(SERVICE_KEY, mockKey, "DetectDocumentText");
        if (mock.isPresent()) {
            return Response.ok(mock.get()).build();
        }
        ObjectNode root = readSync(document);
        root.put("DetectDocumentTextModelVersion", MODEL_VERSION);
        return Response.ok(root).build();
    }
    /**
     * AnalyzeDocument — returns the same stub blocks; FeatureTypes are accepted but ignored.
     * Response shape: https://docs.aws.amazon.com/textract/latest/dg/API_AnalyzeDocument.html
     */
    public Response analyzeDocument(String mockKey, JsonNode document) {
        Optional<JsonNode> mock = mockConfigLoader.lookup(SERVICE_KEY, mockKey, "AnalyzeDocument");
        if (mock.isPresent()) {
            return Response.ok(mock.get()).build();
        }
        ObjectNode root = readSync(document);
        root.put("AnalyzeDocumentModelVersion", MODEL_VERSION);
        return Response.ok(root).build();
    }
    /**
     * StartDocumentTextDetection — enqueues a fake async job and immediately marks it SUCCEEDED.
     * Response shape: https://docs.aws.amazon.com/textract/latest/dg/API_StartDocumentTextDetection.html
     */
    public Response startDocumentTextDetection(JsonNode request) {
        return startJob(request, "TEXT_DETECTION", "DetectDocumentTextModelVersion");
    }
    /**
     * GetDocumentTextDetection — returns the job's stable SUCCEEDED result until it expires.
     * Response shape: https://docs.aws.amazon.com/textract/latest/dg/API_GetDocumentTextDetection.html
     */
    public Response getDocumentTextDetection(String jobId, Integer maxResults, String nextToken) {
        return Response.ok(page(requireJobResult(jobId, "TEXT_DETECTION"), maxResults, nextToken)).build();
    }
    /**
     * StartDocumentAnalysis — enqueues a fake async job and immediately marks it SUCCEEDED.
     * Response shape: https://docs.aws.amazon.com/textract/latest/dg/API_StartDocumentAnalysis.html
     */
    public Response startDocumentAnalysis(JsonNode request) {
        return startJob(request, "DOCUMENT_ANALYSIS", "AnalyzeDocumentModelVersion");
    }
    /**
     * GetDocumentAnalysis — returns the job's stable SUCCEEDED result until it expires.
     * Response shape: https://docs.aws.amazon.com/textract/latest/dg/API_GetDocumentAnalysis.html
     */
    public Response getDocumentAnalysis(String jobId, Integer maxResults, String nextToken) {
        return Response.ok(page(requireJobResult(jobId, "DOCUMENT_ANALYSIS"), maxResults, nextToken)).build();
    }

    /** A sync call reads one page, as AWS does; a longer PDF is an unsupported document. */
    private ObjectNode readSync(JsonNode document) {
        ObjectNode root = objectMapper.createObjectNode();
        if (!ocr()) {
            root.set("DocumentMetadata", buildDocumentMetadata(1));
            root.set("Blocks", buildStubBlocks());
            return root;
        }
        byte[] bytes = documentBytes(document, SYNC_MAX_BYTES);
        List<Word> words = reader.read(bytes);
        if (words.stream().anyMatch(word -> word.page() > 1)) {
            throw TextractDocumentReader.unsupported();
        }
        root.set("DocumentMetadata", buildDocumentMetadata(1));
        root.set("Blocks", blocksOf(words, 1));
        return root;
    }

    private Response startJob(JsonNode request, String jobType, String versionField) {
        String token = request == null ? null : request.path("ClientRequestToken").stringValue(null);
        String existing = token == null ? null : jobsByToken.get(jobType + "/" + token);
        if (existing != null && asyncJobs.containsKey(existing)) {
            return Response.ok(objectMapper.createObjectNode().put("JobId", existing)).build();
        }
        String jobId = UUID.randomUUID().toString();
        ObjectNode result = objectMapper.createObjectNode();
        result.put(versionField, MODEL_VERSION);
        if (ocr()) {
            byte[] bytes = documentBytes(request == null ? null : request.get("DocumentLocation"), ASYNC_MAX_BYTES);
            storeJob(jobId, jobType, objectMapper.createObjectNode().put("JobStatus", "IN_PROGRESS"));
            reads.submit(() -> finishJob(jobId, jobType, result, bytes));
        } else {
            result.put("JobStatus", "SUCCEEDED");
            result.set("DocumentMetadata", buildDocumentMetadata(1));
            result.set("Blocks", buildStubBlocks());
            storeJob(jobId, jobType, result);
        }
        if (token != null) {
            jobsByToken.put(jobType + "/" + token, jobId);
        }
        return Response.ok(objectMapper.createObjectNode().put("JobId", jobId)).build();
    }

    private void finishJob(String jobId, String jobType, ObjectNode result, byte[] bytes) {
        try {
            List<Word> words = reader.read(bytes);
            int pages = words.stream().mapToInt(Word::page).max().orElse(1);
            result.put("JobStatus", "SUCCEEDED");
            result.set("DocumentMetadata", buildDocumentMetadata(pages));
            result.set("Blocks", blocksOf(words, pages));
        } catch (AwsException failure) {
            result.put("JobStatus", "FAILED");
            result.put("StatusMessage", failure.getMessage());
        } catch (RuntimeException failure) {
            LOG.warnv("Textract job {0} failed: {1}", jobId, failure.getMessage());
            result.put("JobStatus", "FAILED");
            result.put("StatusMessage", "Internal server error");
        }
        asyncJobs.computeIfPresent(jobId, (id, job) -> new AsyncJob(jobType, job.createdAt(), result));
    }

    /** One page of a job's blocks, as Get* returns it: up to MaxResults blocks, then a NextToken. */
    private ObjectNode page(ObjectNode result, Integer maxResults, String nextToken) {
        JsonNode blocks = result.get("Blocks");
        if (blocks == null) {
            return result;
        }
        int limit = maxResults == null || maxResults < 1 ? MAX_RESULTS : Math.min(maxResults, MAX_RESULTS);
        int from;
        try {
            from = nextToken == null ? 0 : Integer.parseInt(nextToken);
        } catch (NumberFormatException invalid) {
            throw new AwsException("InvalidParameterException", "Invalid NextToken.", 400);
        }
        if (from == 0 && blocks.size() <= limit) {
            return result;
        }
        ObjectNode page = result.deepCopy();
        ArrayNode slice = page.putArray("Blocks");
        for (int i = from; i < Math.min(blocks.size(), from + limit); i++) {
            slice.add(blocks.get(i));
        }
        if (from + limit < blocks.size()) {
            page.put("NextToken", Integer.toString(from + limit));
        }
        return page;
    }

    private boolean ocr() {
        return reader != null && reader.enabled();
    }

    /** A Document's Bytes, or the S3 object a Document or DocumentLocation names. */
    private byte[] documentBytes(JsonNode document, long maxBytes) {
        JsonNode bytes = document == null ? null : document.get("Bytes");
        if (bytes != null && bytes.isString()) {
            byte[] decoded = Base64.getDecoder().decode(bytes.stringValue());
            if (decoded.length > maxBytes) {
                throw tooLarge();
            }
            return decoded;
        }
        JsonNode s3Object = document == null ? null : document.get("S3Object");
        if (s3Object == null || !s3Object.isObject()) {
            throw new AwsException("InvalidParameterException",
                    "Request has invalid parameters: a document needs Bytes or an S3Object.", 400);
        }
        String bucket = s3Object.path("Bucket").stringValue(null);
        String name = s3Object.path("Name").stringValue(null);
        String version = s3Object.path("Version").stringValue(null);
        try {
            if (s3.getObject(bucket, name, version).getSize() > maxBytes) {
                throw tooLarge();
            }
            try (InputStream stream = s3.openObjectStream(bucket, name, version)) {
                return stream.readAllBytes();
            }
        } catch (AwsException | IOException missing) {
            if (missing instanceof AwsException aws && "DocumentTooLargeException".equals(aws.getErrorCode())) {
                throw aws;
            }
            throw new AwsException("InvalidS3ObjectException",
                    "Unable to get object metadata from S3. Check object key, region and/or access permissions.", 400);
        }
    }

    private static AwsException tooLarge() {
        return new AwsException("DocumentTooLargeException",
                "S3 object size is more than the maximum limit", 400);
    }

    /** Each page's PAGE block, then its LINE blocks, then its WORD blocks, as Textract orders them. */
    private ArrayNode blocksOf(List<Word> words, int pages) {
        Map<Integer, Map<String, List<Word>>> lines = new LinkedHashMap<>();
        for (int page = 1; page <= pages; page++) {
            lines.put(page, new LinkedHashMap<>());
        }
        for (Word word : words) {
            lines.computeIfAbsent(word.page(), page -> new LinkedHashMap<>())
                    .computeIfAbsent(word.line(), line -> new ArrayList<>()).add(word);
        }
        ArrayNode blocks = objectMapper.createArrayNode();
        lines.forEach((page, pageLines) -> {
            ObjectNode pageBlock = block("PAGE", page, 99.9, null, 0, 0, 1, 1);
            ArrayNode lineIds = objectMapper.createArrayNode();
            List<ObjectNode> lineBlocks = new ArrayList<>();
            List<ObjectNode> wordBlocks = new ArrayList<>();
            for (List<Word> line : pageLines.values()) {
                ArrayNode wordIds = objectMapper.createArrayNode();
                double left = 1;
                double top = 1;
                double right = 0;
                double bottom = 0;
                double confidence = 0;
                for (Word word : line) {
                    ObjectNode wordBlock = block("WORD", page, word.confidence(), word.text(),
                            word.left(), word.top(), word.width(), word.height());
                    wordBlock.put("TextType", "PRINTED");
                    wordBlocks.add(wordBlock);
                    wordIds.add(wordBlock.get("Id"));
                    left = Math.min(left, word.left());
                    top = Math.min(top, word.top());
                    right = Math.max(right, word.left() + word.width());
                    bottom = Math.max(bottom, word.top() + word.height());
                    confidence += word.confidence();
                }
                ObjectNode lineBlock = block("LINE", page, confidence / line.size(),
                        String.join(" ", line.stream().map(Word::text).toList()),
                        left, top, right - left, bottom - top);
                lineBlock.set("Relationships", childOf(wordIds));
                lineBlocks.add(lineBlock);
                lineIds.add(lineBlock.get("Id"));
            }
            if (!lineIds.isEmpty()) {
                pageBlock.set("Relationships", childOf(lineIds));
            }
            blocks.add(pageBlock);
            lineBlocks.forEach(blocks::add);
            wordBlocks.forEach(blocks::add);
        });
        return blocks;
    }

    private ObjectNode block(String type, int page, double confidence, String text,
                             double left, double top, double width, double height) {
        ObjectNode block = objectMapper.createObjectNode();
        block.put("BlockType", type);
        block.put("Id", UUID.randomUUID().toString());
        block.put("Confidence", Math.round(confidence * 1000) / 1000.0);
        if (text != null) {
            block.put("Text", text);
        }
        block.set("Geometry", AwsGeometry.buildGeometry(left, top, width, height));
        block.put("Page", page);
        return block;
    }

    private ArrayNode childOf(ArrayNode ids) {
        ArrayNode relationships = objectMapper.createArrayNode();
        ObjectNode relationship = relationships.addObject();
        relationship.put("Type", "CHILD");
        relationship.set("Ids", ids);
        return relationships;
    }
    private void storeJob(String jobId, String jobType, ObjectNode result) {
        sweepExpired();
        asyncJobs.put(jobId, new AsyncJob(jobType, clock.instant(), result));
        enforceCapacity();
    }
    // Private helpers
    private ObjectNode requireJobResult(String jobId, String expectedType) {
        if (jobId == null || jobId.isBlank()) {
            throw new AwsException("ValidationException", "JobId is required.", 400);
        }
        AsyncJob job = asyncJobs.get(jobId);
        if (job == null) {
            throw invalidJobId();
        }
        if (job.createdAt().isBefore(clock.instant().minus(RESULT_RETENTION))) {
            asyncJobs.remove(jobId);
            throw invalidJobId();
        }
        if (!expectedType.equals(job.jobType())) {
            throw new AwsException("InvalidJobIdException",
                    "Job was not started by the correct operation.", 400);
        }
        return job.result();
    }
    private static AwsException invalidJobId() {
        return new AwsException("InvalidJobIdException",
                "An invalid job identifier was passed to an Amazon Textract operation.", 400);
    }
    private void sweepExpired() {
        Instant cutoff = clock.instant().minus(RESULT_RETENTION);
        asyncJobs.entrySet().removeIf(entry -> entry.getValue().createdAt().isBefore(cutoff));
    }
    private void enforceCapacity() {
        int excess = asyncJobs.size() - MAX_RETAINED_JOBS;
        if (excess <= 0) {
            return;
        }
        List<Map.Entry<String, AsyncJob>> oldest = asyncJobs.entrySet().stream()
                .sorted(Map.Entry.comparingByValue(Comparator.comparing(AsyncJob::createdAt)))
                .limit(excess)
                .toList();
        oldest.forEach(entry -> asyncJobs.remove(entry.getKey(), entry.getValue()));
    }
    private ObjectNode buildDocumentMetadata(int pages) {
        ObjectNode meta = objectMapper.createObjectNode();
        meta.put("Pages", pages);
        return meta;
    }
    /**
     * Builds a minimal AWS-shaped Block hierarchy: PAGE to LINE to WORD.
     * Each Block follows https://docs.aws.amazon.com/textract/latest/dg/API_Block.html
     */
    private ArrayNode buildStubBlocks() {
        ArrayNode blocks = objectMapper.createArrayNode();
        String wordId = UUID.randomUUID().toString();
        String lineId = UUID.randomUUID().toString();
        String pageId = UUID.randomUUID().toString();
        // WORD block
        ObjectNode word = objectMapper.createObjectNode();
        word.put("BlockType", "WORD");
        word.put("Id", wordId);
        word.put("Confidence", 99.9);
        word.put("Text", "Floci");
        word.set("Geometry", AwsGeometry.buildGeometry(0.1, 0.1, 0.15, 0.05));
        word.put("Page", 1);
        blocks.add(word);
        // LINE block (child: WORD)
        ObjectNode line = objectMapper.createObjectNode();
        line.put("BlockType", "LINE");
        line.put("Id", lineId);
        line.put("Confidence", 99.9);
        line.put("Text", "Floci");
        line.set("Geometry", AwsGeometry.buildGeometry(0.1, 0.1, 0.15, 0.05));
        line.set("Relationships", buildRelationships("CHILD", wordId));
        line.put("Page", 1);
        blocks.add(line);
        // PAGE block (child: LINE)
        ObjectNode page = objectMapper.createObjectNode();
        page.put("BlockType", "PAGE");
        page.put("Id", pageId);
        page.put("Confidence", 99.9);
        page.set("Geometry", AwsGeometry.buildGeometry(0.0, 0.0, 1.0, 1.0));
        page.set("Relationships", buildRelationships("CHILD", lineId));
        page.put("Page", 1);
        blocks.add(page);
        return blocks;
    }
    /**
     * Builds a single Relationship entry.
     * @see <a href="https://docs.aws.amazon.com/textract/latest/dg/API_Relationship.html">Relationship</a>
     */
    private ArrayNode buildRelationships(String type, String... childIds) {
        ArrayNode relationships = objectMapper.createArrayNode();
        ObjectNode rel = relationships.addObject();
        rel.put("Type", type);
        ArrayNode ids = rel.putArray("Ids");
        for (String id : childIds) {
            ids.add(id);
        }
        return relationships;
    }
}
