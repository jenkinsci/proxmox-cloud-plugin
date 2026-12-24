package org.jenkinsci.plugins.proxmox;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.TaskListener;
import hudson.slaves.JNLPLauncher;
import hudson.util.Secret;
import org.jenkinsci.plugins.proxmox.api.ProxmoxTaskFailedException;
import org.jenkinsci.plugins.proxmox.config.JavaDistribution;
import org.jenkinsci.plugins.proxmox.config.ProxmoxTokenCredentialsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the ownership-verified, idempotent VM teardown in {@link ProxmoxAgent#_terminate} (issue #17):
 * a stale or duplicate terminate must never destroy a VM whose id has been reused, and a VM that is
 * already gone must be treated as successfully destroyed rather than throwing.
 */
@WithJenkins
class ProxmoxAgentTerminateTest {

    private static final String VM = "/api2/json/nodes/pve1/qemu/305";
    private static final String PURGE = VM + "?purge=1";
    private static final String PURGE_AND_SCAN = PURGE + "&destroy-unreferenced-disks=1";
    private final CountDownLatch shutdownStarted = new CountDownLatch(1);
    private final CountDownLatch finishShutdown = new CountDownLatch(1);

    // Hold only the first shutdown response so a competing teardown can be detected immediately.
    private final ServeEventListener holdShutdown = new ServeEventListener() {
        @Override public String getName() { return "hold-shutdown"; }
        @Override public boolean applyGlobally() { return false; }

        @Override
        public void beforeResponseSent(ServeEvent event, Parameters parameters) {
            if (shutdownStarted.getCount() == 0) return;
            shutdownStarted.countDown();
            try {
                assertTrue(finishShutdown.await(30, TimeUnit.SECONDS), "shutdown was never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    };

    @RegisterExtension
    WireMockExtension wm = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().extensions(holdShutdown))
            .configureStaticDsl(true)
            .build();

    private JenkinsRule j;
    private ProxmoxCloud cloud;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        SystemCredentialsProvider.getInstance().getCredentials().add(
                new ProxmoxTokenCredentialsImpl(CredentialsScope.GLOBAL, "proxmox-cred", "desc",
                        "user@pve!token", Secret.fromString("secret")));
        cloud = new ProxmoxCloud("test-cloud");
        cloud.setApiUrl("http://localhost:" + wm.getPort());
        cloud.setCredentialsId("proxmox-cred");
        cloud.setOperationTimeout(60);
        j.jenkins.clouds.add(cloud);
    }

    private ProxmoxAgent newAgent(int vmId) throws Exception {
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 1, null, JavaDistribution.NONE, 0, null);
        String remoteFs = j.jenkins.getRootDir().toPath().resolve("agent-" + vmId).toString();
        return new ProxmoxAgent("jenkins-agent-" + vmId, remoteFs, 1, Node.Mode.NORMAL, "linux",
                launcher, "test-cloud", "test-template", "pve1", vmId, 10, 1, null);
    }

    private void stubTaskPolling() {
        stubFor(get(urlPathMatching("/api2/json/nodes/pve1/tasks/.*"))
                .willReturn(okJson("{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"OK\"}}")));
    }

    private void stubOwnedVm() {
        stubFor(get(urlEqualTo(VM + "/config"))
                .willReturn(okJson("{\"data\":{\"description\":\"jenkins-managed;cloud:test-cloud;template:linux\"}}")));
        stubFor(post(urlEqualTo(VM + "/status/shutdown"))
                .willReturn(okJson("{\"data\":\"UPID:pve1:shutdown\"}")));
        stubFor(delete(urlPathEqualTo(VM))
                .willReturn(okJson("{\"data\":\"UPID:pve1:destroy\"}")));
        stubTaskPolling();
    }

    private ProxmoxAgent registerAgent() throws Exception {
        ProxmoxAgent agent = newAgent(305);
        agent.setLauncher(new JNLPLauncher());
        j.jenkins.addNode(agent);
        return agent;
    }

    @Test
    void rbdListingFailureRequiresExplicitScanOptOut() throws Exception {
        stubOwnedVm();
        String error = "rbd error: rbd: listing images failed: (2) No such file or directory";
        stubFor(delete(urlEqualTo(PURGE_AND_SCAN)).willReturn(okJson("{\"data\":\"UPID:rbd\"}")));
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/tasks/UPID%3Arbd/status"))
                .willReturn(okJson("{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"" + error + "\"}}")));

        IOException failure = assertThrows(IOException.class, registerAgent()::terminate);
        assertEquals(error, assertInstanceOf(ProxmoxTaskFailedException.class, failure.getCause()).getExitStatus());
        verify(1, deleteRequestedFor(urlEqualTo(PURGE_AND_SCAN)));
        verify(1, deleteRequestedFor(urlPathEqualTo(VM))); // No automatic retry with weaker cleanup.

        cloud.setDestroyUnreferencedDisks("false");
        registerAgent().terminate();
        verify(1, deleteRequestedFor(urlEqualTo(PURGE)));
        verify(2, deleteRequestedFor(urlPathEqualTo(VM)));
    }

    @Test
    void failedShutdownStillFallsBackToOneStop() throws Exception {
        stubOwnedVm();
        stubFor(post(urlEqualTo(VM + "/status/shutdown")).willReturn(serverError()));
        stubFor(post(urlEqualTo(VM + "/status/stop")).willReturn(okJson("{\"data\":\"UPID:stop\"}")));
        ProxmoxAgent agent = registerAgent();

        agent.terminate();

        assertNull(j.jenkins.getNode(agent.getNodeName()));
        verify(1, postRequestedFor(urlEqualTo(VM + "/status/shutdown")));
        verify(1, postRequestedFor(urlEqualTo(VM + "/status/stop")));
        verify(1, deleteRequestedFor(urlPathEqualTo(VM)));
    }

    @Test
    void failedDestroyLeavesTheOrphanAvailableForRetry() throws Exception {
        stubOwnedVm();
        stubFor(delete(urlPathEqualTo(VM)).willReturn(serverError()));
        cloud.setDestroyUnreferencedDisks("false");
        cloud.setTemplates(List.of(new ProxmoxTemplate("test-template", "pve1", 9000, "linux", 1)));
        ProxmoxAgent agent = registerAgent();

        assertThrows(IOException.class, agent::terminate);
        assertNull(j.jenkins.getNode(agent.getNodeName()));
        verify(1, deleteRequestedFor(urlPathEqualTo(VM)));

        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu"))
                .willReturn(okJson("{\"data\":[{\"vmid\":305,\"status\":\"stopped\",\"template\":0}]}")));
        stubFor(post(urlEqualTo(VM + "/status/stop")).willReturn(okJson("{\"data\":\"UPID:stop\"}")));
        stubFor(delete(urlPathEqualTo(VM)).willReturn(okJson("{\"data\":\"UPID:retry\"}")));
        new ProxmoxOrphanCleanup().cleanupCloud(cloud, j.jenkins);
        verify(2, deleteRequestedFor(urlPathEqualTo(VM)));
        verify(2, deleteRequestedFor(urlEqualTo(PURGE)));
        verify(1, getRequestedFor(urlPathEqualTo("/api2/json/nodes/pve1/tasks/UPID%3Aretry/status")));
    }

    @Test
    void retentionCannotRemoveAnAgentBeingRecycled() throws Exception {
        raceTermination(false);
    }

    @Test
    void lateRecycleCannotRepeatRetentionTermination() throws Exception {
        raceTermination(true);
    }

    private void raceTermination(boolean retentionFirst) throws Exception {
        stubOwnedVm();
        stubFor(post(urlEqualTo(VM + "/status/shutdown"))
                .withServeEventListener(holdShutdown.getName(), Map.of())
                .willReturn(okJson("{\"data\":\"UPID:pve1:shutdown\"}")));
        ProxmoxAgent agent = newAgent(305);
        agent.setLauncher(j.createComputerLauncher(null));
        j.jenkins.addNode(agent);
        ProxmoxComputer computer = (ProxmoxComputer) agent.toComputer();
        computer.connect(false).get(30, TimeUnit.SECONDS);
        assertTrue(computer.isOnline() && computer.isIdle());
        agent.incrementUses();

        // The build listener calls terminate off the executor thread. Retention runs under
        // the queue lock, which Jenkins also needs to remove the node after _terminate.
        Callable<Void> recycle = () -> {
            agent.terminate();
            return null;
        };
        Callable<Void> retention = () -> {
            Queue.withLock((Runnable) () -> new ProxmoxRetentionStrategy().check(computer));
            return null;
        };
        var workers = Computer.threadPoolForRemoting;
        var first = workers.submit(retentionFirst ? retention : recycle);
        try {
            assertTrue(shutdownStarted.await(15, TimeUnit.SECONDS), "first shutdown did not start");
            workers.submit(retentionFirst ? recycle : retention).get(5, TimeUnit.SECONDS);
            assertSame(agent, j.jenkins.getNode(agent.getNodeName()), "premature node removal");
            verify(0, deleteRequestedFor(urlPathEqualTo(VM)));
        } finally {
            finishShutdown.countDown();
            first.get(15, TimeUnit.SECONDS);
        }
        assertNull(j.jenkins.getNode(agent.getNodeName()));

        // A delayed task can still hold the old instance after the ID and cloud marker are reused.
        ProxmoxAgent replacement = newAgent(305);
        replacement.setLauncher(new JNLPLauncher());
        j.jenkins.addNode(replacement);
        agent.terminate();
        assertSame(replacement, j.jenkins.getNode(agent.getNodeName()));
        verify(1, getRequestedFor(urlEqualTo(VM + "/config")));
        verify(1, postRequestedFor(urlEqualTo(VM + "/status/shutdown")));
        verify(0, postRequestedFor(urlEqualTo(VM + "/status/stop")));
        verify(1, deleteRequestedFor(urlPathEqualTo(VM)));
    }

    @Test
    void staleAgentLeavesVmOwnedByLongerCloudNameUntouched() throws Exception {
        stubOwnedVm();
        ProxmoxAgent stale = registerAgent();
        stubFor(get(urlEqualTo(VM + "/config")).willReturn(okJson("""
                {"data":{"description":"jenkins-managed;cloud:test-cloud-east;template:test-template"}}
                """)));

        stale.terminate();

        assertNull(j.jenkins.getNode(stale.getNodeName()));
        verify(1, getRequestedFor(urlEqualTo(VM + "/config")));
        verify(0, postRequestedFor(urlPathEqualTo(VM + "/status/shutdown")));
        verify(0, postRequestedFor(urlPathEqualTo(VM + "/status/stop")));
        verify(0, deleteRequestedFor(urlPathEqualTo(VM)));
    }

    @Test
    void skipsDestroyWhenVmIdHasBeenReused() throws Exception {
        cloud.setDestroyUnreferencedDisks("false");
        // The id now hosts a VM that is not ours -> must not be destroyed.
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/305/config"))
                .willReturn(okJson("{\"data\":{\"description\":\"someone else's VM\"}}")));

        newAgent(305)._terminate(TaskListener.NULL);

        verify(0, deleteRequestedFor(urlPathEqualTo("/api2/json/nodes/pve1/qemu/305")));
    }

    @Test
    void treatsAlreadyGoneVmAsDestroyed() throws Exception {
        cloud.setDestroyUnreferencedDisks("false");
        // A duplicate terminate finds the VM gone (404 on the config read) -> no-op, no exception.
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/305/config"))
                .willReturn(aResponse().withStatus(404).withBody("{\"data\":null}")));

        newAgent(305)._terminate(TaskListener.NULL); // must not throw

        verify(0, deleteRequestedFor(urlPathEqualTo("/api2/json/nodes/pve1/qemu/305")));
    }
}
