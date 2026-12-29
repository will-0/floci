package io.floci.aws.services.cloudfront;

import io.floci.aws.services.appsync.graphql.js.NodeAppSyncJsRuntime;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.KeyValueStore;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A default behavior's viewer-request function, answered by a stand-in for the Node sidecar. */
@QuarkusTest
class CloudFrontFunctionServingTest {

    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
    private static final String REGION = "us-east-1";

    @Inject CloudFrontService cloudFrontService;
    @Inject CloudFrontKeyValueStoreService keyValueStores;
    @Inject S3Service s3Service;
    @Inject ObjectMapper objectMapper;
    @InjectMock NodeAppSyncJsRuntime runtime;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Distribution distribution;
    private KeyValueStore store;

    @BeforeEach
    void createSite() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        store = keyValueStores.create("cf-fn-" + suffix, null);
        keyValueStores.putKey(store.getArn(), store.getDataEtag(), "release", "v2");
        cleanup.register(() -> keyValueStores.delete(store.getName(), keyValueStores.describe(store.getName()).getEtag()));
        CloudFrontFunction function = new CloudFrontFunction();
        function.setName("router-" + suffix);
        function.setRuntime("cloudfront-js-2.0");
        function.setFunctionCode(Base64.getEncoder().encodeToString(
                "async function handler(event) { return event.request; }".getBytes(StandardCharsets.UTF_8)));
        function.setKeyValueStoreArns(List.of(store.getArn()));
        CloudFrontFunction created = cloudFrontService.createFunction(function);
        cloudFrontService.publishFunction(created.getName(), created.getEtag());
        cleanup.register(() -> cloudFrontService.deleteFunction(created.getName(),
                cloudFrontService.describeFunction(created.getName(), "DEVELOPMENT").getEtag()));

        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(bucketOrigin("current", "cf-fn-current-" + suffix),
                bucketOrigin("legacy", "cf-fn-legacy-" + suffix)));
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("current");
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setAllowedMethods(List.of("GET", "HEAD"));
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setFunctionAssociations(List.of(Map.of(
                "EventType", "viewer-request", "FunctionARN", cloudFrontService.functionArn(created.getName()))));
        config.setDefaultCacheBehavior(behavior);
        Distribution request = new Distribution();
        request.setConfig(config);
        distribution = cloudFrontService.createDistribution(request, Map.of());
        cleanup.register(() -> cloudFrontService.removeDistribution(distribution.getId()));
    }

    @Test
    void theFunctionRewritesTheUriAndPicksTheOrigin() {
        answer(Map.of("ok", true, "result", Map.of("uri", "/v2/index.html"), "originId", "legacy"));

        given().header("Host", distribution.getDomainName()).cookie("stage", "beta")
                .when().get("/?lang=en")
                .then().statusCode(200).body(equalTo("legacy v2"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(runtime).evaluateCloudFrontFunction(body.capture());
        Map<String, Object> sent = objectMapper.convertValue(body.getValue(), Map.class);
        assertEquals(Map.of(store.getArn(), Map.of("release", "v2")), sent.get("stores"));
        Map<?, ?> viewerRequest = (Map<?, ?>) ((Map<?, ?>) sent.get("event")).get("request");
        assertEquals("/", viewerRequest.get("uri"));
        assertEquals(Map.of("value", "beta"), ((Map<?, ?>) viewerRequest.get("cookies")).get("stage"));
        assertEquals(Map.of("value", "en"), ((Map<?, ?>) viewerRequest.get("querystring")).get("lang"));
    }

    @Test
    void aGeneratedResponseNeverReachesTheOrigin() {
        answer(Map.of("ok", true, "result", Map.of("statusCode", 307,
                "headers", Map.of("location", Map.of("value", "/v2/")),
                "cookies", Map.of("stage", Map.of("value", "beta", "attributes", "Path=/")))));

        given().header("Host", distribution.getDomainName()).redirects().follow(false)
                .when().get("/")
                .then().statusCode(307).header("location", "/v2/").header("set-cookie", "stage=beta; Path=/");
    }

    @Test
    void aFailingFunctionIsAServiceUnavailable() {
        answer(Map.of("ok", false, "error", Map.of("message", "boom")));

        given().header("Host", distribution.getDomainName())
                .when().get("/")
                .then().statusCode(503);
    }

    private void answer(Map<String, Object> answer) {
        when(runtime.evaluateCloudFrontFunction(any())).thenReturn(objectMapper.valueToTree(answer));
    }

    private Origin bucketOrigin(String id, String bucket) {
        s3Service.createBucket(bucket, REGION);
        s3Service.putObject(bucket, "v2/index.html", (id + " v2").getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        cleanup.register(() -> {
            s3Service.deleteObject(bucket, "v2/index.html");
            s3Service.deleteBucket(bucket);
        });
        Origin origin = new Origin();
        origin.setId(id);
        origin.setDomainName(bucket + ".s3." + REGION + ".amazonaws.com");
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        return origin;
    }
}
