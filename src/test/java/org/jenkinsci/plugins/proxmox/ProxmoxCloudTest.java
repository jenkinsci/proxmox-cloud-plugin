package org.jenkinsci.plugins.proxmox;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import hudson.slaves.OfflineCause;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorException;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.Util;
import jenkins.model.Jenkins;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.cloudstats.CloudStatistics;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;
import org.jenkinsci.plugins.proxmox.config.CloneStrategy;
import org.jenkinsci.plugins.proxmox.config.JavaDistribution;
import org.jenkinsci.plugins.proxmox.config.ProxmoxCloudConfigSync;
import org.jenkinsci.plugins.proxmox.config.ProxmoxConfigLoader;
import org.jenkinsci.plugins.proxmox.config.ProxmoxTokenCredentialsImpl;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.jenkinsci.plugins.proxmox.api.ProxmoxClient;
import org.jenkinsci.plugins.proxmox.api.model.VmConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.HttpResponse;
import org.springframework.security.access.AccessDeniedException;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class ProxmoxCloudTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .configureStaticDsl(true)
            .build();

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void testCanProvisionMatchingLabel() {
        ProxmoxCloud cloud = createTestCloud();
        Cloud.CloudState state = new Cloud.CloudState(Label.get("linux"), 0);

        assertTrue(cloud.canProvision(state));
    }

    @Test
    void testCanProvisionNonMatchingLabel() {
        ProxmoxCloud cloud = createTestCloud();
        Cloud.CloudState state = new Cloud.CloudState(Label.get("windows"), 0);

        assertFalse(cloud.canProvision(state));
    }

    @Test
    void testCanProvisionNullLabelNormalMode() {
        ProxmoxTemplate template = new ProxmoxTemplate("test", "pve1", 100, "linux", 1);
        template.setMode(Node.Mode.NORMAL);

        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setTemplates(List.of(template));

        Cloud.CloudState state = new Cloud.CloudState(null, 0);
        assertTrue(cloud.canProvision(state));
    }

    @Test
    void testCanProvisionNullLabelExclusiveMode() {
        ProxmoxCloud cloud = createTestCloud();
        Cloud.CloudState state = new Cloud.CloudState(null, 0);

        assertFalse(cloud.canProvision(state));
    }

    @Test
    void testInstanceCapPreventsProvisioning() {
        ProxmoxCloud cloud = createTestCloud();
        cloud.setInstanceCap(0);

        Cloud.CloudState state = new Cloud.CloudState(Label.get("linux"), 0);
        assertTrue(cloud.canProvision(state));

        cloud.setInstanceCap(1);
        assertTrue(cloud.canProvision(state));
    }

    @Test
    void testEmptyTemplatesCantProvision() {
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setTemplates(List.of());

        Cloud.CloudState state = new Cloud.CloudState(Label.get("linux"), 0);
        assertFalse(cloud.canProvision(state));
    }

    @Test
    void newAndLegacyCloudsUseStandardProvisioningAndScanForDisks() {
        ProxmoxCloud cloud = new ProxmoxCloud("new");
        assertFalse(cloud.isNoDelayProvisioning());
        assertTrue(cloud.isDestroyUnreferencedDisks());
        ProxmoxCloud legacy = (ProxmoxCloud) Jenkins.XSTREAM2.fromXML("""
                <org.jenkinsci.plugins.proxmox.ProxmoxCloud>
                  <name>legacy</name>
                </org.jenkinsci.plugins.proxmox.ProxmoxCloud>
                """);
        assertFalse(legacy.isNoDelayProvisioning());
        assertTrue(legacy.isDestroyUnreferencedDisks());
    }

    @Test
    void provisioningAndDiskScanOptionsRoundTripPerCloudInConfigurationAsCode(@TempDir Path dir) throws Exception {
        Path yaml = Files.writeString(dir.resolve("clouds.yaml"), """
                jenkins:
                  clouds:
                    - proxmox:
                        name: legacy
                    - proxmox:
                        name: skip-scan
                        noDelayProvisioning: "true"
                        destroyUnreferencedDisks: false
                    - proxmox:
                        name: scan
                        noDelayProvisioning: false
                        destroyUnreferencedDisks: true
                """);
        ConfigurationAsCode.get().configure(yaml.toString());

        assertFalse(((ProxmoxCloud) j.jenkins.getCloud("legacy")).isNoDelayProvisioning());
        assertTrue(((ProxmoxCloud) j.jenkins.getCloud("skip-scan")).isNoDelayProvisioning());
        assertFalse(((ProxmoxCloud) j.jenkins.getCloud("scan")).isNoDelayProvisioning());
        assertTrue(((ProxmoxCloud) j.jenkins.getCloud("legacy")).isDestroyUnreferencedDisks());
        assertFalse(((ProxmoxCloud) j.jenkins.getCloud("skip-scan")).isDestroyUnreferencedDisks());
        assertTrue(((ProxmoxCloud) j.jenkins.getCloud("scan")).isDestroyUnreferencedDisks());

        var context = new ConfigurationContext(ConfiguratorRegistry.get());
        var exported = Util.getJenkinsRoot(context).get("clouds").asSequence();
        var configured = exported.get(1).asMapping().get("proxmox").asMapping();
        assertEquals("skip-scan", configured.get("name").asScalar().getValue());
        assertEquals("true", configured.get("noDelayProvisioning").asScalar().getValue());
        assertEquals("false", configured.get("destroyUnreferencedDisks").asScalar().getValue());
    }

    @Test
    void cloudOptionsRejectTyposInConfigurationAsCode(@TempDir Path dir) throws IOException {
        for (String field : List.of("noDelayProvisioning", "destroyUnreferencedDisks")) {
            Path yaml = Files.writeString(dir.resolve("clouds.yaml"), """
                    jenkins:
                      clouds:
                        - proxmox:
                            name: typo
                            %s: flase
                    """.formatted(field));
            assertThrows(ConfiguratorException.class, () -> ConfigurationAsCode.get().configure(yaml.toString()), field);
            assertNull(j.jenkins.getCloud("typo"));
        }
    }

    @Test
    void provisioningAndDiskScanOptionsPersistIndependentlyOfOrphanCleanup() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        j.jenkins.clouds.add(cloud);
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);
        for (boolean enableNoDelay : new boolean[]{true, false}) {
            HtmlPage page = wc.goTo(cloud.getUrl() + "configure");
            HtmlCheckBoxInput noDelay = page.querySelector("input[name='_.noDelayProvisioning']");
            assertEquals(cloud.isNoDelayProvisioning(), noDelay.isChecked());
            assertFalse(noDelay.isDisabled());
            noDelay.setChecked(enableNoDelay);
            HtmlCheckBoxInput scan = page.querySelector("input[name='_.destroyUnreferencedDisks']");
            assertEquals(cloud.isDestroyUnreferencedDisks(), scan.isChecked());
            assertFalse(scan.isDisabled());
            scan.setChecked(!enableNoDelay);
            j.submit(page.getFormByName("config"));
            j.jenkins.reload();
            cloud = (ProxmoxCloud) j.jenkins.getCloud("test-cloud");
            assertEquals(enableNoDelay, cloud.isNoDelayProvisioning());
            assertEquals(!enableNoDelay, cloud.isDestroyUnreferencedDisks());
            assertFalse(cloud.isCleanupOrphanedAgents());
        }
    }

    @Test
    void testOrphanCleanupGracePeriodDefault() {
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        assertEquals(300, cloud.getOrphanCleanupGracePeriodSeconds());
    }

    @Test
    void testOrphanCleanupGracePeriodAccepted() {
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setOrphanCleanupGracePeriodSeconds(30);
        assertEquals(30, cloud.getOrphanCleanupGracePeriodSeconds());
    }

    @Test
    void testOrphanCleanupGracePeriodRejectsBelowOne() {
        assertThrows(IllegalArgumentException.class,
                () -> new ProxmoxCloud("test-cloud").setOrphanCleanupGracePeriodSeconds(0));
    }

    @Test
    void testOrphanCleanupPeriodDefault() {
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        assertEquals(600, cloud.getOrphanCleanupPeriodSeconds());
    }

    @Test
    void testOrphanCleanupPeriodAccepted() {
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setOrphanCleanupPeriodSeconds(30); // the minimum allowed
        assertEquals(30, cloud.getOrphanCleanupPeriodSeconds());
    }

    @Test
    void testOrphanCleanupPeriodRejectsBelowMinimum() {
        assertThrows(IllegalArgumentException.class,
                () -> new ProxmoxCloud("test-cloud").setOrphanCleanupPeriodSeconds(29));
    }

    // --- concurrent, race-safe id reservation (issue #17) ---

    @Test
    void reserveVmIdReturnsDistinctIdsAndReleasesForReuse() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setStartVmId(300);
        // Proxmox keeps returning 300 (the stub never "creates" a VM); the reserved set is what forces
        // concurrent callers onto distinct ids.
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid")).willReturn(okJson("{\"data\":\"300\"}")));
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid?vmid=301")).willReturn(okJson("{\"data\":\"301\"}")));

        int first = cloud.reserveVmId();
        int second = cloud.reserveVmId();
        assertEquals(300, first);
        assertEquals(301, second, "a second in-flight reservation must skip the already-reserved id");

        // Once the first id is released, it is free to be chosen again.
        cloud.releaseVmId(first);
        assertEquals(300, cloud.reserveVmId());
    }

    @Test
    void selectCandidateUsesFewestAgentsAndDeterministicTieIndex() {
        var pve1 = new ProxmoxTemplate.ProvisioningCandidate("pve1", 9000, "pve1");
        var pve2 = new ProxmoxTemplate.ProvisioningCandidate("pve1", 9000, "pve2");

        assertEquals(pve1, ProxmoxCloud.selectCandidate(
                List.of(pve1, pve2), Map.of("pve1", 2, "pve2", 1), Map.of("pve2", 2), ignored -> 0));
        assertEquals(pve2, ProxmoxCloud.selectCandidate(
                List.of(pve1, pve2), Map.of("pve1", 1, "pve2", 1), Map.of(), ignored -> 1));
    }

    @Test
    void selectCandidateRejectsNoCandidatesAndInvalidTieIndex() {
        assertThrows(org.jenkinsci.plugins.proxmox.api.ProxmoxException.class,
                () -> ProxmoxCloud.selectCandidate(List.of(), Map.of(), Map.of(), ignored -> 0));
        var candidate = new ProxmoxTemplate.ProvisioningCandidate("pve1", 9000, "pve1");
        assertThrows(IllegalArgumentException.class,
                () -> ProxmoxCloud.selectCandidate(
                        List.of(candidate), Map.of(), Map.of(), ignored -> 1));
    }

    @Test
    void reserveProvisionReleasesVmIdIfPlacementFails() {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid")).willReturn(okJson("{\"data\":\"515\"}")));
        var broken = new ProxmoxTemplate("worker", "pve1", 9000, "linux", 1) {
            @Override Map<String, Integer> getActiveAgentCountsByNode(ProxmoxCloud owner) {
                assertTrue(owner.isVmIdReserved(515));
                throw new IllegalStateException("Placement failed");
            }
        };
        assertThrows(IllegalStateException.class,
                () -> cloud.reserveProvision(broken, hudson.model.TaskListener.NULL));
        assertFalse(cloud.isVmIdReserved(515));

        var template = new ProxmoxTemplate("worker", "pve1", 9000, "linux", 1);
        var retry = cloud.reserveProvision(template, hudson.model.TaskListener.NULL);
        try {
            assertEquals(515, retry.vmId());
        } finally {
            cloud.releaseProvision(retry, template);
        }
    }

    @Test
    void reserveProvisionSpreadsConcurrentInflightAgentsAcrossEmptyNodes() {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setStartVmId(300);
        ProxmoxTemplate template = new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1);
        template.setTargetNodes(List.of("pve1", "pve2"));
        stubFor(get(urlEqualTo("/api2/json/nodes")).willReturn(okJson("{\"data\":["
                + "{\"node\":\"pve1\",\"status\":\"online\"},"
                + "{\"node\":\"pve2\",\"status\":\"online\"}]}")));
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid")).willReturn(okJson("{\"data\":\"300\"}")));
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid?vmid=301"))
                .willReturn(okJson("{\"data\":\"301\"}")));

        ProxmoxCloud.ProvisioningReservation first =
                cloud.reserveProvision(template, hudson.model.TaskListener.NULL);
        ProxmoxCloud replacement = new ProxmoxCloud(cloud.name);
        replacement.setApiUrl(cloud.getApiUrl());
        replacement.setCredentialsId(cloud.getCredentialsId());
        replacement.setStartVmId(cloud.getStartVmId());
        ProxmoxCloud.ProvisioningReservation second =
                replacement.reserveProvision(template, hudson.model.TaskListener.NULL);
        try {
            assertNotEquals(first.vmId(), second.vmId());
            assertNotEquals(first.candidate().targetNode(), second.candidate().targetNode(),
                    "the first in-flight reservation must count against its target");
        } finally {
            replacement.releaseProvision(second, template);
            cloud.releaseProvision(first, template);
        }
    }

    // --- cap accounting excludes offline-dead nodes (issues #16, #17) ---

    @Test
    void getRunningAgentCountExcludesOfflineDeadAgents() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        ProxmoxTemplate template = new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1);
        template.setInstanceCap(1);
        cloud.setTemplates(List.of(template));
        cloud.setInstanceCap(1);
        cloud.setOrphanCleanupGracePeriodSeconds(60);

        ProxmoxAgent agent = newAgent("agent-dead", 320);
        j.jenkins.addNode(agent);
        Computer c = agent.toComputer();
        assertNotNull(c);

        // Let the (failing) initial launch settle, then pin a known, backdatable offline cause.
        for (int i = 0; i < 200 && (c.isConnecting() || c.isOnline()); i++) {
            Thread.sleep(25);
        }
        OfflineCause.ChannelTermination cause = new OfflineCause.ChannelTermination(new IOException("blip"));
        c.disconnect(cause).get();

        // Just-disconnected (within the grace period) -> still counts as functional capacity.
        setOfflineCauseTimestamp(cause, System.currentTimeMillis());
        assertEquals(1, cloud.getRunningAgentCount(), "a briefly-offline agent still counts toward the cap");
        var state = new Cloud.CloudState(Label.get("linux"), 0);
        assertTrue(cloud.provision(state, 1).isEmpty());

        // Offline well beyond grace -> excluded so it cannot block a working replacement.
        setOfflineCauseTimestamp(cause, System.currentTimeMillis() - 3_600_000L);
        assertEquals(0, cloud.getRunningAgentCount(), "a long-dead offline agent must not hold a cap slot");
        assertProvisionBatch(cloud, 1, template);
    }

    // --- executor demand, instance caps and cloud-stats integration ---

    @Test
    void provisionReturnsTrackedPlannedNodesCarryingActivityId() throws Exception {
        ProxmoxTemplate template = new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1);
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(template));
        assertProvisionBatch(cloud, 2, template, template);
    }

    @Test
    void provisionIgnoresStaticNodesAndAgentsOfOtherClouds() throws Exception {
        j.createSlave();
        j.jenkins.addNode(newAgent("test-cloud-agent", 520));
        var cloud = new ProxmoxCloud("other");
        cloud.setApiUrl(apiUrl());
        cloud.setCredentialsId(registerProxmoxCreds());
        cloud.setInstanceCap(1);
        var template = new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1);
        template.setInstanceCap(1);
        cloud.setTemplates(List.of(template));
        assertProvisionBatch(cloud, 1, template);
    }

    @Test
    void provisionFitsTwoTasksOnOneTwoExecutorVm() throws Exception {
        ProxmoxTemplate template = new ProxmoxTemplate("double", "pve1", 9000, "linux", 2);
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(template));
        assertProvisionBatch(cloud, 2, template);
    }

    @Test
    void provisionRoundsThreeTasksUpToTwoTwoExecutorVms() throws Exception {
        ProxmoxTemplate template = new ProxmoxTemplate("double", "pve1", 9000, "linux", 2);
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(template));
        assertProvisionBatch(cloud, 3, template, template);
    }

    @Test
    void provisionPassesOnlyRemainingDemandToTheNextMatchingTemplate() throws Exception {
        ProxmoxTemplate first = new ProxmoxTemplate("first", "pve1", 9000, "linux", 2);
        first.setInstanceCap(1);
        ProxmoxTemplate other = new ProxmoxTemplate("other", "pve1", 9000, "windows", 2);
        ProxmoxTemplate fallback = new ProxmoxTemplate("fallback", "pve1", 9000, "linux", 3);
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(first, other, fallback));
        assertProvisionBatch(cloud, 4, first, fallback);
    }

    @Test
    void provisionSharesCloudCapAcrossMatchingTemplatesInOneBatch() throws Exception {
        ProxmoxTemplate first = new ProxmoxTemplate("first", "pve1", 9000, "linux", 1);
        first.setInstanceCap(1);
        ProxmoxTemplate fallback = new ProxmoxTemplate("fallback", "pve1", 9000, "linux", 1);
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setInstanceCap(2);
        cloud.setTemplates(List.of(first, fallback));
        assertProvisionBatch(cloud, 3, first, fallback);
    }

    private void assertProvisionBatch(ProxmoxCloud cloud, int demand, ProxmoxTemplate... expected) throws Exception {
        // Allow even an oversized batch to finish so a regression fails on VM count, not a missing stub.
        stubProvisionSequence(500);
        for (int i = 0; i < demand; i++) {
            stubFor(get(urlEqualTo("/api2/json/cluster/nextid"))
                    .inScenario("batch").whenScenarioStateIs(i == 0 ? "Started" : "allocated-" + i)
                    .willSetStateTo("allocated-" + (i + 1))
                    .willReturn(okJson("{\"data\":\"" + (500 + i) + "\"}")));
        }
        stubFor(post(urlPathMatching("/api2/json/nodes/pve1/qemu/[0-9]+/status/start"))
                .willReturn(okJson("{\"data\":\"UPID:start\"}")));

        var planned = List.copyOf(cloud.provision(new Cloud.CloudState(Label.get("linux"), 0), demand));
        try {
            List<Node> delivered = new ArrayList<>();
            for (NodeProvisioner.PlannedNode node : planned) {
                delivered.add(node.future.get(15, TimeUnit.SECONDS));
            }
            assertEquals(expected.length, planned.size());
            for (int i = 0; i < expected.length; i++) {
                var node = assertInstanceOf(TrackedPlannedNode.class, planned.get(i));
                var agent = assertInstanceOf(ProxmoxAgent.class, delivered.get(i));
                ProvisioningActivity.Id id = node.getId();
                assertSame(id, agent.getId());
                assertEquals(cloud.name, id.getCloudName());
                assertEquals(expected[i].getName(), id.getTemplateName());
                assertEquals(expected[i].getName(), agent.getTemplateName());
                assertEquals(expected[i].getNumExecutors(), node.numExecutors);
                assertEquals(node.numExecutors, agent.getNumExecutors());
            }
            verify(expected.length, postRequestedFor(urlEqualTo("/api2/json/nodes/pve1/qemu/9000/clone")));
        } finally {
            for (NodeProvisioner.PlannedNode node : planned) {
                if (!node.future.isDone()) node.future.cancel(true);
                node.spent();
            }
        }
    }

    @Test
    void provisionDoesNotReservePartialBatchesWhenTemplateMatchingFails() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setInstanceCap(1);
        var first = new ProxmoxTemplate("first", "pve1", 9000, "linux", 1);
        var broken = new ProxmoxTemplate("broken", "pve1", 9000, "linux", 1) {
            @Override public boolean matches(Label label) {
                throw new IllegalArgumentException("Invalid template");
            }
        };
        cloud.setTemplates(List.of(first, broken));
        var state = new Cloud.CloudState(Label.get("linux"), 0);
        assertTrue(cloud.provision(state, 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> cloud.provision(state, 2));
        verify(0, anyRequestedFor(anyUrl()));

        cloud.setTemplates(List.of(first));
        assertProvisionBatch(cloud, 1, first);
    }

    @Test
    void configSyncKeepsCompletedLaunchReservedUntilJenkinsDiscardsIt() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setInstanceCap(1);
        cloud.setTemplates(List.of(new ProxmoxTemplate("worker", "pve1", 9000, "old-label", 1)));
        j.jenkins.clouds.add(cloud);
        stubProvisionSequence(510);
        var state = new Cloud.CloudState(Label.get("old-label"), 0);
        var plan = cloud.provision(state, 1).iterator().next();

        ProxmoxCloud replacement = new ProxmoxCloud(cloud.name);
        replacement.setInstanceCap(1);
        var template = new ProxmoxTemplate("worker", "pve1", 9000, "linux", 1);
        replacement.setTemplates(List.of(template));
        try {
            plan.future.get(10, TimeUnit.SECONDS);
            new ProxmoxConfigLoader().persistJenkinsChanges(List.of(replacement), j.jenkins);
            assertSame(replacement, j.jenkins.getCloud(cloud.name));
            assertTrue(replacement.isVmIdReserved(510));
            assertFalse(replacement.tryReserveForCleanup(510), "a finished clone is awaiting registration");
            assertSame(state.getLabel(), Label.get("old-label"));
            assertTrue(j.jenkins.getLabels().contains(state.getLabel()));
            assertTrue(state.getLabel().getClouds().contains(replacement), "Jenkins must still review pending launches");
            assertTrue(replacement.provision(state, 1).isEmpty());
            assertTrue(replacement.provision(new Cloud.CloudState(Label.get("linux"), 0), 1).isEmpty());
            assertEquals(0, replacement.provisionForMinimum(template, 1));
        } finally {
            plan.spent(); // Jenkins also calls this when registration rolls back.
        }
        assertFalse(replacement.canProvision(state));
        assertFalse(replacement.isVmIdReserved(510));
        verify(1, postRequestedFor(urlEqualTo("/api2/json/nodes/pve1/qemu/9000/clone")));
        wireMock.resetRequests();
        replacement.setApiUrl(cloud.getApiUrl());
        replacement.setCredentialsId(cloud.getCredentialsId());
        assertProvisionBatch(replacement, 1, template);
    }

    // --- warm-pool minimum provisioning (issue #20) ---

    @Test
    void warmPoolReleasesTheWholeBatchWhenCloudStatsIsUnavailable() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setInstanceCap(2);
        var template = new ProxmoxTemplate("worker", "pve1", 9000, "linux", 1);
        cloud.setTemplates(List.of(template));
        var listeners = j.jenkins.getExtensionList(CloudStatistics.ProvisioningListener.class);
        var listener = CloudStatistics.ProvisioningListener.get();
        assertTrue(listeners.remove(listener));
        try {
            assertEquals(0, cloud.provisionForMinimum(template, 2));
            verify(0, anyRequestedFor(anyUrl()));
        } finally {
            listeners.add(listener);
        }
        assertProvisionBatch(cloud, 2, template, template);
    }

    @Test
    void provisionForMinimumRespectsTemplateCapWithoutHittingApi() throws Exception {
        ProxmoxTemplate template = new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1);
        template.setInstanceCap(1);
        template.setInstanceMin(3);
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setApiUrl("http://localhost:" + wireMock.getPort()); // any API call here would be unstubbed
        cloud.setTemplates(List.of(template));

        // One active agent of this template already equals the cap, so there is no headroom.
        j.jenkins.addNode(newAgent("agent-at-cap", 320));

        assertEquals(0, cloud.provisionForMinimum(template, 3));
        verify(0, anyRequestedFor(anyUrl())); // returned on the cap math, never reserved an id or cloned
    }

    @Test
    void minimumInstancesCheckNoOpsWhenNoMinimumConfigured() {
        ProxmoxTemplate template = new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1);
        // instanceMin defaults to 0 -> nothing to provision, so the check must do no API work.
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setApiUrl("http://localhost:" + wireMock.getPort());
        cloud.setTemplates(List.of(template));
        j.jenkins.clouds.add(cloud);

        ProxmoxMinimumInstances.checkForMinimumInstances(); // synchronous on the calling thread

        verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void validateTemplateMinimumsAcceptsMinWithinCapOrUnlimited() throws Exception {
        ProxmoxTemplate withinCap = new ProxmoxTemplate("t", "pve1", 100, "linux", 1);
        withinCap.setInstanceCap(4);
        withinCap.setInstanceMin(4); // at the cap is allowed
        ProxmoxTemplate unlimited = new ProxmoxTemplate("u", "pve1", 100, "linux", 1);
        unlimited.setInstanceMin(5); // cap 0 = unlimited, any minimum allowed
        ProxmoxCloud.validateTemplateMinimums(List.of(withinCap, unlimited)); // must not throw
    }

    @Test
    void validateTemplateMinimumsRejectsMinAboveCap() {
        ProxmoxTemplate bad = new ProxmoxTemplate("t", "pve1", 100, "linux", 1);
        bad.setInstanceCap(2);
        bad.setInstanceMin(3);
        assertThrows(Descriptor.FormException.class, () -> ProxmoxCloud.validateTemplateMinimums(List.of(bad)));
    }

    @Test
    void cloudLevelValidationRejectsWindowsTemplateWithoutRemoteFs() throws Exception {
        // Mirror the loop added in ProxmoxCloud.DescriptorImpl.newInstance() so that bypassed
        // ProxmoxTemplate.newInstance() calls (via @DataBoundSetter binding) are still caught.
        ProxmoxTemplate windowsNoFs = new ProxmoxTemplate("w", "pve1", 9001, "windows", 1);
        windowsNoFs.setOsType(org.jenkinsci.plugins.proxmox.config.OsType.WINDOWS);

        assertThrows(Descriptor.FormException.class,
                () -> ProxmoxTemplate.validateWindowsRemoteFs(windowsNoFs));
    }

    @Test
    void cloudLevelValidationAcceptsWindowsTemplateWithRemoteFs() throws Exception {
        ProxmoxTemplate windowsWithFs = new ProxmoxTemplate("w", "pve1", 9001, "windows", 1);
        windowsWithFs.setOsType(org.jenkinsci.plugins.proxmox.config.OsType.WINDOWS);
        windowsWithFs.setRemoteFs("C:\\Users\\jenkins\\agent");

        ProxmoxTemplate.validateWindowsRemoteFs(windowsWithFs); // must not throw
    }

    @Test
    void cloudLevelValidationRejectsWindowsTemplateWithJavaInstall() throws Exception {
        // Mirrors the newInstance() loop, like the remoteFs tests above (issue #29).
        ProxmoxTemplate windowsInstall = new ProxmoxTemplate("w", "pve1", 9001, "windows", 1);
        windowsInstall.setOsType(org.jenkinsci.plugins.proxmox.config.OsType.WINDOWS);
        windowsInstall.setRemoteFs("C:\\Users\\jenkins\\agent");
        windowsInstall.setJavaDistribution(org.jenkinsci.plugins.proxmox.config.JavaDistribution.OPENJDK);

        assertThrows(Descriptor.FormException.class,
                () -> ProxmoxTemplate.validateWindowsJavaDistribution(windowsInstall));
    }

    // --- Copy Template control rendering (issue #25) ---

    @Test
    void copyTemplateControlRenderedWhenEditable() throws Exception {
        ProxmoxCloud cloud = createTestCloud();
        j.jenkins.clouds.add(cloud);
        assertFalse(cloud.isConfigReadOnly(), "precondition: a manually-configured cloud is not read-only");

        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        HtmlPage page = wc.goTo(cloud.getUrl() + "configure");
        String html = page.getWebResponse().getContentAsString();

        assertTrue(html.contains("proxmox-copy-template-button"),
                "Copy Template button should render for an editable cloud");
        assertTrue(html.contains("copy-template"),
                "copy-template adjunct should be loaded for an editable cloud");
        assertTrue(html.contains("Template Location"));
        assertTrue(html.contains("Agent Nodes"));
        assertTrue(html.contains("agent-nodes"));
        assertTrue(html.contains("cluster-topology"));
        assertTrue(html.contains("Single source template"));
        assertTrue(html.contains("Matching template on each agent node"));
        assertTrue(html.contains("proxmox-agent-node-summary"));
        assertTrue(html.contains("role=\"group\""));
    }

    @Test
    void copyTemplateControlHiddenInReadOnlyMode() throws Exception {
        ProxmoxCloud cloud = createTestCloud();
        cloud.setNoDelayProvisioning("true");
        cloud.setDestroyUnreferencedDisks("false");
        cloud.setConfigManaged(true);
        j.jenkins.clouds.add(cloud);
        ProxmoxCloudConfigSync.get().setAllowManualChanges(false);
        assertTrue(cloud.isConfigReadOnly(),
                "precondition: config-managed cloud with manual changes disabled is read-only");

        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        HtmlPage page = wc.goTo(cloud.getUrl() + "configure");
        String html = page.getWebResponse().getContentAsString();

        HtmlCheckBoxInput noDelay = page.querySelector("input[name='_.noDelayProvisioning']");
        assertTrue(noDelay.isDisabled());
        assertTrue(noDelay.isChecked());
        HtmlCheckBoxInput scan = page.querySelector("input[name='_.destroyUnreferencedDisks']");
        assertTrue(scan.isDisabled());
        assertFalse(scan.isChecked());
        assertFalse(html.contains("proxmox-copy-template-button"),
                "Copy Template control must not render in read-only mode");
        assertFalse(html.contains("proxmox-cluster-topology"),
                "Cluster topology inventory must not run in read-only mode");
        assertTrue(html.contains("Single source template"));
    }

    @Test
    void doCheckApiUrlRequiresAdminPermission() throws Exception {
        // doCheckApiUrl validates the cloud's API URL; gate it on ADMINISTER (issue #27).
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("reader"));
        ProxmoxCloud.DescriptorImpl d = j.jenkins.getDescriptorByType(ProxmoxCloud.DescriptorImpl.class);

        try (ACLContext ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
            assertEquals(FormValidation.Kind.OK, d.doCheckApiUrl("").kind);          // would normally error
            assertEquals(FormValidation.Kind.OK, d.doCheckApiUrl("not-a-url").kind); // would normally error
            assertEquals(FormValidation.Kind.OK, d.doCheckStartVmId(-1).kind);
            assertEquals(FormValidation.Kind.OK, d.doCheckOrphanCleanupGracePeriodSeconds(0).kind);
            assertEquals(FormValidation.Kind.OK, d.doCheckOrphanCleanupPeriodSeconds(0).kind);
        }
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            assertEquals(FormValidation.Kind.ERROR, d.doCheckApiUrl("").kind);
            assertEquals(FormValidation.Kind.ERROR, d.doCheckApiUrl("not-a-url").kind);
            assertEquals(FormValidation.Kind.ERROR, d.doCheckStartVmId(-1).kind);
            assertEquals(FormValidation.Kind.ERROR, d.doCheckOrphanCleanupGracePeriodSeconds(0).kind);
            assertEquals(FormValidation.Kind.ERROR, d.doCheckOrphanCleanupPeriodSeconds(0).kind);
        }
    }

    // --- descriptor connection test + form-validation checks ---

    private ProxmoxCloud.DescriptorImpl cloudDescriptor() {
        return j.jenkins.getDescriptorByType(ProxmoxCloud.DescriptorImpl.class);
    }

    private String registerProxmoxCreds() {
        SystemCredentialsProvider.getInstance().getCredentials().add(
                new ProxmoxTokenCredentialsImpl(CredentialsScope.GLOBAL, "proxmox-cred", "desc",
                        "user@pve!token", Secret.fromString("secret")));
        return "proxmox-cred";
    }

    private String apiUrl() {
        return "http://localhost:" + wireMock.getPort();
    }

    private void stubClusterStatus() {
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(okJson("{\"data\":["
                        + "{\"type\":\"cluster\",\"name\":\"test\",\"nodes\":2,\"quorate\":1},"
                        + "{\"type\":\"node\",\"name\":\"pve1\",\"online\":1,\"local\":1},"
                        + "{\"type\":\"node\",\"name\":\"pve2\",\"online\":0,\"local\":0}]}")));
    }

    @Test
    void doTestConnectionSucceeds() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version")).willReturn(okJson("{\"data\":{\"version\":\"8.2.4\"}}")));
        stubClusterStatus();
        FormValidation r = cloudDescriptor().doTestConnection(apiUrl(), cred, false);
        assertEquals(FormValidation.Kind.OK, r.kind);
        assertTrue(r.getMessage().contains("8.2.4"));
    }

    @Test
    void doTestConnectionRejectsTooOldVersion() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version")).willReturn(okJson("{\"data\":{\"version\":\"7.4\"}}")));
        assertEquals(FormValidation.Kind.ERROR, cloudDescriptor().doTestConnection(apiUrl(), cred, false).kind);
    }

    @Test
    void doTestConnectionWarnsOnNewerVersion() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version")).willReturn(okJson("{\"data\":{\"version\":\"10.1\"}}")));
        stubClusterStatus();
        assertEquals(FormValidation.Kind.WARNING, cloudDescriptor().doTestConnection(apiUrl(), cred, false).kind);
    }

    @Test
    void doTestConnectionOkWhenVersionUnparseable() {
        // parseMajorVersion returns 0 for a non-numeric version, so no min/max check fires.
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version")).willReturn(okJson("{\"data\":{\"version\":\"weird\"}}")));
        stubClusterStatus();
        assertEquals(FormValidation.Kind.OK, cloudDescriptor().doTestConnection(apiUrl(), cred, false).kind);
    }

    @Test
    void doTestConnectionWarnsWhenSysAuditIsMissing() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version"))
                .willReturn(okJson("{\"data\":{\"version\":\"9.2.2\"}}")));
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(aResponse().withStatus(403).withBody("permission check failed")));

        FormValidation result = cloudDescriptor().doTestConnection(apiUrl(), cred, false);

        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertTrue(result.getMessage().contains("Sys.Audit"));
        assertTrue(result.getMessage().contains("fixed-node provisioning remains available"));
    }

    @Test
    void doTestConnectionCombinesVersionAndSysAuditWarnings() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version"))
                .willReturn(okJson("{\"data\":{\"version\":\"10.1\"}}")));
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(aResponse().withStatus(403).withBody("permission check failed")));

        FormValidation result = cloudDescriptor().doTestConnection(apiUrl(), cred, false);

        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertTrue(result.getMessage().contains("tested with PVE 9"));
        assertTrue(result.getMessage().contains("Sys.Audit"));
    }

    @Test
    void doTestConnectionWarnsWhenTopologyIsUnavailable() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version"))
                .willReturn(okJson("{\"data\":{\"version\":\"9.2.2\"}}")));
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(aResponse().withStatus(500).withBody("boom")));

        FormValidation result = cloudDescriptor().doTestConnection(apiUrl(), cred, false);

        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertTrue(result.getMessage().contains("cluster topology could not be checked"));
    }

    @Test
    void doTestConnectionReportsAuthFailure() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version")).willReturn(aResponse().withStatus(401).withBody("no")));
        FormValidation r = cloudDescriptor().doTestConnection(apiUrl(), cred, false);
        assertEquals(FormValidation.Kind.ERROR, r.kind);
        assertTrue(r.getMessage().contains("user@pve!token"));
    }

    @Test
    void doTestConnectionReportsConnectionFailure() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/version")).willReturn(aResponse().withStatus(500).withBody("boom")));
        FormValidation r = cloudDescriptor().doTestConnection(apiUrl(), cred, false);
        assertEquals(FormValidation.Kind.ERROR, r.kind);
        assertTrue(r.getMessage().contains("Connection failed"));
    }

    @Test
    void doTestConnectionRequiresUrlAndCredentials() {
        ProxmoxCloud.DescriptorImpl d = cloudDescriptor();
        assertEquals(FormValidation.Kind.ERROR, d.doTestConnection("", "x", false).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doTestConnection("http://x", "", false).kind);
    }

    @Test
    void doTestConnectionReportsMissingCredential() {
        FormValidation r = cloudDescriptor().doTestConnection(apiUrl(), "nope", false);
        assertEquals(FormValidation.Kind.ERROR, r.kind);
        assertTrue(r.getMessage().contains("Credentials not found"));
    }

    @Test
    void clusterInventoryDetectsClusterAndMemberAvailability() {
        String cred = registerProxmoxCreds();
        stubClusterStatus();

        ProxmoxCloud.DescriptorImpl.ClusterInventory result =
                cloudDescriptor().clusterInventory(apiUrl(), cred, false);

        assertEquals(ProxmoxCloud.DescriptorImpl.ClusterInventoryState.CLUSTER, result.state());
        assertEquals(List.of("pve1", "pve2"),
                result.nodes().stream().map(
                        ProxmoxCloud.DescriptorImpl.ClusterInventoryNode::name).toList());
        assertTrue(result.nodes().get(0).online());
        assertFalse(result.nodes().get(1).online());
    }

    @Test
    void clusterInventoryKeepsOneNodeClusterDistinctFromStandalone() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(okJson("{\"data\":["
                        + "{\"type\":\"cluster\",\"name\":\"one\",\"nodes\":1,\"quorate\":1},"
                        + "{\"type\":\"node\",\"name\":\"pve1\",\"online\":1,\"local\":1}]}")));

        ProxmoxCloud.DescriptorImpl.ClusterInventory result =
                cloudDescriptor().clusterInventory(apiUrl(), cred, false);

        assertEquals(ProxmoxCloud.DescriptorImpl.ClusterInventoryState.CLUSTER, result.state());
        assertEquals(List.of("pve1"),
                result.nodes().stream().map(
                        ProxmoxCloud.DescriptorImpl.ClusterInventoryNode::name).toList());
    }

    @Test
    void clusterInventoryDetectsStandaloneLocalNode() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(okJson("{\"data\":["
                        + "{\"type\":\"node\",\"name\":\"clop\",\"online\":1,\"local\":1}]}")));

        ProxmoxCloud.DescriptorImpl.ClusterInventory result =
                cloudDescriptor().clusterInventory(apiUrl(), cred, false);

        assertEquals(ProxmoxCloud.DescriptorImpl.ClusterInventoryState.STANDALONE, result.state());
        assertEquals("clop", result.nodes().get(0).name());
    }

    @Test
    void clusterInventoryReportsMissingSysAuditWithoutDiscardingState() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(aResponse().withStatus(403).withBody("permission check failed")));

        ProxmoxCloud.DescriptorImpl.ClusterInventory result =
                cloudDescriptor().clusterInventory(apiUrl(), cred, false);

        assertEquals(
                ProxmoxCloud.DescriptorImpl.ClusterInventoryState.PERMISSION_MISSING,
                result.state());
        assertTrue(result.message().contains("Sys.Audit"));
        assertTrue(result.nodes().isEmpty());
    }

    @Test
    void clusterInventoryReportsAuthenticationAndMalformedResponsesAsUnavailable() {
        String cred = registerProxmoxCreds();
        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .willReturn(aResponse().withStatus(401).withBody("authentication failed")));

        ProxmoxCloud.DescriptorImpl.ClusterInventory authentication =
                cloudDescriptor().clusterInventory(apiUrl(), cred, false);

        assertEquals(
                ProxmoxCloud.DescriptorImpl.ClusterInventoryState.UNAVAILABLE,
                authentication.state());
        assertTrue(authentication.message().contains("authentication failed"));

        stubFor(get(urlEqualTo("/api2/json/cluster/status"))
                .atPriority(1)
                .willReturn(okJson("{\"data\":[]}")));
        ProxmoxCloud.DescriptorImpl.ClusterInventory malformed =
                cloudDescriptor().clusterInventory(apiUrl(), cred, false);
        assertEquals(
                ProxmoxCloud.DescriptorImpl.ClusterInventoryState.UNAVAILABLE,
                malformed.state());
        assertTrue(malformed.message().contains("no cluster status entries"));
    }

    @Test
    void clusterInventoryHandlesMissingConfigurationAndCredential() {
        ProxmoxCloud.DescriptorImpl descriptor = cloudDescriptor();

        assertEquals(
                ProxmoxCloud.DescriptorImpl.ClusterInventoryState.UNCONFIGURED,
                descriptor.clusterInventory("", "", false).state());
        ProxmoxCloud.DescriptorImpl.ClusterInventory missing =
                descriptor.clusterInventory(apiUrl(), "missing", false);
        assertEquals(ProxmoxCloud.DescriptorImpl.ClusterInventoryState.UNAVAILABLE, missing.state());
        assertTrue(missing.message().contains("credentials were not found"));
    }

    @Test
    void classifyClusterStatusRejectsAmbiguousStandaloneResponse() {
        assertThrows(ProxmoxException.class,
                () -> ProxmoxCloud.DescriptorImpl.classifyClusterStatus(List.of()));
    }

    @Test
    void clusterInventoryEndpointRequiresAdminPermission() throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("reader"));
        ProxmoxCloud.DescriptorImpl descriptor = cloudDescriptor();

        try (ACLContext ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
            assertThrows(AccessDeniedException.class,
                    () -> descriptor.doClusterInventory("", "", false));
        }
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            assertNotNull(descriptor.doClusterInventory("", "", false));
        }
    }

    @Test
    void doCheckStartVmIdEnforcesReservedRange() {
        ProxmoxCloud.DescriptorImpl d = cloudDescriptor();
        assertEquals(FormValidation.Kind.ERROR, d.doCheckStartVmId(-1).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckStartVmId(50).kind);
        assertEquals(FormValidation.Kind.OK, d.doCheckStartVmId(0).kind);
        assertEquals(FormValidation.Kind.OK, d.doCheckStartVmId(300).kind);
    }

    @Test
    void doCheckOrphanCleanupPeriodsEnforceMinimums() {
        ProxmoxCloud.DescriptorImpl d = cloudDescriptor();
        assertEquals(FormValidation.Kind.ERROR, d.doCheckOrphanCleanupGracePeriodSeconds(0).kind);
        assertEquals(FormValidation.Kind.OK, d.doCheckOrphanCleanupGracePeriodSeconds(1).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckOrphanCleanupPeriodSeconds(29).kind);
        assertEquals(FormValidation.Kind.OK, d.doCheckOrphanCleanupPeriodSeconds(30).kind);
    }

    @Test
    void doFillCredentialsIdItemsListsProxmoxCredential() {
        String cred = registerProxmoxCreds();
        ListBoxModel m = cloudDescriptor().doFillCredentialsIdItems();
        assertTrue(m.stream().anyMatch(o -> cred.equals(o.value)));
    }

    // --- doProvision / provisionForMinimum / warm-pool provisioning via WireMock ---

    private void stubProvisionSequence(int vmId) {
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid")).willReturn(okJson("{\"data\":\"" + vmId + "\"}")));
        stubFor(post(urlEqualTo("/api2/json/nodes/pve1/qemu/9000/clone"))
                .willReturn(okJson("{\"data\":\"UPID:clone\"}")));
        stubFor(get(urlPathMatching("/api2/json/nodes/pve1/tasks/.*/status"))
                .willReturn(okJson("{\"data\":{\"upid\":\"x\",\"status\":\"stopped\",\"exitstatus\":\"OK\"}}")));
        stubFor(post(urlEqualTo("/api2/json/nodes/pve1/qemu/" + vmId + "/status/start"))
                .willReturn(okJson("{\"data\":\"UPID:start\"}")));
        stubFor(put(urlPathMatching("/api2/json/nodes/pve1/qemu/.*/config"))
                .willReturn(okJson("{\"data\":null}")));
    }

    @Test
    void doProvisionRejectsUnknownTemplate() {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(new ProxmoxTemplate("known", "pve1", 9000, "linux", 1)));
        assertThrows(Exception.class, () -> cloud.doProvision("does-not-exist"));
    }

    @Test
    void doProvisionRejectsBlankTemplate() {
        assertThrows(Exception.class, () -> cloudPointingAtWireMock().doProvision(""));
    }

    @Test
    void doProvisionProvisionsAndRedirects() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(new ProxmoxTemplate("t", "pve1", 9000, "linux", 1)));
        // Deliberately not registered as a Jenkins cloud: the node still provisions and is added, and
        // the agent's async launch fails immediately on getCloud()==null without polling the API, so it
        // cannot pollute the shared WireMock request journal that other tests assert against.
        stubProvisionSequence(300);

        HttpResponse resp = cloud.doProvision("t");
        assertNotNull(resp);
        assertNotNull(j.jenkins.getNode("jenkins-agent-300"));
    }

    @Test
    void doProvisionRenamesCloudStatsActivityToAgentName() throws Exception {
        // Manual provisioning bypasses cloud-stats' CloudProvisioningListener (which performs the
        // rename on the NodeProvisioner path), so doProvision must call onComplete itself or the
        // Cloud Statistics page shows only template names for manually/warm-pool provisioned agents.
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(new ProxmoxTemplate("t2", "pve1", 9000, "linux", 1)));
        stubProvisionSequence(301);

        cloud.doProvision("t2");

        assertTrue(CloudStatistics.get().getActivities().stream()
                        .anyMatch(a -> "jenkins-agent-301".equals(a.getName())),
                "no cloud-stats activity carrying the agent name");
    }

    @Test
    void tagUpdateFailureReleasesReservationBeforeCleanup() {
        // Run reconciliation at the config call boundary on this same cloud instance.
        class ReconciledCloud extends ProxmoxCloud {
            ReconciledCloud() { super("test-cloud"); }

            private final ProxmoxClient client = new ProxmoxClient("http://localhost:" + wireMock.getPort(),
                    "test@pve!token", Secret.fromString("secret"), false) {
                @Override public String configureVm(String node, int vmId, VmConfig config) {
                    assertTrue(isVmIdReserved(vmId));
                    new ProxmoxOrphanCleanup().cleanupCloud(ReconciledCloud.this, j.jenkins);
                    verify(0, deleteRequestedFor(anyUrl()));
                    return super.configureVm(node, vmId, config);
                }
            };

            @Override public ProxmoxClient getClient() { return client; }
        }
        ProxmoxCloud cloud = new ReconciledCloud();
        ProxmoxTemplate template = new ProxmoxTemplate("t", "pve1", 9000, "linux", 1);
        template.setCloneTags("");
        cloud.setTemplates(List.of(template));
        stubProvisionSequence(300);
        stubFor(put(urlEqualTo("/api2/json/nodes/pve1/qemu/300/config"))
                .withRequestBody(equalTo("delete=tags"))
                .willReturn(aResponse().withStatus(403).withBody("registered tag denied")));

        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu"))
                .willReturn(okJson("{\"data\":[{\"vmid\":300,\"status\":\"stopped\"}]}")));
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/300/config"))
                .willReturn(okJson("{\"data\":{\"description\":\"jenkins-managed;cloud:test-cloud;template:t\","
                        + "\"tags\":\"source-only\"}}")));
        stubFor(post(urlEqualTo("/api2/json/nodes/pve1/qemu/300/status/stop"))
                .willReturn(okJson("{\"data\":\"UPID:stop\"}")));
        stubFor(delete(urlPathEqualTo("/api2/json/nodes/pve1/qemu/300"))
                .willReturn(okJson("{\"data\":\"UPID:destroy\"}")));
        Exception failure = assertThrows(Exception.class, () -> cloud.doProvision("t"));
        assertTrue(failure.getMessage().contains("VM 300 on pve1"));
        assertTrue(failure.getMessage().contains("registered tag denied"));
        assertFalse(cloud.isVmIdReserved(300));
        assertNull(j.jenkins.getNode("jenkins-agent-300"));
        verify(0, postRequestedFor(urlEqualTo("/api2/json/nodes/pve1/qemu/300/status/start")));
        new ProxmoxOrphanCleanup().cleanupCloud(cloud, j.jenkins);
        verify(1, deleteRequestedFor(urlPathEqualTo("/api2/json/nodes/pve1/qemu/300")));
    }

    @Test
    void doProvisionReportsProvisionFailure() {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        cloud.setTemplates(List.of(new ProxmoxTemplate("t", "pve1", 9000, "linux", 1)));
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid")).willReturn(okJson("{\"data\":\"300\"}")));
        stubFor(post(urlEqualTo("/api2/json/nodes/pve1/qemu/9000/clone"))
                .willReturn(aResponse().withStatus(500).withBody("boom")));
        // Clone fails -> the catch path runs onFailure and returns an error response (thrown).
        assertThrows(Exception.class, () -> cloud.doProvision("t"));
    }

    @Test
    void provisionForMinimumAddsNodes() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        ProxmoxTemplate template = new ProxmoxTemplate("t", "pve1", 9000, "linux", 1);
        cloud.setTemplates(List.of(template));
        // Not registered (see doProvisionProvisionsAndRedirects): keeps the async launch from hitting
        // WireMock so the shared request journal stays clean for the verify(0) tests.
        stubProvisionSequence(300);

        assertEquals(1, cloud.provisionForMinimum(template, 1));
        assertNotNull(j.jenkins.getNode("jenkins-agent-300"));
    }

    @Test
    void provisionForMinimumReportsFailureWhenCloneFails() {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        ProxmoxTemplate template = new ProxmoxTemplate("t", "pve1", 9000, "linux", 1);
        cloud.setTemplates(List.of(template));
        stubFor(get(urlEqualTo("/api2/json/cluster/nextid")).willReturn(okJson("{\"data\":\"300\"}")));
        stubFor(post(urlEqualTo("/api2/json/nodes/pve1/qemu/9000/clone"))
                .willReturn(aResponse().withStatus(500).withBody("boom")));
        // future.get() throws -> the onFailure branch runs, no node is added.
        assertEquals(0, cloud.provisionForMinimum(template, 1));
        assertNull(j.jenkins.getNode("jenkins-agent-300"));
    }

    @Test
    void completedBuildReplacesAnExhaustedWarmAgentOnce() throws Exception {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        j.jenkins.clouds.add(cloud);
        String remoteFs = j.jenkins.getRootDir().toPath().resolve("warm-agent").toString();
        ProxmoxAgent agent = new ProxmoxAgent("warm-agent", remoteFs, 2, Node.Mode.EXCLUSIVE, "linux",
                null, "test-cloud", "warm", "pve1", 301, 10, 1, null);
        agent.setLauncher(j.createComputerLauncher(null));
        j.jenkins.addNode(agent);
        agent.toComputer().connect(false).get(30, TimeUnit.SECONDS);

        stubProvisionSequence(302);
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/301/config"))
                .willReturn(okJson("{\"data\":{\"description\":\"jenkins-managed;cloud:test-cloud\"}}")));
        stubFor(post(urlEqualTo("/api2/json/nodes/pve1/qemu/301/status/shutdown"))
                .willReturn(okJson("{\"data\":\"UPID:shutdown\"}")));
        stubFor(delete(urlPathEqualTo("/api2/json/nodes/pve1/qemu/301"))
                .willReturn(okJson("{\"data\":\"UPID:destroy\"}")));
        ProxmoxTemplate template = new ProxmoxTemplate("warm", "pve1", 9000, "linux", 2);
        template.setInstanceMin(1);
        template.setInstanceCap(1);
        template.setIpConfig("ip=192.0.2.1/24");
        template.setStartupWaitSeconds(1);
        cloud.setTemplates(List.of(template));

        // Pin the job to this node so the queue cannot provision the replacement itself.
        var job = j.createFreeStyleProject();
        job.setAssignedLabel(agent.getSelfLabel());
        j.buildAndAssertSuccess(job);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (j.jenkins.getNode("jenkins-agent-302") == null && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertEquals(1, agent.getTotalUses());
        assertNull(j.jenkins.getNode("warm-agent"));
        assertNotNull(j.jenkins.getNode("jenkins-agent-302"));
        verify(1, deleteRequestedFor(urlPathEqualTo("/api2/json/nodes/pve1/qemu/301")));
        verify(1, postRequestedFor(urlEqualTo("/api2/json/nodes/pve1/qemu/9000/clone")));
    }

    @Test
    void checkForMinimumInstancesProvisionsTowardMinimum() {
        ProxmoxCloud cloud = cloudPointingAtWireMock();
        ProxmoxTemplate template = new ProxmoxTemplate("t", "pve1", 9000, "linux", 1);
        template.setInstanceMin(1);
        // checkForMinimumInstances iterates the registered clouds, so this cloud must be registered.
        // A static IP + 1s wait keeps the agent's async launch off WireMock (resolveIp returns the
        // static IP without an API call; waitForSsh fails fast against a black-hole address).
        template.setIpConfig("ip=192.0.2.1/24");
        template.setStartupWaitSeconds(1);
        cloud.setTemplates(List.of(template));
        j.jenkins.clouds.add(cloud);
        stubProvisionSequence(300);

        ProxmoxMinimumInstances.checkForMinimumInstances(); // runs synchronously on the calling thread
        assertNotNull(j.jenkins.getNode("jenkins-agent-300"));
    }

    private static void setOfflineCauseTimestamp(OfflineCause cause, long timestampMs) throws Exception {
        Field f = OfflineCause.class.getDeclaredField("timestamp");
        f.setAccessible(true);
        f.setLong(cause, timestampMs);
    }

    private ProxmoxAgent newAgent(String name, int vmId) throws Exception {
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 1, null, JavaDistribution.NONE, 0, null);
        return new ProxmoxAgent(name, "/home/jenkins", 1, Node.Mode.NORMAL, "linux",
                launcher, "test-cloud", "test-template", "pve1", vmId, 10, 0, null);
    }

    private ProxmoxCloud cloudPointingAtWireMock() {
        SystemCredentialsProvider.getInstance().getCredentials().add(
                new ProxmoxTokenCredentialsImpl(CredentialsScope.GLOBAL, "proxmox-cred", "desc",
                        "user@pve!token", Secret.fromString("secret")));
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setApiUrl("http://localhost:" + wireMock.getPort());
        cloud.setCredentialsId("proxmox-cred");
        return cloud;
    }

    private ProxmoxCloud createTestCloud() {
        ProxmoxTemplate template = new ProxmoxTemplate("test", "pve1", 100, "linux", 1);
        template.setCloneStrategy(CloneStrategy.FULL);
        template.setMode(Node.Mode.EXCLUSIVE);

        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setApiUrl("https://proxmox:8006");
        cloud.setTemplates(List.of(template));
        return cloud;
    }
}
