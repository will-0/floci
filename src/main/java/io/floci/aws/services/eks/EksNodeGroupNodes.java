package io.floci.aws.services.eks;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.core.docker.FlociLabels;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The nodes of a cluster's managed node groups, with {@code floci.services.eks.node-group-nodes}: each group runs as
 * many k3s agents as its {@code scalingConfig.desiredSize}, round-robin over its subnets, each with the group's labels,
 * taints and instance type, the zone of its subnet and, while the cluster's node is in its VPC, an address of that
 * subnet. The cluster's own node then keeps to the control plane ({@link EksClusterManager#controlPlaneRefusesPods}).
 *
 * <p>An agent is identified by the node it registers: its name and provider ID follow from the cluster, the group and
 * its index, so a replaced agent comes back as the same node. Its k3s data lives on a volume of its own, which goes
 * with it when its group shrinks or goes. {@link #reconcile} makes the running agents match the stored groups; it runs
 * when a group is created or deleted and whenever the cluster's node is set up again.
 */
final class EksNodeGroupNodes {
    private static final Logger LOG = Logger.getLogger(EksNodeGroupNodes.class);

    static final String CLUSTER_LABEL = FlociLabels.key("eks.node-group-node.cluster");
    /** What the agent was started with: when it differs from what it would be started with now, it is replaced. */
    static final String SPEC_LABEL = FlociLabels.key("eks.node-group-node.spec");
    static final String ADDRESS_LABEL = FlociLabels.key("eks.node-group-node.address");
    static final String SUBNET_LABEL = FlociLabels.key("eks.node-group-node.subnet");
    private static final String K3S_DATA_DIR = "/var/lib/rancher/k3s";

    private final EksClusterManager manager;
    private final StripedLocks locks = new StripedLocks(64);

    EksNodeGroupNodes(EksClusterManager manager) {
        this.manager = manager;
    }

    /** One node of a group, by its place in it. */
    record Node(Nodegroup group, int index, String subnetId, String zone, String instanceId, String name) {
        String containerName(Cluster cluster) {
            return cluster.getDockerName() + "-" + group.getNodegroupName() + "-" + index;
        }
    }

    /** The nodes the cluster's active node groups ask for. */
    List<Node> wanted(Cluster cluster) {
        String region = manager.clusterRegion(cluster);
        String account = manager.resolveClusterAccountId(cluster);
        List<Node> nodes = new ArrayList<>();
        for (Nodegroup group : manager.listActiveNodegroups(cluster)) {
            List<String> subnets = group.getSubnets() == null ? List.of() : group.getSubnets();
            int size = group.getScalingConfig() == null || group.getScalingConfig().getDesiredSize() == null
                    ? 1 : group.getScalingConfig().getDesiredSize();
            for (int index = 0; index < size; index++) {
                String subnet = subnets.isEmpty() ? null : subnets.get(index % subnets.size());
                String zone = manager.subnetZone(cluster, subnet).orElseGet(() ->
                        manager.deriveClusterNodeAvailabilityZone(cluster, region));
                String seed = String.join("/", account, region, cluster.getName(), group.getNodegroupName(),
                        String.valueOf(index));
                String instanceId = "i-" + UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString()
                        .replace("-", "").substring(0, 17);
                nodes.add(new Node(group, index, subnet, zone, instanceId,
                        instanceId + "." + manager.deriveClusterNodePrivateDnsDomain(region)));
            }
        }
        return nodes;
    }

    /**
     * Starts the agents the cluster's node groups ask for that are not running, replaces those started otherwise, and
     * removes those no group asks for. A cluster whose node is not up yet is reconciled once it is set up.
     */
    void reconcile(Cluster cluster) {
        String server = cluster.getContainerId();
        if (server == null || cluster.getInternalEndpoint() == null) {
            return;
        }
        synchronized (locks.lockFor(manager.clusterResourceName(cluster))) {
            Map<String, Container> running = new LinkedHashMap<>();
            for (Container container : agents(cluster)) {
                running.put(container.getNames()[0].replaceFirst("^/", ""), container);
            }
            String token = null;
            for (Node node : wanted(cluster)) {
                String name = node.containerName(cluster);
                Container existing = running.remove(name);
                try {
                    if (token == null) {
                        token = serverToken(server);
                    }
                    String spec = spec(cluster, node);
                    if (existing != null && spec.equals(existing.getLabels().get(SPEC_LABEL))) {
                        if (!"running".equals(existing.getState())) {
                            manager.lifecycleManager().getDockerClient().startContainerCmd(existing.getId()).exec();
                        }
                        continue;
                    }
                    if (existing != null) {
                        remove(cluster, existing, false);
                    }
                    start(cluster, node, name, token, spec, existing);
                } catch (RuntimeException e) {
                    LOG.warnv("EKS cluster {0} could not start node {1} of node group {2}: {3}", cluster.getName(),
                            node.name(), node.group().getNodegroupName(), e.getMessage());
                }
            }
            for (Container extra : running.values()) {
                remove(cluster, extra, true);
            }
        }
    }

    /** Removes every agent of the cluster, with its data, as its cluster is deleted. */
    void removeAll(Cluster cluster) {
        synchronized (locks.lockFor(manager.clusterResourceName(cluster))) {
            for (Container container : agents(cluster)) {
                remove(cluster, container, true);
            }
        }
    }

    private List<Container> agents(Cluster cluster) {
        return manager.lifecycleManager().getDockerClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(CLUSTER_LABEL, manager.clusterResourceName(cluster))).exec();
    }

    /** What the agent of {@code node} is started with: its image, entrypoint and arguments. */
    private String spec(Cluster cluster, Node node) {
        return Integer.toHexString(Objects.hash(manager.resolveClusterImage(cluster), EksClusterManager.RSHARE_ENTRYPOINT,
                args(cluster, node), cluster.getNodePrivateIp() != null));
    }

    /** The agent's arguments but its address: the server it joins and its node's name, labels, taints and size. */
    private List<String> args(Cluster cluster, Node node) {
        List<String> args = new ArrayList<>(List.of("agent", "--server", cluster.getInternalEndpoint(),
                "--node-name", node.name(),
                "--kubelet-arg=provider-id=aws:///" + node.zone() + "/" + node.instanceId()));
        String labels = manager.buildNodeLabels(cluster, node.group(), node.zone(), manager.clusterRegion(cluster));
        if (labels != null) {
            args.add("--kubelet-arg=node-labels=" + labels);
        }
        String taints = manager.buildRegisterWithTaints(node.group());
        if (taints != null && !taints.isBlank()) {
            args.add("--kubelet-arg=register-with-taints=" + taints);
        }
        manager.nodeGroupCapacity(cluster, node.group()).ifPresent(limits -> limits.addKubeletArgs(args));
        args.addAll(manager.hostKubeletArgs(cluster.getVersion()));
        if (manager.podResolvConf(List.of()) != null) {
            args.add("--resolv-conf=" + EksClusterManager.POD_RESOLV_CONF_PATH);
        }
        return args;
    }

    private String serverToken(String server) {
        ContainerExec.Result token = manager.execInContainerSeparatingStderr(server,
                new String[]{"cat", K3S_DATA_DIR + "/server/node-token"}, 15);
        if (token.exitCode() != 0 || token.stdout() == null || token.stdout().isBlank()) {
            throw new IllegalStateException("the cluster's node has no join token yet");
        }
        return token.stdout().trim();
    }

    private void start(Cluster cluster, Node node, String name, String token, String spec, Container previous) {
        // A node in its group's subnet, as the cluster's own is in the cluster's, keeps its address when replaced.
        Optional<String> address = cluster.getNodePrivateIp() == null || node.subnetId() == null
                ? Optional.empty()
                : manager.leaseNodeAddress(cluster, node.subnetId(),
                        previous == null ? null : previous.getLabels().get(ADDRESS_LABEL));
        List<String> args = args(cluster, node);
        address.ifPresent(ip -> args.add("--node-ip=" + ip));
        String resolvConf = manager.podResolvConf(List.of());

        Map<String, String> containerLabels = new LinkedHashMap<>();
        containerLabels.put(CLUSTER_LABEL, manager.clusterResourceName(cluster));
        containerLabels.put(SPEC_LABEL, spec);
        address.ifPresent(ip -> containerLabels.put(ADDRESS_LABEL, ip));
        if (node.subnetId() != null) {
            containerLabels.put(SUBNET_LABEL, node.subnetId());
        }
        ContainerBuilder.Builder builder = manager.containerBuilder().newContainer(manager.resolveClusterImage(cluster))
                .withName(name)
                .withEnv("K3S_TOKEN", token)
                .withNamedVolume(name, K3S_DATA_DIR)
                .withDockerNetwork(manager.eksDockerNetwork())
                .withPrivileged(true)
                .withLogRotation()
                .withHostDockerInternalOnLinux()
                .withLabels(containerLabels)
                .withEntrypoint(EksClusterManager.RSHARE_ENTRYPOINT)
                .withCmd(EksClusterManager.buildRshareWrappedCmd(args));
        manager.nodeGroupCapacity(cluster, node.group()).ifPresent(limits -> {
            if (limits.memoryBytes() > 0) {
                builder.withMemoryBytes(limits.memoryBytes());
            }
        });
        if (manager.embeddedDnsEnabled()) {
            builder.withEmbeddedDns();
        }
        ContainerSpec containerSpec = builder.build();
        // A node that registered before under this name proves itself with the password its first agent kept.
        forgetNodePassword(cluster, node.name());
        String containerId = manager.lifecycleManager().create(containerSpec);
        try {
            address.ifPresent(ip -> manager.attachNodeToVpc(cluster, node.subnetId(), containerId, ip));
            manager.prepareNodeContainer(containerId, cluster, resolvConf);
            manager.lifecycleManager().startCreated(containerId, containerSpec);
        } catch (RuntimeException e) {
            manager.lifecycleManager().removeIfExists(name);
            address.ifPresent(ip -> manager.releaseNodeAddress(cluster, node.subnetId(), ip));
            throw e;
        }
        LOG.infov("EKS cluster {0} runs node {1} of node group {2} in {3}{4}", cluster.getName(), node.name(),
                node.group().getNodegroupName(), node.zone(), address.map(ip -> " at " + ip).orElse(""));
    }

    private void remove(Cluster cluster, Container container, boolean withData) {
        String name = container.getNames()[0].replaceFirst("^/", "");
        try {
            manager.lifecycleManager().removeIfExistsStrict(name, true);
            String subnet = container.getLabels().get(SUBNET_LABEL);
            String address = container.getLabels().get(ADDRESS_LABEL);
            if (subnet != null && address != null) {
                manager.releaseNodeAddress(cluster, subnet, address);
            }
            if (withData) {
                manager.lifecycleManager().removeVolume(name);
            }
            // As an instance replaced on EKS is a new node, so the agent that follows registers its labels afresh.
            String node = nodeName(container);
            if (node != null && cluster.getContainerId() != null) {
                manager.execInContainerForResult(cluster.getContainerId(),
                        new String[]{"kubectl", "delete", "node", node, "--ignore-not-found=true"}, 15);
                forgetNodePassword(cluster, node);
            }
        } catch (RuntimeException e) {
            LOG.warnv("EKS cluster {0} could not remove node container {1}: {2}", cluster.getName(), name,
                    e.getMessage());
        }
    }

    private static String nodeName(Container container) {
        String command = container.getCommand();
        if (command == null) {
            return null;
        }
        String[] parts = command.split(" ");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("--node-name".equals(parts[i])) {
                return parts[i + 1];
            }
        }
        return null;
    }

    /**
     * k3s admits a node by the password its agent kept from its first registration; an agent on a new volume has
     * another, so the one kept for the node is dropped first.
     */
    private void forgetNodePassword(Cluster cluster, String node) {
        if (cluster.getContainerId() != null) {
            manager.execInContainerForResult(cluster.getContainerId(), new String[]{"kubectl", "-n", "kube-system",
                    "delete", "secret", node + ".node-password.k3s", "--ignore-not-found=true"}, 15);
        }
    }
}
