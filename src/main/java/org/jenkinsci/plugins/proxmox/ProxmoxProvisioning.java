package org.jenkinsci.plugins.proxmox;

import hudson.model.Label;
import hudson.model.Node;
import hudson.model.TaskListener;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;

/**
 * Controller-local reservations shared by all configurations of the same cloud. A form save or
 * Git sync can replace the cloud while a clone is still running. Never hold the capacity monitor
 * during Proxmox calls, submission, listener callbacks or Jenkins node registration.
 */
final class ProxmoxProvisioning {
    private static final class Registry {
        final Map<String, ProxmoxProvisioning> clouds = new ConcurrentHashMap<>();
    }

    static ProxmoxProvisioning forCloud(String name) {
        var lookup = Jenkins.get().lookup;
        Registry registry = lookup.get(Registry.class);
        if (registry == null) registry = lookup.setIfNull(Registry.class, new Registry());
        return registry.clouds.computeIfAbsent(name, ignored -> new ProxmoxProvisioning());
    }

    // ID selection makes a network call, so it has a separate lock from capacity planning.
    final ProxmoxCloud.Placement placement = new ProxmoxCloud.Placement();

    private static final class Pending {
        final Label label; // Only queue launches have a label provisioner to keep active.
        Integer vmId; // Assigned by the worker.

        Pending(Label label) {
            this.label = label;
        }
    }

    // The agent receives the same ID object. Distinct activities can share a cloud-stats fingerprint.
    private final Map<ProvisioningActivity.Id, Pending> pending = new IdentityHashMap<>();

    synchronized boolean isPending(int vmId) {
        return pending.values().stream().anyMatch(slot -> Objects.equals(slot.vmId, vmId));
    }

    synchronized boolean hasPendingLaunch(Label label) {
        return pending.values().stream().anyMatch(slot -> label.equals(slot.label));
    }

    private Counts counts(ProxmoxCloud cloud) {
        Counts counts = new Counts();
        for (var id : pending.keySet()) {
            counts.add(id.getTemplateName());
        }
        long now = System.currentTimeMillis();
        long grace = cloud.getOrphanCleanupGracePeriodSeconds() * 1000L;
        for (Node node : Jenkins.get().getNodes()) {
            // addNode can make a node visible before spent(), including during a rollback.
            if (node instanceof ProxmoxAgent agent && cloud.name.equals(agent.getCloudName())
                    && !pending.containsKey(agent.getId()) && !agent.isOfflineDead(now, grace)) {
                counts.add(agent.getTemplateName());
            }
        }
        return counts;
    }

    private static final class Counts {
        private final Map<String, Integer> perTemplate = new HashMap<>();
        private int total;

        void add(String template) {
            total++;
            perTemplate.merge(template, 1, Integer::sum);
        }

        int available(ProxmoxCloud cloud, ProxmoxTemplate template, int requested) {
            if (cloud.getInstanceCap() > 0) {
                requested = Math.min(requested, cloud.getInstanceCap() - total);
            }
            if (template.getInstanceCap() > 0) {
                requested = Math.min(requested, template.getInstanceCap() - perTemplate.getOrDefault(template.getName(), 0));
            }
            return requested;
        }
    }

    synchronized List<Plan> plan(ProxmoxCloud cloud, Label label, int demand) {
        Counts counts = counts(cloud);
        List<Plan> plans = new ArrayList<>();
        for (ProxmoxTemplate template : cloud.getTemplates()) {
            if (demand <= 0) break;
            if (!template.matches(label)) continue;
            int executors = template.getNumExecutors();
            int requested = 1 + (demand - 1) / executors;
            int available = counts.available(cloud, template, requested);
            for (int i = 0; i < available; i++) {
                plans.add(new Plan(cloud, template));
                counts.add(template.getName());
                demand -= executors;
            }
        }
        return reserveBatch(plans, label);
    }

    synchronized List<Plan> planMinimum(ProxmoxCloud cloud, ProxmoxTemplate template, int target) {
        Counts counts = counts(cloud);
        int deficit = target - counts.perTemplate.getOrDefault(template.getName(), 0);
        int available = counts.available(cloud, template, deficit);
        List<Plan> plans = new ArrayList<>();
        for (int i = 0; i < available; i++) {
            plans.add(new Plan(cloud, template));
        }
        return reserveBatch(plans, null);
    }

    // Commit the whole batch under the planning lock only after all templates have been evaluated.
    private List<Plan> reserveBatch(List<Plan> plans, Label label) {
        for (Plan plan : plans) pending.put(plan.getId(), new Pending(label));
        return plans;
    }

    // Manual provisioning deliberately bypasses caps, but still occupies a slot for automatic work.
    synchronized ProvisioningActivity.Id reserveManual(ProxmoxCloud cloud, ProxmoxTemplate template) {
        var id = new ProvisioningActivity.Id(cloud.name, template.getName());
        pending.put(id, new Pending(null));
        return id;
    }

    synchronized void release(ProvisioningActivity.Id id) {
        pending.remove(id);
    }

    ProxmoxAgent provision(ProxmoxCloud cloud, ProxmoxTemplate template, ProvisioningActivity.Id id)
            throws Exception {
        var reservation = cloud.reserveProvision(template, TaskListener.NULL);
        try {
            synchronized (this) {
                pending.get(id).vmId = reservation.vmId();
            }
            return template.provision(cloud, TaskListener.NULL, reservation.vmId(), id, reservation.candidate());
        } finally {
            cloud.releaseProvision(reservation, template);
        }
    }

    final class Plan extends TrackedPlannedNode {
        private Plan(ProxmoxCloud cloud, ProxmoxTemplate template) {
            this(cloud, template, new ProvisioningActivity.Id(cloud.name, template.getName()));
        }

        private Plan(ProxmoxCloud cloud, ProxmoxTemplate template, ProvisioningActivity.Id id) {
            super(id, template.getNumExecutors(), new CloneTask(cloud, template, id));
        }

        void submit(Executor executor) {
            executor.execute((CloneTask) future);
        }

        @Override public void spent() {
            // An interrupted clone may still be running. CloneTask owns cancelled reservations.
            if (!future.isCancelled()) release(getId());
        }
    }

    private final class CloneTask extends FutureTask<Node> {
        private final ProvisioningActivity.Id id;
        private volatile boolean running;

        CloneTask(ProxmoxCloud cloud, ProxmoxTemplate template, ProvisioningActivity.Id id) {
            super(() -> provision(cloud, template, id));
            this.id = id;
        }

        @Override protected void setException(Throwable failure) {
            release(id);
            super.setException(failure);
        }

        @Override protected void done() {
            // cancel() calls done immediately, even if the worker ignores interruption.
            if (isCancelled() && !running) release(id);
        }

        @Override public void run() {
            running = true;
            try {
                super.run();
            } finally {
                running = false;
                if (isCancelled()) release(id);
            }
        }
    }
}
