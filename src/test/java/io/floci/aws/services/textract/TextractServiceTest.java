package io.floci.aws.services.textract;

import io.floci.aws.core.common.AiMockConfigLoader;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.textract.TextractDocumentReader.Word;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TextractServiceTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void repeatedGetReturnsTheSameStableResult() {
        TextractService service = serviceAt(START);
        String jobId = startJob(service, "TEXT_DETECTION");

        ObjectNode first = (ObjectNode) service.getDocumentTextDetection(jobId, null, null).getEntity();
        ObjectNode second = (ObjectNode) service.getDocumentTextDetection(jobId, null, null).getEntity();

        assertEquals(first, second);
        assertEquals("SUCCEEDED", second.get("JobStatus").asString());
    }

    @Test
    void getBeforeExpiryStillReturnsTheResult() {
        MutableClock clock = new MutableClock(START);
        TextractService service = new TextractService(JacksonConfig.jsonMapper(), mock(AiMockConfigLoader.class), clock);
        String jobId = startJob(service, "DOCUMENT_ANALYSIS");

        clock.advance(TextractService.RESULT_RETENTION.minusSeconds(1));

        assertEquals(200, service.getDocumentAnalysis(jobId, null, null).getStatus());
    }

    @Test
    void expiredJobReadsAsInvalid() {
        MutableClock clock = new MutableClock(START);
        TextractService service = new TextractService(JacksonConfig.jsonMapper(), mock(AiMockConfigLoader.class), clock);
        String jobId = startJob(service, "TEXT_DETECTION");

        clock.advance(TextractService.RESULT_RETENTION.plusSeconds(1));

        AwsException exception = assertThrows(AwsException.class,
                () -> service.getDocumentTextDetection(jobId, null, null));
        assertEquals("InvalidJobIdException", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G'};

    @Test
    void readerOutputBecomesWordsInReadingOrder() {
        List<Word> words = TextractDocumentReader.parse(
                "1\t1.1.1\t0.1\t0.2\t0.05\t0.01\t96.5\tDear\n1\t1.1.1\t0.16\t0.2\t0.04\t0.01\t-1\tDr\n\n");
        assertEquals(List.of(new Word(1, "1.1.1", 0.1, 0.2, 0.05, 0.01, 96.5, "Dear"),
                new Word(1, "1.1.1", 0.16, 0.2, 0.04, 0.01, 0, "Dr")), words);
    }

    @Test
    void onlyTextractsFormatsAreRead() {
        assertTrue(TextractDocumentReader.supported(PNG));
        assertTrue(TextractDocumentReader.supported("%PDF-1.7".getBytes()));
        assertFalse(TextractDocumentReader.supported("GIF89a".getBytes()));
    }

    @Test
    void detectedWordsBecomePageLineAndWordBlocks() {
        TextractDocumentReader reader = readerOf(List.of(
                new Word(1, "a", 0.1, 0.2, 0.05, 0.01, 90, "Dear"),
                new Word(1, "a", 0.16, 0.2, 0.04, 0.012, 100, "Dr"),
                new Word(1, "b", 0.1, 0.3, 0.2, 0.01, 99, "Smith")));
        ObjectNode response = (ObjectNode) ocrService(reader, null).detectDocumentText(null, bytesDocument()).getEntity();

        JsonNode blocks = response.get("Blocks");
        assertEquals(List.of("PAGE", "LINE", "LINE", "WORD", "WORD", "WORD"), types(blocks));
        assertEquals("Dear Dr", blocks.get(1).get("Text").asString());
        assertEquals(95.0, blocks.get(1).get("Confidence").asDouble());
        assertEquals(0.1, blocks.get(1).at("/Geometry/BoundingBox/Left").asDouble(), 1e-9);
        assertEquals(0.1, blocks.get(1).at("/Geometry/BoundingBox/Width").asDouble(), 1e-9);
        assertEquals(0.012, blocks.get(1).at("/Geometry/BoundingBox/Height").asDouble(), 1e-9);
        assertEquals(blocks.get(3).get("Id"), blocks.get(1).at("/Relationships/0/Ids/0"));
        assertEquals(blocks.get(1).get("Id"), blocks.get(0).at("/Relationships/0/Ids/0"));
        assertEquals("Smith", blocks.get(5).get("Text").asString());
    }

    @Test
    void aBlankPageHasNoWords() {
        ObjectNode response = (ObjectNode) ocrService(readerOf(List.of()), null)
                .detectDocumentText(null, bytesDocument()).getEntity();

        assertEquals(List.of("PAGE"), types(response.get("Blocks")));
        assertNull(response.get("Blocks").get(0).get("Relationships"));
    }

    @Test
    void aSyncCallRefusesAMultiPageDocument() {
        TextractDocumentReader reader = readerOf(List.of(new Word(2, "a", 0, 0, 0.1, 0.1, 99, "Two")));

        AwsException refused = assertThrows(AwsException.class,
                () -> ocrService(reader, null).detectDocumentText(null, bytesDocument()));
        assertEquals("UnsupportedDocumentException", refused.getErrorCode());
    }

    @Test
    void anAsyncJobReadsItsS3ObjectAndPagesItsBlocks() throws Exception {
        List<Word> words = new ArrayList<>();
        for (int i = 0; i < 1500; i++) {
            words.add(new Word(1 + i / 750, Integer.toString(i), 0, 0, 0.1, 0.1, 99, "w" + i));
        }
        S3Service s3 = mock(S3Service.class);
        S3Object object = mock(S3Object.class);
        when(object.getSize()).thenReturn(4L);
        when(s3.getObject("bucket", "letter.pdf", null)).thenReturn(object);
        when(s3.openObjectStream("bucket", "letter.pdf", null)).thenReturn(new ByteArrayInputStream(PNG));
        TextractService service = ocrService(readerOf(words), s3);
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.putObject("DocumentLocation").putObject("S3Object").put("Bucket", "bucket").put("Name", "letter.pdf");
        request.put("ClientRequestToken", "once");

        String jobId = ((ObjectNode) service.startDocumentTextDetection(request).getEntity()).get("JobId").asString();
        assertEquals(jobId, ((ObjectNode) service.startDocumentTextDetection(request).getEntity()).get("JobId").asString());
        ObjectNode first = (ObjectNode) service.getDocumentTextDetection(jobId, null, null).getEntity();
        for (int wait = 0; "IN_PROGRESS".equals(first.get("JobStatus").asString()) && wait < 100; wait++) {
            Thread.sleep(50);
            first = (ObjectNode) service.getDocumentTextDetection(jobId, null, null).getEntity();
        }

        assertEquals("SUCCEEDED", first.get("JobStatus").asString());
        assertEquals(2, first.at("/DocumentMetadata/Pages").asInt());
        assertEquals(1000, first.get("Blocks").size());
        int blocks = first.get("Blocks").size();
        for (ObjectNode page = first; page.get("NextToken") != null; blocks += page.get("Blocks").size()) {
            page = (ObjectNode) service.getDocumentTextDetection(jobId, null, page.get("NextToken").asString())
                    .getEntity();
        }
        assertEquals(2 + 1500 * 2, blocks);
    }

    private static TextractDocumentReader readerOf(List<Word> words) {
        TextractDocumentReader reader = mock(TextractDocumentReader.class);
        when(reader.enabled()).thenReturn(true);
        when(reader.read(any())).thenReturn(words);
        return reader;
    }

    private static TextractService ocrService(TextractDocumentReader reader, S3Service s3) {
        return new TextractService(JacksonConfig.jsonMapper(), mock(AiMockConfigLoader.class), Clock.systemUTC(),
                reader, s3);
    }

    private static JsonNode bytesDocument() {
        return JacksonConfig.jsonMapper().createObjectNode().put("Bytes", Base64.getEncoder().encodeToString(PNG));
    }

    private static List<String> types(JsonNode blocks) {
        List<String> types = new ArrayList<>();
        blocks.forEach(block -> types.add(block.get("BlockType").asString()));
        return types;
    }

    private static String startJob(TextractService service, String jobType) {
        ObjectNode response = jobType.equals("DOCUMENT_ANALYSIS")
                ? (ObjectNode) service.startDocumentAnalysis(null).getEntity()
                : (ObjectNode) service.startDocumentTextDetection(null).getEntity();
        return response.get("JobId").asString();
    }

    private static TextractService serviceAt(Instant instant) {
        return new TextractService(JacksonConfig.jsonMapper(), mock(AiMockConfigLoader.class), new MutableClock(instant));
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}