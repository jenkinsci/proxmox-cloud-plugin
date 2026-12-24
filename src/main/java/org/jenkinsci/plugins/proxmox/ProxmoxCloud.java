package org.jenkinsci.plugins.proxmox;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import hudson.Extension;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.cloudstats.CloudStatistics;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.proxmox.api.ProxmoxAuthenticationException;
import org.jenkinsci.plugins.proxmox.api.ProxmoxAuthorizationException;
import org.jenkinsci.plugins.proxmox.api.ProxmoxClient;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.jenkinsci.plugins.proxmox.api.model.ClusterStatusEntry;
import org.jenkinsci.plugins.proxmox.config.ProxmoxCloudConfigSync;
import org.jenkinsci.plugins.proxmox.config.ProxmoxTokenCredentials;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

import jakarta.servlet.http.HttpServletResponse;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntUnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.kohsuke.stapler.HttpRedirect;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.interceptor.RequirePOST;

public class ProxmoxCloud extends Cloud {

    private static final Logger LOGGER = Logger.getLogger(ProxmoxCloud.class.getName());

    static final int MIN_PVE_VERSION = 8;
    static final int MAX_KNOWN_PVE_VERSION = 9;

    private String apiUrl;
    private String credentialsId;
    private boolean ignoreSslErrors = false;
    private int instanceCap;
    private boolean noDelayProvisioning;
    private int operationTimeout = 300;
    private int startVmId;
    private Boolean destroyUnreferencedDisks;
    private boolean cleanupOrphanedAgents;
    private int orphanCleanupGracePeriodSeconds = 300;
    private int orphanCleanupPeriodSeconds = 600;
    private boolean configManaged;
    private long lastSyncTimestamp;
    private long lastConfigTimestamp;
    private List<ProxmoxTemplate> templates = new ArrayList<>();

    private transient volatile ProxmoxClient client;

    static final class Placement {
        final Set<Integer> reservedVmIds = new HashSet<>();
        final Map<PlacementKey, Integer> inFlight = new HashMap<>();
    }

    private record PlacementKey(String templateName, String targetNode) {
    }

    record ProvisioningReservation(int vmId, ProxmoxTemplate.ProvisioningCandidate candidate) {
    }

    private static final DateTimeFormatter SYNC_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    @DataBoundConstructor
    public ProxmoxCloud(String name) {
        super(name);
    }

    protected Object readResolve() {
        // Fields added after initial release; clouds persisted before them (or with an out-of-range
        // value) deserialize with 0 because XStream skips field initializers. Restore the defaults so
        // orphan cleanup never acts with a zero grace period or reconciles in a tight loop.
        if (orphanCleanupGracePeriodSeconds < 1) {
            orphanCleanupGracePeriodSeconds = 300;
        }
        if (orphanCleanupPeriodSeconds < 30) {
            orphanCleanupPeriodSeconds = 600;
        }
        return this;
    }

    private ProxmoxProvisioning provisioning() {
        return ProxmoxProvisioning.forCloud(name);
    }

    /**
     * Atomically reserve a free VM id for an imminent clone. The placement lock is held only
     * for the (fast) id lookup, not the clone/start, so concurrent provisions pick distinct ids yet
     * run their clones in parallel and the cloud fills its cap in roughly one provision time. The
     * reserved set also covers ids that are about to be cloned but whose VM does not exist yet, which
     * Proxmox's {@code nextid} cannot see. Always pair with {@link #releaseVmId(int)} in a finally.
     */
    int reserveVmId() {
        ProxmoxClient apiClient = getClient();
        Placement placement = provisioning().placement;
        synchronized (placement) {
            return reserveVmIdLocked(apiClient, placement);
        }
    }

    private int reserveVmIdLocked(ProxmoxClient apiClient, Placement placement) {
        int floor = startVmId;
        for (int attempt = 0; attempt < 1000; attempt++) {
            int id = apiClient.getNextVmId(floor);
            if (placement.reservedVmIds.add(id)) {
                return id;
            }
            floor = id + 1;
        }
        throw new ProxmoxException("Could not reserve a free VM id starting at " + startVmId);
    }

    ProvisioningReservation reserveProvision(ProxmoxTemplate template, TaskListener listener) {
        List<ProxmoxTemplate.ProvisioningCandidate> candidates =
                template.resolveProvisioningCandidates(getClient(), listener.getLogger());
        Placement placement = provisioning().placement;
        synchronized (placement) {
            int vmId = reserveVmIdLocked(getClient(), placement);
            try {
                Map<String, Integer> active = template.getActiveAgentCountsByNode(this);
                Map<String, Integer> inFlight = new HashMap<>();
                for (ProxmoxTemplate.ProvisioningCandidate candidate : candidates) {
                    PlacementKey key = new PlacementKey(template.getName(), candidate.targetNode());
                    inFlight.put(candidate.targetNode(), placement.inFlight.getOrDefault(key, 0));
                }
                ProxmoxTemplate.ProvisioningCandidate selected = selectCandidate(
                        candidates, active, inFlight,
                        bound -> ThreadLocalRandom.current().nextInt(bound));
                PlacementKey key = new PlacementKey(template.getName(), selected.targetNode());
                placement.inFlight.merge(key, 1, Integer::sum);
                return new ProvisioningReservation(vmId, selected);
            } catch (RuntimeException e) {
                placement.reservedVmIds.remove(vmId);
                throw e;
            }
        }
    }

    static ProxmoxTemplate.ProvisioningCandidate selectCandidate(
            List<ProxmoxTemplate.ProvisioningCandidate> candidates,
            Map<String, Integer> active,
            Map<String, Integer> inFlight,
            IntUnaryOperator randomIndex) {
        if (candidates == null || candidates.isEmpty()) {
            throw new ProxmoxException("No eligible Agent Node is available");
        }
        int minimum = candidates.stream()
                .mapToInt(candidate -> active.getOrDefault(candidate.targetNode(), 0)
                        + inFlight.getOrDefault(candidate.targetNode(), 0))
                .min()
                .orElseThrow();
        List<ProxmoxTemplate.ProvisioningCandidate> tied = candidates.stream()
                .filter(candidate -> active.getOrDefault(candidate.targetNode(), 0)
                        + inFlight.getOrDefault(candidate.targetNode(), 0) == minimum)
                .toList();
        int index = randomIndex.applyAsInt(tied.size());
        if (index < 0 || index >= tied.size()) {
            throw new IllegalArgumentException("Random tie index is outside the candidate range");
        }
        return tied.get(index);
    }

    void releaseProvision(ProvisioningReservation reservation, ProxmoxTemplate template) {
        Placement placement = provisioning().placement;
        synchronized (placement) {
            placement.reservedVmIds.remove(reservation.vmId());
            PlacementKey key = new PlacementKey(template.getName(), reservation.candidate().targetNode());
            placement.inFlight.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1);
        }
    }

    void releaseVmId(int vmId) {
        Placement placement = provisioning().placement;
        synchronized (placement) {
            placement.reservedVmIds.remove(vmId);
        }
    }

    /** Protect clones during placement and through the handoff from a finished worker to Jenkins. */
    boolean isVmIdReserved(int vmId) {
        ProxmoxProvisioning state = provisioning();
        synchronized (state.placement) {
            if (state.placement.reservedVmIds.contains(vmId)) return true;
        }
        return state.isPending(vmId);
    }

    /** Exclude new allocations while checking and removing an orphan. Release with releaseVmId. */
    boolean tryReserveForCleanup(int vmId) {
        ProxmoxProvisioning state = provisioning();
        synchronized (state.placement) {
            if (!state.placement.reservedVmIds.add(vmId)) return false;
        }
        // A finished clone can still be waiting for Jenkins registration. Check this after
        // claiming the ID, without holding the placement lock across the handoff.
        if (state.isPending(vmId)) {
            releaseVmId(vmId);
            return false;
        }
        return true;
    }

    @Override
    public Collection<NodeProvisioner.PlannedNode> provision(CloudState state, int excessWorkload) {
        var plans = provisioning().plan(this, state.getLabel(), excessWorkload);
        List<NodeProvisioner.PlannedNode> submitted = new ArrayList<>();
        for (var plan : plans) {
            try {
                plan.submit(provisioningExecutor());
                submitted.add(plan);
            } catch (RuntimeException e) {
                // Jenkins must still receive and finalize any plans that were already accepted.
                plan.spent();
                LOGGER.log(Level.WARNING, "Could not submit agent provision for cloud " + name, e);
            }
        }
        return submitted;
    }

    Executor provisioningExecutor() {
        return Computer.threadPoolForRemoting;
    }

    /**
     * Top up to a total number of warm VMs, including outstanding launches. The caller runs on
     * the minimum-instance worker, so it can wait for the parallel clones and register them here.
     */
    int provisionForMinimum(ProxmoxTemplate template, int target) {
        var plans = provisioning().planMinimum(this, template, target);
        List<ProxmoxProvisioning.Plan> submitted = new ArrayList<>();
        for (var plan : plans) {
            try {
                CloudStatistics.ProvisioningListener.get().onStarted(plan.getId());
                plan.submit(provisioningExecutor());
                submitted.add(plan);
            } catch (RuntimeException e) {
                plan.spent();
                warmPoolFailure(plan.getId(), e);
            }
        }

        int added = 0;
        boolean interrupted = false;
        for (var plan : submitted) {
            try {
                if (interrupted) plan.future.cancel(true);
                Node node = plan.future.get();
                // Direct registrations bypass the NodeProvisioner cloud-stats listener.
                CloudStatistics.ProvisioningListener.get().onComplete(plan.getId(), node);
                Jenkins.get().addNode(node);
                added++;
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    plan.future.cancel(true);
                    interrupted = true;
                }
                warmPoolFailure(plan.getId(), e);
            } finally {
                plan.spent();
            }
        }
        // Cloud Statistics writes to an interruptible file channel when reporting failures.
        if (interrupted) Thread.currentThread().interrupt();
        return added;
    }

    private void warmPoolFailure(ProvisioningActivity.Id id, Exception failure) {
        try {
            CloudStatistics.ProvisioningListener.get().onFailure(id, failure);
        } catch (RuntimeException listenerFailure) {
            // A reporting failure must not strand the other reservations in this batch.
            failure.addSuppressed(listenerFailure);
        }
        LOGGER.log(Level.WARNING, "Warm-pool provision failed for template "
                + id.getTemplateName() + " in cloud " + name, failure);
    }

    @Override
    public boolean canProvision(CloudState state) {
        Label label = state.getLabel();
        // Keep the original label's provisioner running even if a refresh changed the templates.
        // Only provision() can reserve slots, and it always checks the current labels and caps.
        if (label != null && provisioning().hasPendingLaunch(label)) return true;
        if (instanceCap > 0 && getRunningAgentCount() >= instanceCap) {
            return false;
        }
        for (ProxmoxTemplate template : templates) {
            if (template.matches(label)) {
                int cap = template.getInstanceCap();
                if (cap <= 0 || template.getNumActiveAgents(this) < cap) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Functional agents for this cloud, used for instance-cap accounting. Offline-dead nodes (an
     * extended-offline channel, or a phantom whose VM is gone) are excluded so they cannot hold cap
     * slots and block working replacements while the orphan reconcile catches up (issues #16, #17).
     */
    public int getRunningAgentCount() {
        long now = System.currentTimeMillis();
        long graceMs = (long) orphanCleanupGracePeriodSeconds * 1000;
        int count = 0;
        for (Node node : Jenkins.get().getNodes()) {
            if (node instanceof ProxmoxAgent agent && name.equals(agent.getCloudName())
                    && !agent.isOfflineDead(now, graceMs)) {
                count++;
            }
        }
        return count;
    }

    @RequirePOST
    public HttpResponse doProvision(@QueryParameter String template) {
        checkPermission(PROVISION);

        if (template == null || template.isBlank()) {
            throw HttpResponses.error(HttpServletResponse.SC_BAD_REQUEST, "The 'template' parameter is missing");
        }

        ProxmoxTemplate t = getTemplateByName(template);
        if (t == null) {
            throw HttpResponses.error(HttpServletResponse.SC_BAD_REQUEST, "No such template: " + template);
        }

        Jenkins jenkins = Jenkins.get();
        if (jenkins.isQuietingDown()) {
            throw HttpResponses.error(HttpServletResponse.SC_BAD_REQUEST, "Jenkins is quieting down");
        }

        // Manual provisioning also bypasses the NodeProvisioner, so open/close the cloud-stats
        // activity ourselves like the warm pool does.
        ProxmoxProvisioning state = provisioning();
        ProvisioningActivity.Id activityId = state.reserveManual(this, t);
        try {
            CloudStatistics.ProvisioningListener.get().onStarted(activityId);
            ProxmoxAgent agent = state.provision(this, t, activityId);
            CloudStatistics.ProvisioningListener.get().onComplete(activityId, agent);
            jenkins.addNode(agent);
            return new HttpRedirect("/computer/" + agent.getNodeName());
        } catch (Exception e) {
            CloudStatistics.ProvisioningListener.get().onFailure(activityId, e);
            LOGGER.log(Level.SEVERE, "Failed to provision from template: " + template, e);
            throw HttpResponses.error(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "Provisioning failed: " + e.getMessage());
        } finally {
            state.release(activityId);
        }
    }

    public ProxmoxTemplate getTemplateByName(String name) {
        for (ProxmoxTemplate t : templates) {
            if (t.getName().equals(name)) {
                return t;
            }
        }
        return null;
    }

    public ProxmoxClient getClient() {
        ProxmoxClient c = client;
        if (c == null) {
            synchronized (this) {
                c = client;
                if (c == null) {
                    ProxmoxTokenCredentials creds = CredentialsMatchers.firstOrNull(
                            CredentialsProvider.lookupCredentialsInItemGroup(
                                    ProxmoxTokenCredentials.class, Jenkins.get(), null, Collections.emptyList()),
                            CredentialsMatchers.withId(credentialsId));

                    if (creds == null) {
                        throw new ProxmoxException("Credentials not found: " + credentialsId);
                    }

                    c = new ProxmoxClient(apiUrl, creds.getTokenId(), creds.getTokenSecret(), ignoreSslErrors);
                    client = c;
                }
            }
        }
        return c;
    }

    private synchronized void resetClient() {
        client = null;
    }

    // Getters
    public String getApiUrl() { return apiUrl; }
    public String getCredentialsId() { return credentialsId; }
    public boolean isIgnoreSslErrors() { return ignoreSslErrors; }
    public int getInstanceCap() { return instanceCap; }
    public boolean isNoDelayProvisioning() { return noDelayProvisioning; }
    public int getOperationTimeout() { return operationTimeout; }
    public int getStartVmId() { return startVmId; }
    // Older clouds have no stored value and have always requested the disk scan.
    public boolean isDestroyUnreferencedDisks() { return !Boolean.FALSE.equals(destroyUnreferencedDisks); }
    public int getOrphanCleanupGracePeriodSeconds() { return orphanCleanupGracePeriodSeconds; }
    public int getOrphanCleanupPeriodSeconds() { return orphanCleanupPeriodSeconds; }
    public boolean isCleanupOrphanedAgents() { return cleanupOrphanedAgents; }
    public boolean isConfigManaged() { return configManaged; }
    public long getLastSyncTimestamp() { return lastSyncTimestamp; }
    public long getLastConfigTimestamp() { return lastConfigTimestamp; }
    public List<ProxmoxTemplate> getTemplates() { return templates; }

    public boolean isConfigReadOnly() {
        if (!configManaged) return false;
        ProxmoxCloudConfigSync sync = ProxmoxCloudConfigSync.get();
        return sync != null && !sync.isAllowManualChanges();
    }

    public String getLastUpdateDisplay() {
        long ts = configManaged ? lastSyncTimestamp : lastConfigTimestamp;
        if (ts == 0) return "";
        return SYNC_TIME_FORMAT.format(Instant.ofEpochMilli(ts));
    }

    public boolean isManuallyModified() {
        return configManaged && lastConfigTimestamp > 0;
    }

    public String getManualModificationDisplay() {
        if (!configManaged || lastConfigTimestamp == 0) return "";
        return SYNC_TIME_FORMAT.format(Instant.ofEpochMilli(lastConfigTimestamp));
    }

    // Setters
    @DataBoundSetter public void setApiUrl(String v) { this.apiUrl = v; resetClient(); }
    @DataBoundSetter public void setCredentialsId(String v) { this.credentialsId = v; resetClient(); }
    @DataBoundSetter public void setIgnoreSslErrors(boolean v) { this.ignoreSslErrors = v; resetClient(); }
    @DataBoundSetter public void setInstanceCap(int v) {
        if (v < 0) throw new IllegalArgumentException("Instance cap must be non-negative");
        this.instanceCap = v;
    }
    @DataBoundSetter public void setOperationTimeout(int v) {
        if (v < 1) throw new IllegalArgumentException("Operation timeout must be at least 1");
        this.operationTimeout = v;
    }
    @DataBoundSetter public void setStartVmId(int v) {
        if (v < 0) throw new IllegalArgumentException("Start VM ID must be non-negative");
        this.startVmId = v;
    }
    // Bind the scalar before JCasC's boolean converter can silently turn a typo into false.
    @DataBoundSetter public void setNoDelayProvisioning(String value) {
        this.noDelayProvisioning = parseBoolean("noDelayProvisioning", value);
    }
    @DataBoundSetter public void setDestroyUnreferencedDisks(String value) {
        this.destroyUnreferencedDisks = parseBoolean("destroyUnreferencedDisks", value);
    }
    private static boolean parseBoolean(String field, String value) {
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException(field + " must be true or false");
        }
        return Boolean.parseBoolean(value);
    }
    @DataBoundSetter public void setCleanupOrphanedAgents(boolean v) { this.cleanupOrphanedAgents = v; }
    @DataBoundSetter public void setOrphanCleanupGracePeriodSeconds(int v) {
        if (v < 1) throw new IllegalArgumentException("Agent removal grace period must be at least 1 second");
        this.orphanCleanupGracePeriodSeconds = v;
    }
    @DataBoundSetter public void setOrphanCleanupPeriodSeconds(int v) {
        if (v < 30) throw new IllegalArgumentException("Orphan cleanup period must be at least 30 seconds");
        this.orphanCleanupPeriodSeconds = v;
    }
    @DataBoundSetter public void setConfigManaged(boolean v) { this.configManaged = v; }
    @DataBoundSetter public void setLastSyncTimestamp(long v) { this.lastSyncTimestamp = v; }
    @DataBoundSetter public void setLastConfigTimestamp(long v) { this.lastConfigTimestamp = v; }
    @DataBoundSetter public void setTemplates(List<ProxmoxTemplate> v) { this.templates = v != null ? v : new ArrayList<>(); }

    /**
     * Reject a template whose warm-pool minimum exceeds its instance cap (cap 0 = unlimited, so
     * unbounded). Enforced on save because the client-side {@code doCheckInstanceMin} does not block
     * submission. Package-private and pure for unit testing.
     */
    static void validateTemplateMinimums(List<ProxmoxTemplate> templates) throws Descriptor.FormException {
        for (ProxmoxTemplate t : templates) {
            if (t.getInstanceCap() > 0 && t.getInstanceMin() > t.getInstanceCap()) {
                throw new Descriptor.FormException("Template '" + t.getName() + "': instance minimum ("
                        + t.getInstanceMin() + ") cannot exceed the instance cap ("
                        + t.getInstanceCap() + ")", "templates");
            }
        }
    }

    @Extension
    @Symbol("proxmox")
    public static class DescriptorImpl extends Descriptor<Cloud> {

        enum ClusterInventoryState {
            CLUSTER("cluster"),
            STANDALONE("standalone"),
            PERMISSION_MISSING("permission-missing"),
            UNAVAILABLE("unavailable"),
            UNCONFIGURED("unconfigured");

            private final String jsonValue;

            ClusterInventoryState(String jsonValue) {
                this.jsonValue = jsonValue;
            }
        }

        record ClusterInventoryNode(String name, boolean online) {
        }

        record ClusterInventory(
                ClusterInventoryState state,
                List<ClusterInventoryNode> nodes,
                String message) {

            ClusterInventory {
                nodes = nodes != null ? List.copyOf(nodes) : List.of();
            }
        }

        @Override
        public String getDisplayName() {
            return "Proxmox VE";
        }

        @Override
        public Cloud newInstance(org.kohsuke.stapler.StaplerRequest2 req, net.sf.json.JSONObject formData) throws FormException {
            ProxmoxCloud cloud;
            try {
                cloud = (ProxmoxCloud) super.newInstance(req, formData);
            } catch (LinkageError e) {
                Throwable root = e;
                while (root.getCause() != null) root = root.getCause();
                throw new FormException(root.getMessage(), e, "");
            }
            if (cloud != null) {
                // Enforce cross-field template rules on save. Nested template binding bypasses
                // ProxmoxTemplate's own newInstance, so this method (always invoked on save) is
                // the reliable place to reject invalid configurations.
                validateTemplateMinimums(cloud.getTemplates());
                for (ProxmoxTemplate t : cloud.getTemplates()) {
                    ProxmoxTemplate.validateTemplateSelection(t);
                    ProxmoxTemplate.validateWindowsRemoteFs(t);
                    ProxmoxTemplate.validateWindowsJavaDistribution(t);
                }
                cloud.setLastConfigTimestamp(System.currentTimeMillis());
            }
            return cloud;
        }

        @POST
        public FormValidation doTestConnection(@QueryParameter String apiUrl,
                                                @QueryParameter String credentialsId,
                                                @QueryParameter boolean ignoreSslErrors) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);

            if (apiUrl == null || apiUrl.isBlank()) {
                return FormValidation.error("API URL is required");
            }
            if (credentialsId == null || credentialsId.isBlank()) {
                return FormValidation.error("Credentials are required");
            }

            try {
                ProxmoxTokenCredentials creds = findCredentials(credentialsId);

                if (creds == null) {
                    return FormValidation.error("Credentials not found: " + credentialsId);
                }

                ProxmoxClient testClient = new ProxmoxClient(
                        apiUrl, creds.getTokenId(), creds.getTokenSecret(), ignoreSslErrors);
                String version = testClient.getVersion();
                int majorVersion = parseMajorVersion(version);
                if (majorVersion > 0 && majorVersion < MIN_PVE_VERSION) {
                    return FormValidation.error(
                            "Connected to Proxmox VE %s - version %d+ is required",
                            version, MIN_PVE_VERSION);
                }
                List<String> warnings = new ArrayList<>();
                if (majorVersion > MAX_KNOWN_PVE_VERSION) {
                    warnings.add("this plugin has been tested with PVE " + MAX_KNOWN_PVE_VERSION
                            + "; please report any issues");
                }
                try {
                    classifyClusterStatus(testClient.getClusterStatus());
                } catch (ProxmoxAuthorizationException e) {
                    warnings.add("the token lacks Sys.Audit on /; existing fixed-node provisioning "
                            + "remains available, but add Sys.Audit to configure cluster-aware placement");
                } catch (ProxmoxAuthenticationException e) {
                    throw e;
                } catch (ProxmoxException e) {
                    warnings.add("cluster topology could not be checked: " + e.getMessage());
                }
                String connected = "Connected to Proxmox VE " + version;
                if (!warnings.isEmpty()) {
                    return FormValidation.warning(connected + "; " + String.join("; ", warnings));
                }
                return FormValidation.ok(connected);
            } catch (ProxmoxAuthenticationException e) {
                ProxmoxTokenCredentials creds = findCredentials(credentialsId);
                String tokenId = creds != null ? creds.getTokenId() : "unknown";
                return FormValidation.error(
                        "Authentication failed (token ID: " + tokenId + "). "
                        + "Verify with: curl -k -H 'Authorization: PVEAPIToken="
                        + tokenId + "=<secret>' " + apiUrl + "/api2/json/version");
            } catch (ProxmoxAuthorizationException e) {
                return FormValidation.error("Permission denied while testing the Proxmox connection: "
                        + e.getMessage());
            } catch (ProxmoxException e) {
                return FormValidation.error("Connection failed: " + e.getMessage());
            }
        }

        @POST
        public HttpResponse doClusterInventory(
                @QueryParameter String apiUrl,
                @QueryParameter String credentialsId,
                @QueryParameter boolean ignoreSslErrors) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return jsonResponse(clusterInventory(apiUrl, credentialsId, ignoreSslErrors));
        }

        ClusterInventory clusterInventory(
                String apiUrl, String credentialsId, boolean ignoreSslErrors) {
            if (apiUrl == null || apiUrl.isBlank()
                    || credentialsId == null || credentialsId.isBlank()) {
                return new ClusterInventory(
                        ClusterInventoryState.UNCONFIGURED, List.of(),
                        "Configure the API URL and credentials to detect Proxmox topology.");
            }
            ProxmoxTokenCredentials creds = findCredentials(credentialsId);
            if (creds == null) {
                return new ClusterInventory(
                        ClusterInventoryState.UNAVAILABLE, List.of(),
                        "The configured Proxmox credentials were not found.");
            }
            try {
                ProxmoxClient client = new ProxmoxClient(
                        apiUrl, creds.getTokenId(), creds.getTokenSecret(), ignoreSslErrors);
                return classifyClusterStatus(client.getClusterStatus());
            } catch (ProxmoxAuthorizationException e) {
                return new ClusterInventory(
                        ClusterInventoryState.PERMISSION_MISSING, List.of(),
                        "The Proxmox token lacks Sys.Audit on /. Jenkins cannot determine whether "
                        + "this endpoint is standalone or clustered. Existing placement is preserved, "
                        + "but Template Location and Agent Nodes are read-only. Add Sys.Audit at / "
                        + "and reload this page to edit cluster-aware placement.");
            } catch (ProxmoxAuthenticationException e) {
                return new ClusterInventory(
                        ClusterInventoryState.UNAVAILABLE, List.of(),
                        "Proxmox authentication failed. Check the configured API token.");
            } catch (ProxmoxException e) {
                return new ClusterInventory(
                        ClusterInventoryState.UNAVAILABLE, List.of(),
                        "Cluster topology is unavailable: " + e.getMessage());
            }
        }

        static ClusterInventory classifyClusterStatus(List<ClusterStatusEntry> entries) {
            if (entries == null || entries.isEmpty()) {
                throw new ProxmoxException("Proxmox returned no cluster status entries");
            }
            List<ClusterInventoryNode> nodes = entries.stream()
                    .filter(entry -> entry != null && "node".equals(entry.type()))
                    .filter(entry -> entry.name() != null && !entry.name().isBlank())
                    .map(entry -> new ClusterInventoryNode(
                            entry.name(), entry.online() != null && entry.online() == 1))
                    .toList();
            boolean clustered = entries.stream()
                    .anyMatch(entry -> entry != null && "cluster".equals(entry.type()));
            if (clustered) {
                if (nodes.isEmpty()) {
                    throw new ProxmoxException("Cluster status did not include any member nodes");
                }
                return new ClusterInventory(ClusterInventoryState.CLUSTER, nodes, "");
            }

            List<ClusterStatusEntry> localNodes = entries.stream()
                    .filter(entry -> entry != null && "node".equals(entry.type()))
                    .filter(entry -> entry.local() != null && entry.local() == 1)
                    .filter(entry -> entry.name() != null && !entry.name().isBlank())
                    .toList();
            if (nodes.size() != 1 || localNodes.size() != 1) {
                throw new ProxmoxException(
                        "Cluster status did not identify exactly one standalone local node");
            }
            return new ClusterInventory(ClusterInventoryState.STANDALONE, nodes, "");
        }

        private static ProxmoxTokenCredentials findCredentials(String credentialsId) {
            return CredentialsMatchers.firstOrNull(
                    CredentialsProvider.lookupCredentialsInItemGroup(
                            ProxmoxTokenCredentials.class, Jenkins.get(), null, Collections.emptyList()),
                    CredentialsMatchers.withId(credentialsId));
        }

        private static HttpResponse jsonResponse(ClusterInventory inventory) {
            JSONObject json = new JSONObject();
            json.put("state", inventory.state().jsonValue);
            json.put("message", inventory.message());
            JSONArray nodes = new JSONArray();
            for (ClusterInventoryNode inventoryNode : inventory.nodes()) {
                JSONObject node = new JSONObject();
                node.put("name", inventoryNode.name());
                node.put("online", inventoryNode.online());
                nodes.add(node);
            }
            json.put("nodes", nodes);
            return new HttpResponse() {
                @Override
                public void generateResponse(
                        org.kohsuke.stapler.StaplerRequest2 req,
                        org.kohsuke.stapler.StaplerResponse2 rsp,
                        Object node) throws java.io.IOException, jakarta.servlet.ServletException {
                    rsp.setContentType("application/json;charset=UTF-8");
                    rsp.getWriter().write(json.toString());
                }
            };
        }

        @POST
        public ListBoxModel doFillCredentialsIdItems() {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            StandardListBoxModel model = new StandardListBoxModel();
            model.includeEmptyValue();
            model.includeAs(jenkins.model.Jenkins.get().getACL().SYSTEM2,
                    Jenkins.get(),
                    ProxmoxTokenCredentials.class);
            return model;
        }

        @POST
        public FormValidation doCheckApiUrl(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (value == null || value.isBlank()) {
                return FormValidation.error("API URL is required");
            }
            if (!value.startsWith("https://") && !value.startsWith("http://")) {
                return FormValidation.error("URL must start with https:// or http://");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckStartVmId(@QueryParameter int value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (value < 0) {
                return FormValidation.error("Must be non-negative (0 = default)");
            }
            if (value >= 1 && value < 100) {
                return FormValidation.error("Proxmox reserves VM IDs 1-99");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckOrphanCleanupGracePeriodSeconds(@QueryParameter int value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (value < 1) {
                return FormValidation.error("Must be at least 1 second");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckOrphanCleanupPeriodSeconds(@QueryParameter int value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (value < 30) {
                return FormValidation.error("Must be at least 30 seconds");
            }
            return FormValidation.ok();
        }

        private static int parseMajorVersion(String version) {
            if (version == null || version.isBlank()) return 0;
            try {
                int dot = version.indexOf('.');
                String major = dot > 0 ? version.substring(0, dot) : version;
                return Integer.parseInt(major);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }
}
