package io.floci.aws.services.cloudfront;

import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudFrontLoadBalancerOriginsTest {

    private final CloudFrontLoadBalancerOrigins origins = new CloudFrontLoadBalancerOrigins();

    CloudFrontLoadBalancerOriginsTest() {
        origins.route53 = mock(Route53Service.class);
        origins.elbv2 = mock(ElbV2Service.class);
        when(origins.route53.publicRecordSets(anyString(), anyString())).thenReturn(List.of());
        when(origins.elbv2.findByDnsName(anyString())).thenReturn(List.of());
        when(origins.elbv2.findByDnsName("public-lb.elb.example")).thenReturn(List.of(loadBalancer("internet-facing")));
        when(origins.elbv2.findByDnsName("internal-lb.elb.example")).thenReturn(List.of(loadBalancer("internal")));
        when(origins.route53.publicRecordSets("api.example.com", "A")).thenReturn(List.of(alias("public-lb.elb.example")));
        when(origins.route53.publicRecordSets("private.example.com", "A")).thenReturn(List.of(alias("internal-lb.elb.example")));
    }

    @Test
    void anAliasToAnInternetFacingLoadBalancerResolvesToFloci() throws Exception {
        assertTrue(origins.servesHost("public-lb.elb.example"));
        assertTrue(origins.servesHost("api.example.com"));
        assertArrayEquals(new InetAddress[] {InetAddress.getLoopbackAddress()}, origins.resolve("api.example.com"));
    }

    @Test
    void internalLoadBalancersAndOtherHostsAreNotServed() {
        assertFalse(origins.servesHost("private.example.com"));
        assertFalse(origins.servesHost("example.org"));
    }

    private static LoadBalancer loadBalancer(String scheme) {
        LoadBalancer loadBalancer = new LoadBalancer();
        loadBalancer.setScheme(scheme);
        return loadBalancer;
    }

    private static ResourceRecordSet alias(String target) {
        AliasTarget alias = new AliasTarget();
        alias.setDnsName(target);
        ResourceRecordSet record = new ResourceRecordSet();
        record.setAliasTarget(alias);
        return record;
    }
}
