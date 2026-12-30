package io.floci.aws.services.textract;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
/**
 * JSON 1.1 handler for Amazon Textract API operations.
 * Dispatches X-Amz-Target: Textract.* actions to {@link TextractService}.
 *
 * @see <a href="https://docs.aws.amazon.com/textract/latest/dg/API_Operations.html">Textract API Reference</a>
 */
@ApplicationScoped
public class TextractJsonHandler {
    private static final Logger LOG = Logger.getLogger(TextractJsonHandler.class);
    private final TextractService textractService;
    @Inject
    public TextractJsonHandler(TextractService textractService) {
        this.textractService = textractService;
    }
    /**
     * Dispatches Textract actions received via the AwsJson11Controller.
     * Document.S3Object is also an optional mock-response lookup key (see
     * {@link TextractService}); a Bytes-based Document has no such key, so mock
     * lookup is simply skipped for it.
     */
    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("Textract action: {0}", action);
        return switch (action) {
            case "DetectDocumentText"         -> textractService.detectDocumentText(
                    extractS3Key(request, "Document"), document(request));
            case "AnalyzeDocument"            -> textractService.analyzeDocument(
                    extractS3Key(request, "Document"), document(request));
            case "StartDocumentTextDetection" -> textractService.startDocumentTextDetection(request);
            case "GetDocumentTextDetection"   -> textractService.getDocumentTextDetection(
                    getStringField(request, "JobId"), maxResults(request), getStringField(request, "NextToken"));
            case "StartDocumentAnalysis"      -> textractService.startDocumentAnalysis(request);
            case "GetDocumentAnalysis"        -> textractService.getDocumentAnalysis(
                    getStringField(request, "JobId"), maxResults(request), getStringField(request, "NextToken"));
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: Textract." + action))
                    .build();
        };
    }
    private static JsonNode document(JsonNode request) {
        return request == null ? null : request.get("Document");
    }

    private static Integer maxResults(JsonNode request) {
        JsonNode value = request == null ? null : request.get("MaxResults");
        return value != null && value.isNumber() ? value.intValue() : null;
    }

    private String getStringField(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && !value.isNull()) ? JsonNodes.asText(value) : null;
    }
    /**
     * Extracts an optional "Bucket/Name" mock-response lookup key from an S3Object-backed
     * document field. Returns null when the field is absent, not an object, or Bytes-backed
     * (no S3Object) — every caller treats a null key as "mock lookup does not apply".
     */
    private String extractS3Key(JsonNode request, String field) {
        if (request == null) {
            return null;
        }
        JsonNode s3Object = request.path(field).path("S3Object");
        if (!s3Object.isObject()) {
            return null;
        }
        JsonNode bucket = s3Object.get("Bucket");
        JsonNode name = s3Object.get("Name");
        if (bucket == null || !bucket.isString() || name == null || !name.isString()) {
            return null;
        }
        return JsonNodes.asText(bucket) + "/" + JsonNodes.asText(name);
    }
}
