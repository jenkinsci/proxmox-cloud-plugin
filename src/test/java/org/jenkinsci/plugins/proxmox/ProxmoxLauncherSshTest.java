package org.jenkinsci.plugins.proxmox;

import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.plugins.sshslaves.SSHLauncher;
import hudson.slaves.SlaveComputer;
import hudson.util.Secret;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.jenkinsci.plugins.proxmox.config.JavaDistribution;
import org.jenkinsci.plugins.proxmox.config.ProxmoxTokenCredentialsImpl;
import org.jenkinsci.plugins.proxmox.config.WindowsLoginShell;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ProxmoxLauncher}'s launch internals. The Java auto-install goes through an
 * injectable {@link ProxmoxLauncher.SshConnectionFactory} seam so it can be exercised with a fake
 * instead of a live SSH server; IP resolution and the SSH reachability wait are exercised against
 * WireMock / a black-hole address.
 */
@WithJenkins
class ProxmoxLauncherSshTest {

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

    private static PrintStream nullLog() {
        return new PrintStream(OutputStream.nullOutputStream());
    }

    private static ProxmoxLauncher launcher(JavaDistribution dist) {
        return new ProxmoxLauncher("ssh-cred", "java", "", 1, null, dist, 21, null);
    }

    @Test
    void launchCreatesAndStartsDelegateAfterSshPreparation() throws Exception {
        String host = "192.0.2.10";
        List<String> steps = new ArrayList<>();
        SSHLauncher delegate = new SSHLauncher(host, 22, "ssh-cred") {
            @Override
            public void launch(SlaveComputer computer, TaskListener listener) {
                steps.add("launch");
            }
        };
        ProxmoxLauncher launcher = new ProxmoxLauncher(
                "ssh-cred", "java", "", 60, host, JavaDistribution.NONE, 21, null) {
            @Override
            void waitForSsh(String actualHost, PrintStream log) {
                assertEquals(host, actualHost);
                steps.add("tcp");
            }

            @Override
            void waitForSshReady(String actualHost, PrintStream log) {
                assertEquals(host, actualHost);
                steps.add("auth");
            }

            @Override
            SSHLauncher createDelegate(String actualHost) {
                assertEquals(host, actualHost);
                steps.add("create");
                return delegate;
            }
        };
        ProxmoxAgent agent = new ProxmoxAgent("launch-orchestration", "/home/jenkins", 1,
                Node.Mode.NORMAL, "linux", launcher, "test-cloud", "test-template", "pve1",
                370, 10, 0, null);
        ProxmoxComputer computer = new ProxmoxComputer(agent) {
            @Override
            public ProxmoxAgent getNode() {
                return agent;
            }
        };

        launcher.launch(computer, TaskListener.NULL);

        assertEquals(List.of("tcp", "auth", "create", "launch"), steps);
    }

    /** A fake SSH session that records nothing beyond the canned auth result and exit status. */
    private static ProxmoxLauncher.SshConnectionFactory fakeFactory(boolean authOk, int exitStatus) {
        return (host, port) -> new ProxmoxLauncher.SshConnection() {
            @Override
            public boolean authenticateWithPublicKey(String username, char[] privateKey) {
                return authOk;
            }

            @Override
            public boolean authenticateWithPassword(String username, String password) {
                return authOk;
            }

            @Override
            public ProxmoxLauncher.SshExecResult exec(String command, int timeoutSeconds) {
                return new ProxmoxLauncher.SshExecResult("openjdk version \"21.0.1\"", "", exitStatus);
            }

            @Override
            public void close() {
            }
        };
    }

    private void registerPasswordCredential() throws Exception {
        SystemCredentialsProvider.getInstance().getCredentials().add(
                new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "ssh-cred", "d", "ubuntu", "pw"));
    }

    // --- installJava via the injected SSH seam ---

    @Test
    void installJavaSucceedsWithPasswordAuth() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.OPENJDK);
        launcher.setSshConnectionFactory(fakeFactory(true, 0));
        launcher.installJava("1.2.3.4", nullLog()); // no exception => install + verify succeeded
    }

    private static class SetupConnection implements ProxmoxLauncher.SshConnection {
        final List<String> commands = new ArrayList<>();
        Integer checkStatus = 1;
        Integer initStatus = 0;
        String initOutput = "";
        int blockedStep;
        final AtomicInteger closes = new AtomicInteger();

        @Override public boolean authenticateWithPublicKey(String u, char[] k) { return true; }
        @Override public boolean authenticateWithPassword(String u, String p) { return true; }
        @Override public void close() { closes.incrementAndGet(); }

        @Override
        public ProxmoxLauncher.SshExecResult exec(String command, int timeout) throws InterruptedException {
            commands.add(command);
            if (blockedStep == commands.size()) Thread.sleep(60_000);
            Integer status = switch (commands.size()) {
                case 1 -> checkStatus;
                case 2 -> initStatus;
                default -> Integer.valueOf(0);
            };
            return new ProxmoxLauncher.SshExecResult(commands.size() == 2 ? initOutput : "", "", status);
        }
    }

    private String javaSetup(SetupConnection conn, long timeout, long interval) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        var exec = Executors.newSingleThreadExecutor();
        try (PrintStream log = new PrintStream(bytes)) {
            launcher(JavaDistribution.OPENJDK).runJavaSetup(conn, "package-install", log, exec, timeout, interval);
        } finally {
            exec.shutdownNow();
        }
        return bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void javaSetupReportsOnlyStagesActuallyRun() throws Exception {
        SetupConnection existing = new SetupConnection();
        existing.checkStatus = 0;
        String available = javaSetup(existing, 5000, 1000);
        assertTrue(available.contains("Checking for Java"));
        assertFalse(available.contains("Installing"));
        assertEquals(1, existing.commands.size());

        SetupConnection missing = new SetupConnection();
        String installs = javaSetup(missing, 5000, 1000);
        assertTrue(installs.contains("Waiting for cloud-init"));
        assertTrue(installs.contains("cloud-init finished."));
        assertTrue(installs.indexOf("Installing OpenJDK 21") > installs.indexOf("cloud-init finished."));
        assertTrue(missing.commands.get(1).contains("cloud-init status --wait"));
        assertTrue(missing.commands.get(2).contains("package-install"));

        SetupConnection warning = new SetupConnection();
        warning.initStatus = 2;
        warning.initOutput = """
                {"recoverable_errors":{"DEPRECATED":["Use users instead.","Use users instead."],"WARNING":["line\\nwrapped"]},
                 "errors":["module error"], "unrelated":"omit this field"}
                """;
        String log = javaSetup(warning, 5000, 1000);
        assertTrue(log.contains("exit status 2. Continuing"));
        assertEquals(1, log.lines().filter(line -> line.equals("[Proxmox] cloud-init DEPRECATED: Use users instead.")).count());
        assertTrue(log.contains("[Proxmox] cloud-init WARNING: line wrapped"));
        assertTrue(log.contains("[Proxmox] cloud-init ERROR: module error"));
        assertFalse(log.contains("omit this field"));
        assertEquals(3, warning.commands.size());
    }

    @Test
    void cloudInitDiagnosticsAreBestEffort() throws Exception {
        for (String output : List.of("", "invalid {", "{}", "{\"recoverable_errors\":{\"WARNING\":[null,\"\"],\"other\":null},\"errors\":[null,\" \"]}")) {
            SetupConnection warning = new SetupConnection();
            warning.initStatus = 2;
            warning.initOutput = output;
            String log = javaSetup(warning, 5000, 1000);
            assertTrue(log.contains("No cloud-init warning details available"));
            assertTrue(log.contains("Installing OpenJDK"));
        }
        SetupConnection unavailable = new SetupConnection();
        unavailable.initStatus = 127;
        assertFalse(javaSetup(unavailable, 5000, 1000).contains("warning details"));
    }

    @Test
    void missingSshExitStatusDoesNotStartPackages() {
        SetupConnection check = new SetupConnection();
        check.checkStatus = null;
        assertTrue(assertThrows(IOException.class, () -> javaSetup(check, 5000, 1000))
                .getMessage().contains("Java check"));
        SetupConnection wait = new SetupConnection();
        wait.initStatus = null;
        assertTrue(assertThrows(IOException.class, () -> javaSetup(wait, 5000, 1000))
                .getMessage().contains("cloud-init wait"));
        assertEquals(2, wait.commands.size());
    }

    @Test
    void javaSetupReportsActiveStageAndClosesOnDeadline() throws Exception {
        for (int blocked : List.of(2, 3)) {
            SetupConnection conn = new SetupConnection();
            conn.blockedStep = blocked;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            var exec = Executors.newSingleThreadExecutor();
            try (PrintStream log = new PrintStream(bytes)) {
                IOException failure = assertThrows(IOException.class, () -> launcher(JavaDistribution.OPENJDK)
                        .runJavaSetup(conn, "package-install", log, exec, 500, 50));
                String stage = blocked == 2 ? "waiting for cloud-init" : "installing OpenJDK 21";
                assertTrue(failure.getMessage().contains("while " + stage));
                assertEquals(blocked == 2, failure.getMessage().contains("has not started"));
                assertTrue(bytes.toString(java.nio.charset.StandardCharsets.UTF_8).contains("Still " + stage));
                assertEquals(blocked, conn.commands.size());
                assertEquals(1, conn.closes.get());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void installJavaUsesPublicKeyAuth() throws Exception {
        SystemCredentialsProvider.getInstance().getCredentials().add(new BasicSSHUserPrivateKey(
                CredentialsScope.GLOBAL, "ssh-cred", "ubuntu",
                new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource("a-private-key"), null, "d"));
        ProxmoxLauncher launcher = launcher(JavaDistribution.OPENJDK);
        boolean[] usedPublicKey = {false};
        launcher.setSshConnectionFactory((host, port) -> new ProxmoxLauncher.SshConnection() {
            @Override
            public boolean authenticateWithPublicKey(String username, char[] privateKey) {
                usedPublicKey[0] = true;
                return true;
            }

            @Override
            public boolean authenticateWithPassword(String username, String password) {
                return false;
            }

            @Override
            public ProxmoxLauncher.SshExecResult exec(String command, int timeoutSeconds) {
                return new ProxmoxLauncher.SshExecResult("ok", "", 0);
            }

            @Override
            public void close() {
            }
        });
        launcher.installJava("1.2.3.4", nullLog());
        assertTrue(usedPublicKey[0], "an SSH private-key credential must authenticate by public key");
    }

    @Test
    void installJavaThrowsOnAuthFailure() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.OPENJDK);
        launcher.setSshConnectionFactory(fakeFactory(false, 0));
        assertThrows(java.io.IOException.class, () -> launcher.installJava("1.2.3.4", nullLog()));
    }

    @Test
    void installJavaThrowsOnNonZeroExit() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.OPENJDK);
        launcher.setSshConnectionFactory(fakeFactory(true, 1));
        assertThrows(java.io.IOException.class, () -> launcher.installJava("1.2.3.4", nullLog()));
    }

    @Test
    void installJavaThrowsWhenCredentialMissing() {
        ProxmoxLauncher launcher = new ProxmoxLauncher("missing-cred", "java", "", 1, null, JavaDistribution.OPENJDK, 21, null);
        assertThrows(java.io.IOException.class, () -> launcher.installJava("1.2.3.4", nullLog()));
    }

    @Test
    void installJavaSkippedWhenDistributionNone() throws Exception {
        // NONE skips all credential/SSH work.
        launcher(JavaDistribution.NONE).installJava("1.2.3.4", nullLog());
    }

    // --- resolveIp ---

    private ProxmoxAgent agent(String name, int vmId) throws Exception {
        return new ProxmoxAgent(name, "/home/jenkins", 1, Node.Mode.NORMAL, "linux",
                launcher(JavaDistribution.NONE), "test-cloud", "test-template", "pve1", vmId, 10, 0, null);
    }

    private void registerCloudAtWireMock() {
        SystemCredentialsProvider.getInstance().getCredentials().add(
                new ProxmoxTokenCredentialsImpl(CredentialsScope.GLOBAL, "proxmox-cred", "d",
                        "user@pve!token", Secret.fromString("secret")));
        ProxmoxCloud cloud = new ProxmoxCloud("test-cloud");
        cloud.setApiUrl("http://localhost:" + wireMock.getPort());
        cloud.setCredentialsId("proxmox-cred");
        j.jenkins.clouds.add(cloud);
    }

    @Test
    void resolveIpReturnsStaticIpWithoutApi() throws Exception {
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 1, "10.9.9.9", JavaDistribution.NONE, 21, null);
        assertEquals("10.9.9.9", launcher.resolveIp(agent("a-static", 360), nullLog()));
        verify(0, anyRequestedFor(anyUrl())); // static IP path makes no API call
    }

    @Test
    void resolveIpQueriesGuestAgentForIpv4() throws Exception {
        registerCloudAtWireMock();
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/361/agent/network-get-interfaces"))
                .willReturn(okJson("{\"data\":{\"result\":["
                        + "{\"name\":\"lo\",\"ip-addresses\":[{\"ip-address-type\":\"ipv4\",\"ip-address\":\"127.0.0.1\"}]},"
                        + "{\"name\":\"eth0\",\"ip-addresses\":[{\"ip-address-type\":\"ipv4\",\"ip-address\":\"10.0.0.50\"}]}"
                        + "]}}")));
        assertEquals("10.0.0.50", launcher(JavaDistribution.NONE).resolveIp(agent("a-guest", 361), nullLog()));
    }

    @Test
    void resolveIpSkipsLinkLocalAndPicksRoutable() throws Exception {
        registerCloudAtWireMock();
        // The interface reports an APIPA 169.254 address before the routable DHCP lease; the
        // routable address must win even though the link-local one is listed first.
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/364/agent/network-get-interfaces"))
                .willReturn(okJson("{\"data\":{\"result\":["
                        + "{\"name\":\"eth0\",\"ip-addresses\":["
                        + "{\"ip-address-type\":\"ipv4\",\"ip-address\":\"169.254.182.26\"},"
                        + "{\"ip-address-type\":\"ipv4\",\"ip-address\":\"10.13.1.106\"}"
                        + "]}]}}")));
        assertEquals("10.13.1.106", launcher(JavaDistribution.NONE).resolveIp(agent("a-apipa", 364), nullLog()));
    }

    @Test
    void resolveIpSkipsLinkLocalOnlyAndTimesOut() throws Exception {
        registerCloudAtWireMock();
        // Only an APIPA address is reported (DHCP not yet complete): resolveIp must NOT return it,
        // so with only a link-local IP available it keeps polling and eventually times out.
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/365/agent/network-get-interfaces"))
                .willReturn(okJson("{\"data\":{\"result\":["
                        + "{\"name\":\"eth0\",\"ip-addresses\":["
                        + "{\"ip-address-type\":\"ipv4\",\"ip-address\":\"169.254.10.5\"}"
                        + "]}]}}")));
        assertThrows(ProxmoxException.class,
                () -> launcher(JavaDistribution.NONE).resolveIp(agent("a-apipa-only", 365), nullLog()));
    }

    @Test
    void resolveIpThrowsWhenCloudMissing() throws Exception {
        // The agent's cloud "test-cloud" is not registered, so resolveIp fails before any API call.
        assertThrows(ProxmoxException.class, () -> launcher(JavaDistribution.NONE).resolveIp(agent("a-nocloud", 362), nullLog()));
    }

    @Test
    void resolveIpTimesOutWhenNoUsableIp() throws Exception {
        registerCloudAtWireMock();
        // Only loopback is reported, so no usable IPv4 is ever found and resolveIp times out.
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/363/agent/network-get-interfaces"))
                .willReturn(okJson("{\"data\":{\"result\":["
                        + "{\"name\":\"lo\",\"ip-addresses\":[{\"ip-address-type\":\"ipv4\",\"ip-address\":\"127.0.0.1\"}]}"
                        + "]}}")));
        assertThrows(ProxmoxException.class, () -> launcher(JavaDistribution.NONE).resolveIp(agent("a-noip", 363), nullLog()));
    }

    // --- waitForSsh ---

    @Test
    void waitForSshThrowsWhenUnreachable() {
        // An unresolvable host fails the socket connect immediately; with a 1s budget the wait gives up.
        assertThrows(ProxmoxException.class,
                () -> launcher(JavaDistribution.NONE).waitForSsh("nonexistent.invalid.example", nullLog()));
    }

    // --- waitForSshReady ---

    @Test
    void waitForSshReadySucceedsOnFirstAttempt() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.NONE);
        launcher.setSshConnectionFactory(fakeFactory(true, 0));
        launcher.waitForSshReady("1.2.3.4", nullLog());
    }

    @Test
    void waitForSshReadyRetriesOnConnectionReset() throws Exception {
        registerPasswordCredential();
        // Needs budget > 2 s so the sleep between retries doesn't exhaust the deadline.
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 10, null, JavaDistribution.NONE, 21, null);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        launcher.setSshConnectionFactory((host, port) -> {
            if (calls.getAndIncrement() == 0) {
                throw new java.io.IOException("Connection reset");
            }
            return new ProxmoxLauncher.SshConnection() {
                @Override public boolean authenticateWithPublicKey(String u, char[] k) { return true; }
                @Override public boolean authenticateWithPassword(String u, String p) { return true; }
                @Override public ProxmoxLauncher.SshExecResult exec(String c, int t) { return new ProxmoxLauncher.SshExecResult("", "", 0); }
                @Override public void close() {}
            };
        });
        launcher.waitForSshReady("1.2.3.4", nullLog());
        assertEquals(2, calls.get(), "should have tried twice: first failed, second succeeded");
    }

    @Test
    void waitForSshReadyThrowsImmediatelyOnAuthRejected() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.NONE);
        launcher.setSshConnectionFactory(fakeFactory(false, 0));
        assertThrows(java.io.IOException.class,
                () -> launcher.waitForSshReady("1.2.3.4", nullLog()),
                "should fail immediately when auth is explicitly rejected, not retry until timeout");
    }

    @Test
    void waitForSshReadyThrowsWhenCredentialMissing() {
        ProxmoxLauncher launcher = new ProxmoxLauncher("missing-cred", "java", "", 1, null, JavaDistribution.NONE, 21, null);
        assertThrows(java.io.IOException.class, () -> launcher.waitForSshReady("1.2.3.4", nullLog()));
    }

    @Test
    void waitForSshReadyTimesOutWhenAlwaysConnectionReset() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.NONE);
        launcher.setSshConnectionFactory((host, port) -> { throw new java.io.IOException("Connection reset"); });
        assertThrows(ProxmoxException.class, () -> launcher.waitForSshReady("1.2.3.4", nullLog()));
    }

    @Test
    void waitForSshReadyBoundsAndForceClosesAHangingAuth() throws Exception {
        // A server that accepts the connection then stalls during auth (the Windows-first-boot case)
        // must NOT hang the launch: the attempt is force-closed past its timeout, retried, and the
        // wait gives up within the startup budget. startupWaitSeconds=1 => 1s per-attempt bound.
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.NONE);
        java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
        launcher.setSshConnectionFactory((host, port) -> new ProxmoxLauncher.SshConnection() {
            @Override public boolean authenticateWithPublicKey(String u, char[] k) throws java.io.IOException { return block(); }
            @Override public boolean authenticateWithPassword(String u, String p) throws java.io.IOException { return block(); }
            private boolean block() throws java.io.IOException {
                try {
                    Thread.sleep(10_000); // longer than the per-attempt bound; simulates a silent server
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("interrupted");
                }
                return true;
            }
            @Override public ProxmoxLauncher.SshExecResult exec(String c, int t) { return new ProxmoxLauncher.SshExecResult("", "", 0); }
            @Override public void close() { closes.incrementAndGet(); }
        });
        long start = System.currentTimeMillis();
        assertThrows(ProxmoxException.class, () -> launcher.waitForSshReady("1.2.3.4", nullLog()));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 8_000, "must give up within the startup budget, not block on the hung auth (was " + elapsed + "ms)");
        assertTrue(closes.get() >= 1, "a timed-out auth attempt must force-close the connection to unblock the worker");
    }

    @Test
    void installJavaAllowsCommandsLongerThanConnectTimeout() throws Exception {
        // Regression guard: the Java install command must get a generous timeout, NOT the 30s
        // connect/auth cap (attemptTimeoutMs). With startupWaitSeconds=1 the connect/auth cap is 1s;
        // an install command that runs ~1.5s (> that cap) must still succeed, because apt-get
        // legitimately takes far longer than the connect timeout. (The bounded-exec force-close on a
        // genuinely stuck command is covered by detectBoundsAndForceClosesAHangingProbe.)
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcher(JavaDistribution.OPENJDK); // startupWaitSeconds=1
        launcher.setSshConnectionFactory((host, port) -> new ProxmoxLauncher.SshConnection() {
            @Override public boolean authenticateWithPublicKey(String u, char[] k) { return true; }
            @Override public boolean authenticateWithPassword(String u, String p) { return true; }
            @Override public ProxmoxLauncher.SshExecResult exec(String c, int t) throws InterruptedException {
                if (c.startsWith("which java")) return new ProxmoxLauncher.SshExecResult("", "", 1);
                if (c.contains("apt-get install")) Thread.sleep(1_500);
                return new ProxmoxLauncher.SshExecResult("openjdk version \"21\"", "", 0);
            }
            @Override public void close() {}
        });
        launcher.installJava("1.2.3.4", nullLog()); // must not throw: install uses the generous timeout
    }

    // --- shell auto-detection (detectWindowsShell / resolveLoginShell) ---

    private static ProxmoxLauncher launcherAuto() {
        return new ProxmoxLauncher("ssh-cred", "java", "", 1, null, JavaDistribution.NONE, 21,
                WindowsLoginShell.AUTO);
    }

    /** A fake whose probe exec returns canned stdout/stderr/exit; auth always succeeds. */
    private static ProxmoxLauncher.SshConnectionFactory execFactory(String stdout, String stderr, int exit) {
        return (host, port) -> new ProxmoxLauncher.SshConnection() {
            @Override public boolean authenticateWithPublicKey(String u, char[] k) { return true; }
            @Override public boolean authenticateWithPassword(String u, String p) { return true; }
            @Override public ProxmoxLauncher.SshExecResult exec(String c, int t) {
                return new ProxmoxLauncher.SshExecResult(stdout, stderr, exit);
            }
            @Override public void close() {}
        };
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "unrelated stdout")
    void detectReturnsPowershellWhenTokenAbsent(String stdout) throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        launcher.setSshConnectionFactory(execFactory(stdout, "some error", 1));
        assertEquals(WindowsLoginShell.POWERSHELL, launcher.detectWindowsShell("1.2.3.4", nullLog()));
    }

    @Test
    void detectReturnsPowershellWhenTokenOnlyInStderr() throws Exception {
        // The load-bearing case: PS 5.x fails to parse the line and echoes the source (with the
        // token) to STDERR. Reading stdout only must keep this a POWERSHELL (wrap) decision.
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        launcher.setSshConnectionFactory(execFactory("",
                "The token '&&' is not a valid statement separator... + echo "
                        + ProxmoxLauncher.SHELL_PROBE_TOKEN + ":%ComSpec%", 1));
        assertEquals(WindowsLoginShell.POWERSHELL, launcher.detectWindowsShell("1.2.3.4", nullLog()));
    }

    @Test
    void detectUsesDefaultCommandOnIoException() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        launcher.setSshConnectionFactory((host, port) -> { throw new java.io.IOException("connect refused"); });
        assertNull(launcher.detectWindowsShell("1.2.3.4", nullLog()));
    }

    @Test
    void detectUsesDefaultCommandWhenCredentialMissing() throws Exception {
        ProxmoxLauncher launcher = new ProxmoxLauncher("missing-cred", "java", "", 1, null,
                JavaDistribution.NONE, 21, WindowsLoginShell.AUTO);
        assertNull(launcher.detectWindowsShell("1.2.3.4", nullLog()));
    }

    @Test
    void detectBoundsAndForceClosesAHangingProbe() throws Exception {
        // A stuck probe must not hang the launch: it is force-closed past the bound and uses the default command.
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
        launcher.setSshConnectionFactory((host, port) -> new ProxmoxLauncher.SshConnection() {
            @Override public boolean authenticateWithPublicKey(String u, char[] k) { return true; }
            @Override public boolean authenticateWithPassword(String u, String p) { return true; }
            @Override public ProxmoxLauncher.SshExecResult exec(String c, int t) throws InterruptedException {
                Thread.sleep(10_000);
                return new ProxmoxLauncher.SshExecResult("", "", 0);
            }
            @Override public void close() { closes.incrementAndGet(); }
        });
        long start = System.currentTimeMillis();
        assertNull(launcher.detectWindowsShell("1.2.3.4", nullLog()));
        assertTrue(System.currentTimeMillis() - start < 8_000, "detection must not hang on a stuck probe");
        assertTrue(closes.get() >= 1, "a timed-out probe must force-close the connection");
    }

    @Test
    void resolveLoginShellNullDoesNotWrap() throws Exception {
        // Linux agent (null shell): no probe, no wrapper.
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 1, null,
                JavaDistribution.NONE, 21, null);
        launcher.resolveLoginShell("1.2.3.4", nullLog());
        SSHLauncher d = new SSHLauncher("1.2.3.4", 22, "ssh-cred");
        launcher.configureDelegate(d, "D:\\Jenkins Agent");
        assertEquals("", d.getPrefixStartSlaveCmd());
        assertEquals("", d.getSuffixStartSlaveCmd());
    }

    @Test
    void resolveLoginShellExplicitSkipsProbe() throws Exception {
        // An explicit shell must NOT probe (the factory would fail the test if opened) and must wrap.
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 1, null,
                JavaDistribution.NONE, 21, WindowsLoginShell.POWERSHELL);
        launcher.setSshConnectionFactory((host, port) -> { throw new AssertionError("explicit shell must not probe"); });
        launcher.resolveLoginShell("1.2.3.4", nullLog());
        SSHLauncher d = new SSHLauncher("1.2.3.4", 22, "ssh-cred");
        launcher.configureDelegate(d, "D:\\Jenkins Agent");
        assertEquals("cmd /c '", d.getPrefixStartSlaveCmd());
        assertEquals("'", d.getSuffixStartSlaveCmd());
    }

    @Test
    void resolveLoginShellAutoThenWrapsWhenPowershellDetected() throws Exception {
        // Full AUTO path: probe detects PS 5.x -> the PowerShell-aware delegate reports the
        // environment correctly and wraps the agent start command.
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        launcher.setSshConnectionFactory(execFactory("",
                "parse error + echo " + ProxmoxLauncher.SHELL_PROBE_TOKEN + ":%ComSpec%", 1));
        launcher.resolveLoginShell("1.2.3.4", nullLog());
        SSHLauncher d = launcher.createDelegate("1.2.3.4");
        launcher.configureDelegate(d, "D:\\Jenkins Agent");
        assertInstanceOf(PowerShellEnvironmentSSHLauncher.class, d);
        assertEquals("cmd /c '", d.getPrefixStartSlaveCmd());
        assertEquals("'", d.getSuffixStartSlaveCmd());
    }

    @ParameterizedTest
    @ValueSource(strings = {"D:\\", "D:\\Jenkins Agent"})
    void autoDetectSwitchesDriveWhenCmdExpandsComSpec(String root) throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        launcher.setSshConnectionFactory(execFactory(
                "probe\r\n" + ProxmoxLauncher.SHELL_PROBE_TOKEN + ":C:\\Windows\\System32\\cmd.exe\r\n", "", 0));
        launcher.resolveLoginShell("1.2.3.4", nullLog());

        SSHLauncher d = launcher.createDelegate("1.2.3.4");
        launcher.configureDelegate(d, root);

        assertEquals(SSHLauncher.class, d.getClass());
        assertEquals("cd /d D:\\ && ", d.getPrefixStartSlaveCmd());
        assertEquals(" -workDir . -jar-cache remoting/jarCache", d.getSuffixStartSlaveCmd());
    }

    @Test
    void autoDetectLeavesPowerShell7CommandUnwrapped() throws Exception {
        registerPasswordCredential();
        ProxmoxLauncher launcher = launcherAuto();
        launcher.setSshConnectionFactory(execFactory(
                "probe\r\n" + ProxmoxLauncher.SHELL_PROBE_TOKEN + ":%ComSpec%\r\n", "", 0));
        launcher.resolveLoginShell("1.2.3.4", nullLog());

        SSHLauncher d = launcher.createDelegate("1.2.3.4");
        launcher.configureDelegate(d, "D:\\Jenkins Agent");

        assertEquals(SSHLauncher.class, d.getClass());
        assertEquals("", d.getPrefixStartSlaveCmd());
        assertEquals("", d.getSuffixStartSlaveCmd());
    }
}
