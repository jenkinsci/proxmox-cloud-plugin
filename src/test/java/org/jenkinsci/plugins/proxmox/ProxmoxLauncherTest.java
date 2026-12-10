package org.jenkinsci.plugins.proxmox;

import hudson.plugins.sshslaves.SSHLauncher;
import org.jenkinsci.plugins.proxmox.config.JavaDistribution;
import org.jenkinsci.plugins.proxmox.config.WindowsLoginShell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that {@link ProxmoxLauncher} forwards the agent-process tunables (JVM options and java path)
 * onto the delegate {@link SSHLauncher}. The 3-arg SSHLauncher constructor the plugin uses does not
 * accept them, so they are applied via setters in {@code configureDelegate()}. These were bound from
 * the UI and the YAML config loader but previously dropped before reaching the launcher.
 */
class ProxmoxLauncherTest {

    private static ProxmoxLauncher launcher(String javaPath, String jvmOptions, JavaDistribution dist) {
        return new ProxmoxLauncher("ssh-cred", javaPath, jvmOptions, 60, null, dist, 21, null);
    }

    private static SSHLauncher delegate() {
        return new SSHLauncher("10.0.0.5", 22, "ssh-cred");
    }

    @Test
    void jvmOptionsAreForwarded() {
        SSHLauncher d = delegate();
        launcher("java", "-Xmx512m -Dfoo=bar", JavaDistribution.NONE).configureDelegate(d, "/home/jenkins");
        assertEquals("-Xmx512m -Dfoo=bar", d.getJvmOptions());
    }

    @Test
    void blankJvmOptionsAreNotForwarded() {
        SSHLauncher d = delegate();
        launcher("java", "   ", JavaDistribution.NONE).configureDelegate(d, "/home/jenkins");
        assertEquals("", d.getJvmOptions()); // SSHLauncher default when unset
    }

    @Test
    void jvmOptionsForwardedEvenWhenJdkAutoInstalled() {
        // JVM options configure the remoting JVM regardless of how java got onto the agent.
        SSHLauncher d = delegate();
        launcher("java", "-Xmx1g", JavaDistribution.OPENJDK).configureDelegate(d, "/home/jenkins");
        assertEquals("-Xmx1g", d.getJvmOptions());
    }

    @Test
    @SuppressWarnings("deprecation") // getJavaPath() is deprecated but is the only read accessor
    void customJavaPathForwardedWhenJdkNotAutoInstalled() {
        SSHLauncher d = delegate();
        launcher("/opt/jdk/bin/java", "", JavaDistribution.NONE).configureDelegate(d, "/home/jenkins");
        assertEquals("/opt/jdk/bin/java", d.getJavaPath());
    }

    @Test
    @SuppressWarnings("deprecation")
    void defaultJavaPathLeavesSshLauncherAutoDetection() {
        // The constructor normalises blank -> "java"; the default "java" must NOT pin the delegate,
        // so SSHLauncher keeps its own (richer) java auto-detection instead of "java" on the PATH.
        SSHLauncher d = delegate();
        launcher("java", "", JavaDistribution.NONE).configureDelegate(d, "/home/jenkins");
        assertEquals("", d.getJavaPath());
    }

    @Test
    @SuppressWarnings("deprecation")
    void customJavaPathIgnoredWhenJdkAutoInstalled() {
        // Java Path applies only when Java Distribution is NONE (per the field help): an auto-installed
        // JDK lands on the PATH, so a custom path must not override the freshly installed java.
        SSHLauncher d = delegate();
        launcher("/opt/jdk/bin/java", "", JavaDistribution.OPENJDK).configureDelegate(d, "/home/jenkins");
        assertEquals("", d.getJavaPath());
    }

    @Test
    void explicitPowershellWrapsStartCommand() {
        // An explicit PowerShell shell (no launch/probe) wraps the start command as cmd /c '<command>'.
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 60, null,
                JavaDistribution.NONE, 21, WindowsLoginShell.POWERSHELL);
        SSHLauncher d = launcher.createDelegate("10.0.0.5");
        launcher.configureDelegate(d, "D:\\Jenkins Agent");
        assertInstanceOf(PowerShellEnvironmentSSHLauncher.class, d);
        assertEquals("cmd /c '", d.getPrefixStartSlaveCmd());
        assertEquals("'", d.getSuffixStartSlaveCmd());
    }

    @ParameterizedTest
    @ValueSource(strings = {"D:\\", "D:\\Jenkins Agent", "c:/jenkins"})
    void explicitCmdSwitchesToConfiguredDrive(String root) throws Exception {
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 60, null,
                JavaDistribution.NONE, 21, WindowsLoginShell.CMD);
        launcher.setSshConnectionFactory((host, port) -> { throw new AssertionError("explicit shell must not probe"); });
        launcher.resolveLoginShell("10.0.0.5", System.out);
        SSHLauncher d = launcher.createDelegate("10.0.0.5");

        launcher.configureDelegate(d, root);

        assertEquals(SSHLauncher.class, d.getClass());
        assertEquals("cd /d " + root.substring(0, 2) + "\\ && ", d.getPrefixStartSlaveCmd());
        assertEquals(" -workDir . -jar-cache remoting/jarCache", d.getSuffixStartSlaveCmd());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"jenkins", "D:jenkins", "\\\\host\\share", "?:\\jenkins"})
    void explicitCmdWithoutAbsoluteDrivePathUsesDefaultCommand(String root) {
        ProxmoxLauncher launcher = new ProxmoxLauncher("ssh-cred", "java", "", 60, null,
                JavaDistribution.NONE, 21, WindowsLoginShell.CMD);
        SSHLauncher d = launcher.createDelegate("10.0.0.5");

        launcher.configureDelegate(d, root);

        assertEquals("", d.getPrefixStartSlaveCmd());
        assertEquals("", d.getSuffixStartSlaveCmd());
    }

    @Test
    void nullLoginShellDoesNotWrap() {
        // Linux agents pass a null shell -> no wrapper, leaving SSHLauncher's defaults.
        ProxmoxLauncher launcher = launcher("java", "", JavaDistribution.NONE);
        SSHLauncher d = launcher.createDelegate("10.0.0.5");
        launcher.configureDelegate(d, "D:\\Jenkins Agent");
        assertEquals(SSHLauncher.class, d.getClass());
        assertEquals("", d.getPrefixStartSlaveCmd()); // fixNull default when unset
        assertEquals("", d.getSuffixStartSlaveCmd());
    }

    // shortTitle keeps the cloud-stats attempts table on one line; the full trace is on the detail page.

    @Test
    void shortTitleKeepsConciseMessagesVerbatim() {
        // The launcher's own timeout messages are already short enough to render on one line.
        assertEquals("No IP for VM 303 within 60s",
                ProxmoxLauncher.shortTitle(new IOException("No IP for VM 303 within 60s")));
    }

    @Test
    void shortTitleTrimsLongMessagesAtWordBoundary() {
        String t = ProxmoxLauncher.shortTitle(new IOException(
                "SSH authentication failed for the agent while installing the JDK over the channel"));
        assertTrue(t.length() <= 39, "trimmed to one short line, was: " + t);
        assertTrue(t.endsWith("…"));
        assertFalse(t.substring(0, t.length() - 1).endsWith(" "), "no trailing space before the ellipsis");
    }

    @Test
    void shortTitleFallsBackToClassNameWhenNoMessage() {
        assertEquals("NullPointerException", ProxmoxLauncher.shortTitle(new NullPointerException()));
    }
}
