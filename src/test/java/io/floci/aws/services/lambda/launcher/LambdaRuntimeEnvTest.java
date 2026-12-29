package io.floci.aws.services.lambda.launcher;

import io.floci.aws.services.lambda.model.LambdaFunction;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LambdaRuntimeEnvTest {

    @Test
    void theRuntimesOwnCaBundleGivesWayToFlocisWhileOtherBundlesWin() {
        LambdaFunction fn = new LambdaFunction();
        fn.setEnvironment(Map.of("NODE_EXTRA_CA_CERTS", "/var/runtime/ca-cert.pem", "SSL_CERT_FILE", "/opt/ca.pem"));
        List<String> env = new ArrayList<>();

        LambdaRuntimeEnv.addFunctionEnvironment(env, fn, false);

        assertTrue(env.contains("SSL_CERT_FILE=/opt/ca.pem"));
        assertFalse(env.stream().anyMatch(entry -> entry.startsWith("NODE_EXTRA_CA_CERTS=")));
    }
}
