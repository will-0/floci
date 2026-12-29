package io.floci.aws.services.acm;

import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Re-signs the stored certificates under Floci's current CA before any load balancer restores its listeners from
 * them. A bean of its own rather than {@link AcmService}, so the lifecycle reading its order touches nothing of ACM
 * before the storage load.
 */
@ApplicationScoped
public class AcmCaStartupHook implements StartupHook {

    private static final Logger LOG = Logger.getLogger(AcmCaStartupHook.class);

    private final AcmService acmService;

    @Inject
    public AcmCaStartupHook(AcmService acmService) {
        this.acmService = acmService;
    }

    @Override
    public String startupHookName() {
        return "ACM certificates under the current CA";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 70;
    }

    @Override
    public void onStartup() {
        int reissued = acmService.reissueUnderCurrentCa();
        if (reissued > 0) {
            LOG.infov("Re-signed {0} ACM certificate(s) issued under a previous Floci CA", reissued);
        }
    }
}
