package org.jenkinsci.plugins.proxmox;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Label;
import hudson.slaves.Cloud;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.NodeProvisioner;
import hudson.slaves.NodeProvisioner.StrategyDecision;
import hudson.slaves.NodeProvisioner.StrategyState;
import jenkins.model.Jenkins;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import static hudson.slaves.NodeProvisioner.StrategyDecision.CONSULT_REMAINING_STRATEGIES;
import static hudson.slaves.NodeProvisioner.StrategyDecision.PROVISIONING_COMPLETED;

/** Use current executor demand before Jenkins' standard strategy applies load smoothing. */
@Extension(ordinal = 100)
public final class NoDelayProvisionerStrategy extends NodeProvisioner.Strategy {
    private static final Logger LOGGER = Logger.getLogger(NoDelayProvisionerStrategy.class.getName());

    @Override
    @NonNull
    public StrategyDecision apply(@NonNull StrategyState state) {
        Label label = state.getLabel();
        var snapshot = state.getSnapshot();
        // Avoid probing other providers at all unless an opted-in template matches this review.
        List<Cloud> earlier = new ArrayList<>();
        for (Cloud cloud : Jenkins.get().clouds) {
            if (!(cloud instanceof ProxmoxCloud proxmox) || !proxmox.isNoDelayProvisioning()) {
                earlier.add(cloud);
                continue;
            }
            if (proxmox.getTemplates().stream().noneMatch(t -> t.matches(label))) continue;

            var cloudState = new Cloud.CloudState(label, state.getAdditionalPlannedCapacity());
            for (Cloud provider : earlier) {
                if (provider.canProvision(cloudState)) return CONSULT_REMAINING_STRATEGIES;
            }
            earlier.clear();
            int requested = deficit(state);
            if (requested == 0) return PROVISIONING_COMPLETED;
            if (!proxmox.canProvision(cloudState) || vetoed(proxmox, cloudState, requested)) continue;

            var plans = List.copyOf(proxmox.provision(cloudState, requested));
            LOGGER.log(Level.FINE, "No delay provisioning cloud={0} label={1} queue={2} available={3} "
                    + "connecting={4} pending={5} additional={6} requested={7} planned={8}",
                    new Object[]{cloud.name, label, snapshot.getQueueLength(), snapshot.getAvailableExecutors(),
                            snapshot.getConnectingExecutors(), state.getPlannedCapacitySnapshot(),
                            cloudState.getAdditionalPlannedCapacity(), requested, plans.size()});
            if (plans.isEmpty()) continue;

            // Jenkins records executor capacity and handles completion, failure and spent(). It does
            // not fire onStarted for custom strategies. Register before exposing futures to listeners.
            state.recordPendingLaunches(plans);
            for (var listener : CloudProvisioningListener.all()) {
                try {
                    listener.onStarted(proxmox, label, plans);
                } catch (RuntimeException e) {
                    LOGGER.log(Level.WARNING, "Provisioning start listener failed for cloud " + cloud.name, e);
                }
            }
            if (deficit(state) == 0) return PROVISIONING_COMPLETED;
        }
        return CONSULT_REMAINING_STRATEGIES;
    }

    private static int deficit(StrategyState state) {
        var snapshot = state.getSnapshot();
        // A completed future may deliver a different executor count, or none if it failed.
        // Jenkins includes each batch in additional capacity as soon as it is recorded.
        return (int) Math.max(0L, (long) snapshot.getQueueLength() - snapshot.getAvailableExecutors()
                - snapshot.getConnectingExecutors() - state.getPlannedCapacitySnapshot()
                - state.getAdditionalPlannedCapacity());
    }

    private static boolean vetoed(Cloud cloud, Cloud.CloudState state, int requested) {
        for (var listener : CloudProvisioningListener.all()) {
            try {
                if (listener.canProvision(cloud, state, requested) != null) return true;
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not check provisioning permission for cloud " + cloud.name, e);
                return true;
            }
        }
        return false;
    }
}
