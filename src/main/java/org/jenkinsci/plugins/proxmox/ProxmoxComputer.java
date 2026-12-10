package org.jenkinsci.plugins.proxmox;

import hudson.slaves.AbstractCloudComputer;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedItem;

public class ProxmoxComputer extends AbstractCloudComputer<ProxmoxAgent> implements TrackedItem {

    enum LaunchDeferral {
        OPERATOR_HOLD,
        MISSING_CLOUD
    }

    // Shared by the asynchronous launcher and retention strategy.
    private volatile LaunchDeferral launchDeferral;

    public ProxmoxComputer(ProxmoxAgent agent) {
        super(agent);
    }

    LaunchDeferral getLaunchDeferral() {
        return launchDeferral;
    }

    void setLaunchDeferral(LaunchDeferral launchDeferral) {
        this.launchDeferral = launchDeferral;
    }

    public int getVmId() {
        ProxmoxAgent node = getNode();
        return node != null ? node.getVmId() : -1;
    }

    public String getProxmoxNode() {
        ProxmoxAgent node = getNode();
        return node != null ? node.getProxmoxNode() : null;
    }

    /** Delegates to the backing node so cloud-stats can track this computer's launch/operate phases. */
    @Override
    public ProvisioningActivity.Id getId() {
        ProxmoxAgent node = getNode();
        return node != null ? node.getId() : null;
    }
}
