package io.floci.aws.services.cloudfront;

import io.floci.aws.services.appsync.graphql.js.NodeAppSyncJsRuntime;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Runs the LIVE stage of a behavior's viewer-request CloudFront function, with the key-value
 * stores it is associated with, in the Node sidecar AppSync's JavaScript resolvers run in.
 */
@ApplicationScoped
public class CloudFrontFunctionRunner {

    /** What the function returned: the request to carry on with, or a response, and any origin it chose. */
    public record Result(Map<String, Object> value, String originId) {

        public boolean isResponse() {
            return value.containsKey("statusCode");
        }
    }

    @Inject CloudFrontService service;
    @Inject CloudFrontKeyValueStoreService keyValueStores;
    @Inject NodeAppSyncJsRuntime runtime;
    @Inject ObjectMapper objectMapper;

    /** The viewer-request function's result, or null when the behavior serving the path has none. */
    @SuppressWarnings("unchecked")
    public Result viewerRequest(Distribution distribution, String normalizedPath, String uri, String method,
                                String host, HttpServerRequest viewer) {
        String arn = CloudFrontRequestRouter.matchFunctionArn(distribution.getConfig(), normalizedPath, "viewer-request");
        if (arn == null) {
            return null;
        }
        CloudFrontFunction function = service.describeFunction(arn.substring(arn.lastIndexOf('/') + 1), "LIVE");
        Map<String, Object> stores = new LinkedHashMap<>();
        for (String store : function.getKeyValueStoreArns()) {
            keyValueStores.findByArn(store).ifPresent(kvs -> stores.put(store, kvs.getItems()));
        }
        Map<String, Object> event = Map.of(
                "version", "1.0",
                "context", Map.of("distributionDomainName", distribution.getDomainName(),
                        "distributionId", distribution.getId(), "eventType", "viewer-request"),
                "viewer", Map.of("ip", viewer.remoteAddress() == null ? "127.0.0.1" : viewer.remoteAddress().hostAddress()),
                "request", request(uri, method, host, viewer));
        JsonNode answer = runtime.evaluateCloudFrontFunction(
                Map.of("code", code(function), "event", event, "stores", stores));
        if (!answer.path("ok").asBoolean(false)) {
            throw new IllegalStateException("CloudFront function " + function.getName() + " failed: "
                    + answer.path("error").path("message").asString(""));
        }
        JsonNode originId = answer.path("originId");
        return new Result(objectMapper.convertValue(answer.get("result"), Map.class),
                originId.isString() ? originId.asString() : null);
    }

    private static Map<String, Object> request(String uri, String method, String host, HttpServerRequest viewer) {
        Map<String, Object> headers = new LinkedHashMap<>();
        viewer.headers().forEach(header -> headers.put(header.getKey().toLowerCase(Locale.ROOT), value(header.getValue())));
        headers.put("host", value(host));
        Map<String, Object> cookies = new LinkedHashMap<>();
        viewer.cookies().forEach(cookie -> cookies.put(cookie.getName(), value(cookie.getValue())));
        Map<String, Object> querystring = new LinkedHashMap<>();
        viewer.params().names().forEach(name -> {
            List<String> values = viewer.params().getAll(name);
            Map<String, Object> field = new LinkedHashMap<>(value(values.getLast()));
            if (values.size() > 1) {
                field.put("multiValue", values.stream().map(CloudFrontFunctionRunner::value).toList());
            }
            querystring.put(name, field);
        });
        return Map.of("method", method, "uri", uri, "headers", headers, "cookies", cookies, "querystring", querystring);
    }

    private static Map<String, Object> value(String value) {
        return Map.of("value", value);
    }

    /** The function's source. Records from older Floci versions may hold it unencoded. */
    private static String code(CloudFrontFunction function) {
        String code = function.getFunctionCode() == null ? "" : function.getFunctionCode().trim();
        try {
            return new String(Base64.getDecoder().decode(code), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return code;
        }
    }
}
