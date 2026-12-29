package io.floci.aws.services.cloudfront;

import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Custom origins served by one of Floci's internet-facing load balancers: its DNS name, or a name
 * Floci's public Route 53 zones alias to it, as CloudFront would reach it over public DNS. Such an
 * origin resolves to Floci itself, where the load balancer's listeners are bound, and is not refused
 * as a private address.
 */
@ApplicationScoped
public class CloudFrontLoadBalancerOrigins implements DnsResolver {

    private static final int MAX_ALIAS_HOPS = 8;

    @Inject Route53Service route53;
    @Inject ElbV2Service elbv2;

    /** Whether {@code host} reaches an internet-facing load balancer of Floci's. */
    public boolean servesHost(String host) {
        String name = host;
        for (int hop = 0; name != null && hop < MAX_ALIAS_HOPS; hop++) {
            if (elbv2.findByDnsName(name).stream().anyMatch(lb -> "internet-facing".equals(lb.getScheme()))) {
                return true;
            }
            name = route53.publicRecordSets(name, "A").stream()
                    .map(ResourceRecordSet::getAliasTarget)
                    .filter(alias -> alias != null && alias.getDnsName() != null)
                    .map(alias -> alias.getDnsName())
                    .findFirst().orElse(null);
        }
        return false;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        return servesHost(host) ? new InetAddress[] {InetAddress.getLoopbackAddress()}
                : SystemDefaultDnsResolver.INSTANCE.resolve(host);
    }

    @Override
    public String resolveCanonicalHostname(String host) throws UnknownHostException {
        return SystemDefaultDnsResolver.INSTANCE.resolveCanonicalHostname(host);
    }
}
