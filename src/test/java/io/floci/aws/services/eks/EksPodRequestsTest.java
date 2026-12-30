package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksPodRequestsTest {

    private static Map<String, Object> pod(Map<String, Object> resources) {
        return Map.of("spec", Map.of(
                "initContainers", List.of(Map.of("name", "init")),
                "containers", List.of(Map.of("name", "app", "resources", resources))));
    }

    @Test
    void quantitiesReadAsKubernetesWritesThem() {
        assertEquals(0, new BigDecimal("3.5").compareTo(EksPodRequests.quantity("3500m")));
        assertEquals(0, BigDecimal.valueOf(16L << 30).compareTo(EksPodRequests.quantity("16Gi")));
        assertEquals(0, new BigDecimal("1000").compareTo(EksPodRequests.quantity("1e3")));
        assertEquals(0, new BigDecimal("2e18").compareTo(EksPodRequests.quantity("2E")));
    }

    @Test
    void requestsKeepTheirShareAndMissingOnesCountAsTheirLimits() {
        List<Map<String, Object>> patch = EksPodRequests.patch(pod(Map.of(
                "requests", Map.of("memory", "16Gi"),
                "limits", Map.of("cpu", "2", "memory", "26Gi", "nvidia.com/gpu", "1"))), new EksPodRequests.Scale(0.25, 0.5));

        assertEquals(List.of(Map.of("op", "add", "path", "/spec/containers/0/resources/requests",
                "value", Map.of("cpu", "500m", "memory", String.valueOf(8L << 30)))), patch);
    }

    @Test
    void nodesTheSizeOfTheirTypeLeavePodsAsTheyAre() {
        assertTrue(EksPodRequests.patch(pod(Map.of("requests", Map.of("cpu", "2"))), EksPodRequests.Scale.NONE).isEmpty());
    }

    @Test
    void theScaleIsTheLeastShareOfItsTypeANodeGets() {
        CatalogInstanceType large = new CatalogInstanceType();
        large.vcpu = 4;
        large.memoryMib = 32 * 1024;
        EksNodeCapacity.Limits node = new EksNodeCapacity.Limits(8L << 30, 4, 0, 0, 0, 0, 0, false, true);

        assertEquals(new EksPodRequests.Scale(1, 0.25), EksPodRequests.Scale.NONE.fit(large, node));
    }
}
