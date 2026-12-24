package org.jenkinsci.plugins.proxmox;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.TaskListener;
import hudson.plugins.sshslaves.SSHLauncher;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.OfflineCause;
import hudson.slaves.SlaveComputer;
import hudson.util.Secret;
import org.jenkinsci.plugins.proxmox.config.JavaDistribution;
import org.jenkinsci.plugins.proxmox.config.ProxmoxTokenCredentialsImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies a {@link ProxmoxAgent} survives a Jenkins restart (issue #2). Before the fix the agent
 * implemented {@code EphemeralNode} and was wiped on startup, so an in-flight pipeline could not
 * resume. The agent is reloaded from {@code $JENKINS_HOME/nodes/<name>/config.xml} with its
 * identity and use-count intact.
 */
class ProxmoxAgentRestartTest {

    @RegisterExtension
    static JenkinsSessionExtension session = new JenkinsSessionExtension();

    @RegisterExtension
    static WireMockExtension api = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @Test
    void agentSurvivesRestart() throws Throwable {
        session.then(r -> {
            ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 1, null, JavaDistribution.NONE, 0, null);
            ProxmoxAgent agent = new ProxmoxAgent("restart-agent", "/home/jenkins", 1, Node.Mode.NORMAL,
                    "linux", launcher, "test-cloud", "test-template", "pve1", 307, 10, 0, null);
            agent.incrementUses();
            agent.incrementUses();
            r.jenkins.addNode(agent);
            assertNotNull(r.jenkins.getNode("restart-agent"));
            // A controller restart during teardown must not leave a permanent claim on disk.
            assertTrue(agent.tryBeginTermination());
            r.jenkins.updateNode(agent);
        });

        session.then(r -> {
            Node node = r.jenkins.getNode("restart-agent");
            assertNotNull(node, "agent should survive restart (no longer EphemeralNode)");
            assertTrue(node instanceof ProxmoxAgent);
            ProxmoxAgent agent = (ProxmoxAgent) node;
            assertEquals(307, agent.getVmId());
            assertEquals("pve1", agent.getProxmoxNode());
            assertEquals("test-cloud", agent.getCloudName());
            assertEquals(2, agent.getTotalUses());
            assertTrue(agent.tryBeginTermination());
            agent.endTermination();
        });
    }

    @Test
    void savedAgentReconnectsAfterItsCloudAppears() throws Throwable {
        session.then(r -> {
            addAgent(r, "restart-agent", "late-cloud", 307);
            addAgent(r, "failed-agent", "late-cloud", 308);
            addAgent(r, "removed-agent", "late-cloud", 310);
        });

        session.then(r -> {
            ProxmoxComputer computer = computer(r, "restart-agent");
            ProxmoxComputer failing = computer(r, "failed-agent");
            ProxmoxComputer removed = computer(r, "removed-agent");
            awaitLaunchResult(computer, "Cloud late-cloud not found");
            awaitLaunchResult(failing, "Cloud late-cloud not found");
            awaitLaunchResult(removed, "Cloud late-cloud not found");
            assertEquals(307, computer.getVmId());
            assertEquals("pve1", computer.getProxmoxNode());

            addCloud(r, "other-cloud");
            checkRetention(computer);
            assertFalse(computer.isConnecting(), "a different cloud must not trigger a retry");

            stubAddress(307, "192.0.2.10");
            stubAddress(308, "192.0.2.20");
            computer.setTemporaryOfflineCause(new OfflineCause.UserCause(null, "maintenance"));
            ProxmoxRetentionStrategy removedStrategy = (ProxmoxRetentionStrategy) removed.getRetentionStrategy();
            r.jenkins.removeNode(removed.getNode());
            addCloud(r, "late-cloud");
            checkRetention(computer);
            assertFalse(computer.isConnecting(), "an operator hold must block the retry");
            assertNull(computer.getChannel());
            computer.setOfflineCause(new OfflineCause.UserCause(null, "operator disconnect"));
            computer.setTemporaryOfflineCause(null);
            checkRetention(computer);
            assertFalse(computer.isConnecting(), "an operator disconnect must block the retry");
            computer.setOfflineCause(new OfflineCause.LaunchFailed());

            Queue.withLock((Runnable) () -> removedStrategy.check(removed));
            assertFalse(removed.isConnecting(), "a removed node must not connect");

            checkRetention(computer);
            checkRetention(computer);
            awaitLaunchResult(computer, "agent launched");
            assertTrue(computer.isOnline(), "the saved computer should reconnect without a manual launch");
            assertEquals(307, computer.getVmId());
            api.verify(1, getRequestedFor(urlEqualTo(guestAgentPath(307))));

            computer.disconnect(new OfflineCause.UserCause(null, "operator disconnect")).get(10, TimeUnit.SECONDS);
            checkRetention(computer);
            assertFalse(computer.isConnecting());
            assertNull(computer.getChannel());
            api.verify(1, getRequestedFor(urlEqualTo(guestAgentPath(307))));

            checkRetention(failing);
            awaitLaunchResult(failing, "simulated SSH failure");
            checkRetention(failing);
            assertFalse(failing.isConnecting(), "an SSH failure must not trigger another retry");
            api.verify(1, getRequestedFor(urlEqualTo(guestAgentPath(308))));
        });
    }

    @Test
    void persistedOfflineHoldPreventsAutomaticStartupLaunch() throws Throwable {
        session.then(r -> {
            ProxmoxComputer computer = addAgent(r, "held-agent", "held-cloud", 309);
            awaitLaunchResult(computer, "Cloud held-cloud not found");
            computer.setTemporaryOfflineCause(new OfflineCause.UserCause(null, "maintenance"));
            addCloud(r, "held-cloud");
        });

        session.then(r -> {
            ProxmoxComputer computer = computer(r, "held-agent");
            assertNotNull(r.jenkins.getCloud("held-cloud"));
            assertTrue(computer.isTemporarilyOffline());
            assertTrue(computer.getTemporaryOfflineCauseReason().contains("maintenance"));
            checkRetention(computer);
            assertFalse(computer.isConnecting());
            assertNull(computer.getChannel());
            assertFalse(computer.getLog().contains("Querying guest agent"));

            stubAddress(309, "192.0.2.10");
            computer.setTemporaryOfflineCause(null);
            checkRetention(computer);
            awaitLaunchResult(computer, "agent launched");
            assertTrue(computer.isOnline());
            api.verify(1, getRequestedFor(urlEqualTo(guestAgentPath(309))));
        });
    }

    private static ProxmoxComputer addAgent(JenkinsRule r, String name, String cloudName, int vmId)
            throws Exception {
        String remoteFs = Path.of(r.jenkins.getRootDir().getPath(), "agent-work-dirs", name).toString();
        ProxmoxAgent agent = new ProxmoxAgent(name, remoteFs, 1, Node.Mode.NORMAL, "linux",
                new LocalProxmoxLauncher(r.createComputerLauncher(null)), cloudName, "test-template",
                "pve1", vmId, 10, 0, null);
        r.jenkins.addNode(agent);
        return computer(r, name);
    }

    private static ProxmoxComputer computer(JenkinsRule r, String name) {
        ProxmoxComputer computer = (ProxmoxComputer) r.jenkins.getComputer(name);
        assertNotNull(computer);
        return computer;
    }

    private static void addCloud(JenkinsRule r, String name) throws IOException {
        SystemCredentialsProvider provider = SystemCredentialsProvider.getInstance();
        if (provider.getCredentials().isEmpty()) {
            provider.getCredentials().add(
                    new ProxmoxTokenCredentialsImpl(CredentialsScope.GLOBAL, "proxmox-cred",
                            "Test credentials", "user@pve!token", Secret.fromString("secret")));
            provider.save();
        }
        ProxmoxCloud cloud = new ProxmoxCloud(name);
        cloud.setApiUrl(api.baseUrl());
        cloud.setCredentialsId("proxmox-cred");
        r.jenkins.clouds.add(cloud);
    }

    private static String guestAgentPath(int vmId) {
        return "/api2/json/nodes/pve1/qemu/" + vmId + "/agent/network-get-interfaces";
    }

    private static void stubAddress(int vmId, String ip) {
        api.stubFor(get(urlEqualTo(guestAgentPath(vmId))).willReturn(okJson("""
                {"data":{"result":[{"name":"eth0","ip-addresses":[
                    {"ip-address-type":"ipv4","ip-address":"%s"}
                ]}]}}
                """.formatted(ip))));
    }

    private static void checkRetention(ProxmoxComputer computer) {
        Queue.withLock((Runnable) () -> ((ProxmoxRetentionStrategy) computer.getRetentionStrategy()).check(computer));
    }

    private static void awaitLaunchResult(ProxmoxComputer computer, String logMessage) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (!computer.isConnecting() && computer.getLog().contains(logMessage)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Expected agent launch result: " + logMessage + "\n" + computer.getLog());
    }

    // Use the real IP discovery and launch handling, with a local remoting process in place of SSH.
    private static final class LocalProxmoxLauncher extends ProxmoxLauncher {
        private final ComputerLauncher localLauncher;

        LocalProxmoxLauncher(ComputerLauncher localLauncher) {
            super("unused", "java", "", 2, null, JavaDistribution.NONE, 0, null);
            this.localLauncher = localLauncher;
        }

        @Override
        void waitForSsh(String host, PrintStream log) {
            // The local launch does not use an SSH socket.
        }

        @Override
        void waitForSshReady(String host, PrintStream log) throws IOException {
            if ("192.0.2.20".equals(host)) {
                throw new IOException("simulated SSH failure");
            }
        }

        @Override
        SSHLauncher createDelegate(String host) {
            return new SSHLauncher(host, 22, "unused") {
                @Override
                public void launch(SlaveComputer computer, TaskListener listener)
                        throws InterruptedException {
                    try {
                        localLauncher.launch(computer, listener);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    if (computer.getChannel() != null) {
                        listener.getLogger().println("agent launched");
                    }
                }

                @Override
                public void afterDisconnect(SlaveComputer computer, TaskListener listener) {
                    localLauncher.afterDisconnect(computer, listener);
                }
            };
        }
    }
}
