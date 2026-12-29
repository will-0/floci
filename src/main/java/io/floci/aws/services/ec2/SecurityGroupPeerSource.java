package io.floci.aws.services.ec2;

import java.util.List;

/**
 * Peers that are no ENI of their own but carry the security groups of a resource Floci serves itself, such as a
 * load balancer, whose traffic to its targets leaves from Floci's own address.
 */
public interface SecurityGroupPeerSource {

    /** The peers, each at {@code flociAddress}, Floci's address on the Docker networks of VPC workloads. */
    List<SecurityGroupNftCompiler.Endpoint> securityGroupPeers(String flociAddress);
}
