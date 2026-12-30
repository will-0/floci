package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pod requests sized for the nodes the cluster stands for. A node group's node is a share of the Docker host, so it
 * offers pods less than its instance type would, and a pod that asks for half an {@code r7i.xlarge} fits no node.
 * The pod admission webhook therefore scales each container's CPU and memory requests by the {@link Scale} the
 * cluster's nodes give, so pods schedule, one per node or several, as they would on EKS. Limits are left as they are.
 */
final class EksPodRequests {
    private static final long MIB = 1024L * 1024L;
    private static final Pattern QUANTITY = Pattern.compile("([+-]?[0-9.]+)(?:[eE]([+-]?[0-9]+)|([a-zA-Z]*))");
    private static final Map<String, BigDecimal> SUFFIXES = Map.ofEntries(
            Map.entry("", BigDecimal.ONE), Map.entry("n", new BigDecimal("1e-9")), Map.entry("u", new BigDecimal("1e-6")),
            Map.entry("m", new BigDecimal("1e-3")), Map.entry("k", new BigDecimal("1e3")), Map.entry("M", new BigDecimal("1e6")),
            Map.entry("G", new BigDecimal("1e9")), Map.entry("T", new BigDecimal("1e12")), Map.entry("P", new BigDecimal("1e15")),
            Map.entry("E", new BigDecimal("1e18")), Map.entry("Ki", BigDecimal.valueOf(1L << 10)),
            Map.entry("Mi", BigDecimal.valueOf(1L << 20)), Map.entry("Gi", BigDecimal.valueOf(1L << 30)),
            Map.entry("Ti", BigDecimal.valueOf(1L << 40)), Map.entry("Pi", BigDecimal.valueOf(1L << 50)),
            Map.entry("Ei", BigDecimal.valueOf(1L << 60)));

    private EksPodRequests() {}

    /** The share of a node's instance type each request keeps; {@link #NONE} keeps all of it. */
    record Scale(double cpu, double memory) {
        static final Scale NONE = new Scale(1, 1);

        /** This scale, or less where a node of {@code type} with {@code node}'s limits offers less of the type. */
        Scale fit(CatalogInstanceType type, EksNodeCapacity.Limits node) {
            return new Scale(Math.min(cpu, (double) node.vcpus() / type.vcpu),
                    Math.min(memory, (double) node.memoryBytes() / (type.memoryMib * MIB)));
        }
    }

    /**
     * The JSONPatch that sets each container's CPU and memory requests to {@code scale} of what they are, a missing
     * request counting as its limit, as Kubernetes defaults it. A container whose quantities do not parse is left out.
     */
    static List<Map<String, Object>> patch(Map<String, Object> pod, Scale scale) {
        List<Map<String, Object>> patch = new ArrayList<>();
        Map<String, Object> spec = map(pod.get("spec"));
        if (spec == null || (scale.cpu() >= 1 && scale.memory() >= 1)) {
            return patch;
        }
        for (String kind : List.of("initContainers", "containers")) {
            List<?> containers = spec.get(kind) instanceof List<?> list ? list : List.of();
            for (int i = 0; i < containers.size(); i++) {
                Map<String, Object> container = map(containers.get(i));
                Map<String, Object> resources = container == null ? null : map(container.get("resources"));
                Map<String, Object> requests = resources == null ? null : scaled(resources, scale);
                if (requests != null) {
                    patch.add(Map.of("op", "add", "path", "/spec/" + kind + "/" + i + "/resources/requests", "value", requests));
                }
            }
        }
        return patch;
    }

    private static Map<String, Object> scaled(Map<String, Object> resources, Scale scale) {
        Map<String, Object> requests = new LinkedHashMap<>();
        Map<String, Object> limits = map(resources.get("limits"));
        if (limits != null) {
            limits.forEach((name, value) -> { if (name.equals("cpu") || name.equals("memory")) requests.put(name, value); });
        }
        Map<String, Object> asked = map(resources.get("requests"));
        if (asked != null) {
            requests.putAll(asked);
        }
        try {
            if (requests.get("cpu") != null) {
                BigDecimal millis = quantity(requests.get("cpu")).multiply(BigDecimal.valueOf(1000 * scale.cpu()));
                requests.put("cpu", Math.max(1, millis.setScale(0, RoundingMode.CEILING).longValueExact()) + "m");
            }
            if (requests.get("memory") != null) {
                BigDecimal bytes = quantity(requests.get("memory")).multiply(BigDecimal.valueOf(scale.memory()));
                requests.put("memory", String.valueOf(Math.max(1, bytes.setScale(0, RoundingMode.FLOOR).longValueExact())));
            }
        } catch (ArithmeticException | IllegalArgumentException e) {
            return null;
        }
        return requests.containsKey("cpu") || requests.containsKey("memory") ? requests : null;
    }

    /** A Kubernetes quantity such as {@code 3500m}, {@code 16Gi} or {@code 1e3}. */
    static BigDecimal quantity(Object value) {
        Matcher matcher = QUANTITY.matcher(String.valueOf(value).trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("not a quantity: " + value);
        }
        BigDecimal number = new BigDecimal(matcher.group(1));
        if (matcher.group(2) != null) {
            return number.scaleByPowerOfTen(Integer.parseInt(matcher.group(2)));
        }
        BigDecimal suffix = SUFFIXES.get(matcher.group(3));
        if (suffix == null) {
            throw new IllegalArgumentException("not a quantity: " + value);
        }
        return number.multiply(suffix);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }
}
