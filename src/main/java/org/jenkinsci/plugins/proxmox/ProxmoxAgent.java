package org.jenkinsci.plugins.proxmox;

import com.google.gson.JsonObject;
import hudson.Extension;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.AbstractCloudComputer;
import hudson.slaves.AbstractCloudSlave;
import hudson.slaves.NodeProperty;
import hudson.slaves.NodePropertyDescriptor;
import hudson.util.DescribableList;
import jenkins.model.Jenkins;

import net.sf.json.JSONObject;
import org.kohsuke.stapler.StaplerRequest2;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedItem;
import org.jenkinsci.plugins.proxmox.api.ProxmoxClient;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.jenkinsci.plugins.proxmox.api.ProxmoxResourceNotFoundException;

import java.io.IOException;
import java.io.Serial;
import java.util.logging.Level;
import java.util.logging.Logger;

public class ProxmoxAgent extends AbstractCloudSlave implements TrackedItem {

    // Preserve the computed value from before the termination override.
    @Serial
    private static final long serialVersionUID = 1640029149401827140L;

    private static final Logger LOGGER = Logger.getLogger(ProxmoxAgent.class.getName());

    private final String cloudName;
    private final String templateName;
    private final String proxmoxNode;
    private final int vmId;
    private final long createdAt;
    // cloud-stats provisioning activity this agent belongs to. Persisted (not transient) so the
    // correlation survives a controller restart: cloud-stats persists its activities, and the
    // reconnecting computer must still resolve to the same activity via this id. May be null for
    // agents that opt out of tracking (TrackedItem permits a null id).
    private final ProvisioningActivity.Id provisioningId;
    // Lifecycle settings owned by the agent (seeded from the template at provision time) so they can
    // be overridden per-agent from its config page — e.g. to keep one VM alive for diagnostics. The
    // stateless ProxmoxRetentionStrategy reads these live. volatile (not AtomicInteger): they are set
    // from the stapler request thread and read from the retention-check thread, both plain
    // assignments with no read-modify-write, so visibility is all that's needed.
    private volatile int idleTerminationMinutes;
    private volatile int maxTotalUses;
    // Plain int (not AtomicInteger): the node is now persisted, and Jenkins' XStream2 refuses to
    // marshal AtomicInteger. Thread safety comes from the synchronized accessors below.
    private int totalUses;
    private transient boolean terminating;

    public ProxmoxAgent(String name, String remoteFs, int numExecutors, Node.Mode mode,
                         String labelString, ProxmoxLauncher launcher,
                         String cloudName, String templateName, String proxmoxNode,
                         int vmId, int idleTerminationMinutes, int maxTotalUses,
                         ProvisioningActivity.Id provisioningId)
            throws Descriptor.FormException, IOException {
        super(name, remoteFs, launcher);
        setNumExecutors(numExecutors);
        setMode(mode);
        setLabelString(labelString);
        this.cloudName = cloudName;
        this.templateName = templateName;
        this.proxmoxNode = proxmoxNode;
        this.vmId = vmId;
        this.idleTerminationMinutes = idleTerminationMinutes;
        this.maxTotalUses = maxTotalUses;
        this.createdAt = System.currentTimeMillis();
        this.provisioningId = provisioningId;
        setRetentionStrategy(new ProxmoxRetentionStrategy());
    }

    @Override
    public AbstractCloudComputer<?> createComputer() {
        return new ProxmoxComputer(this);
    }

    /**
     * The cloud-stats provisioning activity this agent belongs to, or {@code null} if it was created
     * before the integration (untracked). cloud-stats correlates this id across the planned node,
     * the node, and the computer to follow the agent through its provisioning phases.
     */
    @Override
    public ProvisioningActivity.Id getId() {
        return provisioningId;
    }

    /**
     * Build completion, retention, manual deletion and dead-node cleanup can race. Retention runs
     * under the Jenkins queue lock, which the winner needs for node removal, so never wait for
     * another teardown. Reject stale references even if a new agent has reused the name and VM ID.
     */
    synchronized boolean tryBeginTermination() {
        if (terminating || Jenkins.get().getNode(getNodeName()) != this) {
            return false;
        }
        terminating = true;
        return true;
    }

    synchronized void endTermination() {
        terminating = false;
    }

    @Override
    public void terminate() throws IOException, InterruptedException {
        // Guard the whole operation. AbstractCloudSlave removes the node in a finally block
        // even if a duplicate call were to return immediately from _terminate.
        if (!tryBeginTermination()) {
            return;
        }
        try {
            super.terminate();
        } finally {
            endTermination();
            // Only the caller that recycled the exhausted agent should request a warm replacement.
            if (!ProxmoxRetentionStrategy.acceptsMoreTasks(maxTotalUses, getTotalUses())) {
                ProxmoxMinimumInstances.scheduleCheck();
            }
        }
    }

    @Override
    protected void _terminate(TaskListener listener) throws IOException, InterruptedException {
        LOGGER.fine("Terminating agent " + getNodeName() + " (VM " + vmId + " on " + proxmoxNode + ")");

        ProxmoxCloud cloud = getCloud();
        if (cloud == null) {
            LOGGER.warning("Cloud " + cloudName + " not found, cannot terminate VM " + vmId);
            return;
        }

        ProxmoxClient client = cloud.getClient();

        // VM ids are reused (Proxmox reissues the lowest free id), so never destroy by id alone.
        // Confirm the VM is still ours first: a duplicate or stale terminate that finds the VM gone
        // has nothing to do, and one that finds a VM we no longer own (id reused by a newer agent or
        // a manual VM) must leave it untouched. The node is still removed by
        // AbstractCloudSlave.terminate()'s finally either way.
        JsonObject config;
        try {
            config = client.getVmConfig(proxmoxNode, vmId);
        } catch (ProxmoxResourceNotFoundException e) {
            LOGGER.fine("VM " + vmId + " on " + proxmoxNode + " already gone; nothing to terminate");
            return;
        } catch (ProxmoxException e) {
            LOGGER.log(Level.WARNING, "Failed to read config for VM " + vmId + " on " + proxmoxNode, e);
            throw new IOException("Failed to read config for VM " + vmId, e);
        }
        if (!ProxmoxVms.isManagedByCloud(config, cloudName)) {
            LOGGER.warning("VM " + vmId + " on " + proxmoxNode + " is not managed by cloud " + cloudName
                    + " (id reused?); skipping destroy");
            return;
        }

        try {
            try {
                String upid = client.shutdownVm(proxmoxNode, vmId, 30);
                client.waitForTask(proxmoxNode, upid, 60);
            } catch (ProxmoxException e) {
                LOGGER.log(Level.FINE, "Graceful shutdown failed, forcing stop", e);
                String upid = client.stopVm(proxmoxNode, vmId);
                client.waitForTask(proxmoxNode, upid, 60);
            }

            String upid = client.destroyVm(proxmoxNode, vmId, true, cloud.isDestroyUnreferencedDisks());
            client.waitForTask(proxmoxNode, upid, cloud.getOperationTimeout());
            LOGGER.fine("VM " + vmId + " destroyed on " + proxmoxNode);
        } catch (ProxmoxException e) {
            if (ProxmoxVms.isAlreadyGone(e)) {
                LOGGER.fine("VM " + vmId + " on " + proxmoxNode
                        + " vanished during terminate; treating as destroyed");
                return;
            }
            LOGGER.log(Level.WARNING, "Failed to terminate VM " + vmId, e);
            throw new IOException("Failed to terminate VM " + vmId, e);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public Node reconfigure(StaplerRequest2 req, JSONObject form) throws Descriptor.FormException {
        if (form == null) {
            return null;
        }
        int idle = form.optInt("idleTerminationMinutes", idleTerminationMinutes);
        int maxUses = form.optInt("maxTotalUses", maxTotalUses);
        if (idle < 0) {
            throw new Descriptor.FormException("Idle termination minutes must be non-negative",
                    "idleTerminationMinutes");
        }
        if (maxUses < 0) {
            throw new Descriptor.FormException("Max total uses must be non-negative", "maxTotalUses");
        }
        // instanceCap is a template-level fleet limit, shown read-only here; never read it back.

        try {
            setNodeDescription(form.optString("nodeDescription", ""));
            setNumExecutors(form.optInt("numExecutors", 1));
            setLabelString(form.optString("labelString", ""));
            setMode(Mode.valueOf(form.optString("mode", Mode.NORMAL.name())));
            this.idleTerminationMinutes = idle;
            this.maxTotalUses = maxUses;

            if (form.has("nodeProperties")) {
                DescribableList<NodeProperty<?>, NodePropertyDescriptor> props = getNodeProperties();
                props.rebuild(req, form.optJSONObject("nodeProperties"),
                        NodeProperty.all());
            }
        } catch (IOException e) {
            throw new Descriptor.FormException("Failed to save agent configuration: " + e.getMessage(),
                    e, "nodeDescription");
        }

        return this;
    }

    public ProxmoxCloud getCloud() {
        Jenkins jenkins = Jenkins.get();
        return (ProxmoxCloud) jenkins.getCloud(cloudName);
    }

    public String getCloudName() {
        return cloudName;
    }

    public String getTemplateName() {
        return templateName;
    }

    public String getProxmoxNode() {
        return proxmoxNode;
    }

    public int getVmId() {
        return vmId;
    }

    public int getIdleTerminationMinutes() {
        return idleTerminationMinutes;
    }

    public int getMaxTotalUses() {
        return maxTotalUses;
    }

    /**
     * Template-level instance cap, shown read-only on the agent config page. Reads through to the
     * owning template; returns 0 (no limit) if the cloud or template no longer exists.
     */
    public int getInstanceCap() {
        ProxmoxCloud cloud = getCloud();
        if (cloud == null) {
            return 0;
        }
        ProxmoxTemplate template = cloud.getTemplateByName(templateName);
        return template != null ? template.getInstanceCap() : 0;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    /**
     * When this agent's computer went offline, in epoch millis, or {@code -1} if it is online or
     * still connecting (i.e. functional or mid-launch). A node with no computer yet (a phantom whose
     * VM is gone, or one removed mid-provision) is treated as offline since it was created.
     *
     * <p>Drives both the offline-with-running-VM reconcile (issue #16) and keeping dead nodes from
     * holding instance-cap slots (issue #17): a brief blip is tolerated, an extended outage is not.
     * The disconnect timestamp comes from the {@code OfflineCause}; when unavailable (e.g. never
     * connected) it falls back to {@link #getCreatedAt()}.
     */
    public long getOfflineSince() {
        Computer c = toComputer();
        if (c == null) {
            return createdAt;
        }
        if (c.isOnline() || c.isConnecting()) {
            return -1;
        }
        var cause = c.getOfflineCause();
        long ts = cause != null ? cause.getTimestamp() : 0;
        return ts > 0 ? ts : createdAt;
    }

    /**
     * Pure deadness test: offline (a non-negative offline-since) and offline for at least the grace
     * window. Package-private for unit testing.
     */
    static boolean isOfflineDead(long offlineSinceMs, long nowMs, long graceMs) {
        return offlineSinceMs >= 0 && (nowMs - offlineSinceMs) >= graceMs;
    }

    /** Whether this agent's computer has been offline beyond the given grace window. */
    public boolean isOfflineDead(long nowMs, long graceMs) {
        return isOfflineDead(getOfflineSince(), nowMs, graceMs);
    }

    public synchronized int getTotalUses() {
        return totalUses;
    }

    public synchronized void incrementUses() {
        totalUses++;
    }

    @Extension
    public static class DescriptorImpl extends SlaveDescriptor {

        @Override
        public String getDisplayName() {
            return "Proxmox Agent";
        }

        @Override
        public boolean isInstantiable() {
            return false;
        }
    }
}
