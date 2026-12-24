package org.jenkinsci.plugins.proxmox;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import hudson.util.Secret;
import org.jenkinsci.plugins.proxmox.api.ProxmoxClient;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.jenkinsci.plugins.proxmox.api.ProxmoxResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the VM-ownership and already-gone guards that keep a stale or duplicate terminate from
 * destroying a VM whose id has been reused, and that make a double-terminate a no-op (issues #16, #17).
 */
class ProxmoxVmsTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .configureStaticDsl(true)
            .build();

    private ProxmoxClient client;

    @BeforeEach
    void setUp() {
        client = new ProxmoxClient("http://localhost:" + wm.getPort(),
                "user@pve!token", Secret.fromString("secret"), false);
    }

    private static JsonObject configWithDescription(String description) {
        JsonObject config = new JsonObject();
        if (description != null) {
            config.addProperty("description", description);
        }
        return config;
    }

    // --- isManagedByCloud ---

    @Test
    void isManagedByCloud_trueWhenMarkerPresent() {
        assertEquals("jenkins-managed;cloud:pve01;template:linux", ProxmoxVms.managedDescription("pve01", "linux"));
        assertTrue(ProxmoxVms.isManagedByCloud(
                configWithDescription("jenkins-managed;cloud:pve01;template:linux"), "pve01"));
        assertTrue(ProxmoxVms.isManagedByCloud(configWithDescription("jenkins-managed;cloud:pve01"), "pve01"));
        assertTrue(ProxmoxVms.isManagedByCloud(
                configWithDescription("jenkins-managed;cloud:Build (A)+;template:JDK 21"), "Build (A)+"));
    }

    @Test
    void ownershipRequiresTheWholeCloudName() {
        JsonObject config = configWithDescription("jenkins-managed;cloud:build-east;template:linux");
        assertTrue(ProxmoxVms.isManagedByCloud(config, "build-east"));
        assertFalse(ProxmoxVms.isManagedByCloud(config, "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(config, "Build-east"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription("jenkins-managed;cloud:build2"), "build"));
    }

    @Test
    void namesCanContainPunctuationOutsideTheFieldDelimiters() {
        String description = ProxmoxVms.managedDescription("build;east", "linux;arm");
        assertEquals("jenkins-managed;cloud:build;east;template:linux;arm", description);
        JsonObject config = configWithDescription(description);
        assertTrue(ProxmoxVms.isManagedByCloud(config, "build;east"));
        assertFalse(ProxmoxVms.isManagedByCloud(config, "build"));
    }

    @Test
    void refusesToCreateAnAmbiguousOwnershipMarker() {
        assertThrows(IllegalArgumentException.class, () -> ProxmoxVms.managedDescription("build;template:east", "linux"));
        assertThrows(IllegalArgumentException.class, () -> ProxmoxVms.managedDescription("build", "linux;cloud:other"));
        assertThrows(IllegalArgumentException.class, () -> ProxmoxVms.managedDescription("build", "linux\rnotes"));
    }

    @Test
    void rejectsMalformedOrAmbiguousOwnership() {
        String marker = "jenkins-managed;cloud:build";
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription("notes " + marker), "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription(marker + ";template:  "), "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription(marker + ";template:"), "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription(marker + ";template:linux;cloud:other"), "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription(marker + ";template:linux\n" + marker), "build"));
        JsonObject ambiguous = configWithDescription(marker + ";template:east;template:linux");
        assertFalse(ProxmoxVms.isManagedByCloud(ambiguous, "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(ambiguous, "build;template:east"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription("jenkins-managed;cloud: "), " "));
    }

    @Test
    void rejectsNonStringDescription() {
        JsonObject config = new JsonObject();
        JsonArray array = new JsonArray();
        array.add("jenkins-managed;cloud:build");
        config.add("description", array);
        assertFalse(ProxmoxVms.isManagedByCloud(config, "build"));
        config.addProperty("description", 42);
        assertFalse(ProxmoxVms.isManagedByCloud(config, "build"));
        config.addProperty("description", (String) null);
        assertFalse(ProxmoxVms.isManagedByCloud(config, "build"));
        assertFalse(ProxmoxVms.isManagedByCloud(null, "build"));
    }

    @Test
    void isManagedByCloud_falseForDifferentCloud() {
        assertFalse(ProxmoxVms.isManagedByCloud(
                configWithDescription("jenkins-managed;cloud:other;template:linux"), "pve01"));
    }

    @Test
    void isManagedByCloud_falseForForeignOrMissingDescription() {
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription("some manual VM"), "pve01"));
        assertFalse(ProxmoxVms.isManagedByCloud(configWithDescription(null), "pve01"));
        assertFalse(ProxmoxVms.isManagedByCloud(new JsonObject(), "pve01"));
    }

    // --- isAlreadyGone ---

    @Test
    void isAlreadyGone_trueFor404() {
        assertTrue(ProxmoxVms.isAlreadyGone(new ProxmoxResourceNotFoundException("Resource not found")));
    }

    @Test
    void isAlreadyGone_trueForMissingConfigFile500() {
        // Proxmox returns a 500 (plain ProxmoxException) when destroying a VM whose config is gone.
        assertTrue(ProxmoxVms.isAlreadyGone(new ProxmoxException(
                "Proxmox API error (500): Configuration file 'nodes/clop/qemu-server/305.conf' does not exist")));
    }

    @Test
    void isAlreadyGone_falseForOtherErrors() {
        assertFalse(ProxmoxVms.isAlreadyGone(new ProxmoxException("Proxmox API error (500): out of disk space")));
    }

    // --- confirmOwnedByCloud (live config read) ---

    @Test
    void confirmOwnedByCloud_trueWhenMarkerMatches() {
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/300/config"))
                .willReturn(okJson("{\"data\":{\"description\":\"jenkins-managed;cloud:test-cloud\"}}")));
        assertTrue(ProxmoxVms.confirmOwnedByCloud(client, "pve1", 300, "test-cloud"));
    }

    @Test
    void confirmOwnedByCloud_falseWhenIdReusedByForeignVm() {
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/300/config"))
                .willReturn(okJson("{\"data\":{\"description\":\"a manual VM\"}}")));
        assertFalse(ProxmoxVms.confirmOwnedByCloud(client, "pve1", 300, "test-cloud"));
    }

    @Test
    void confirmOwnedByCloud_falseWhenVmGone() {
        stubFor(get(urlEqualTo("/api2/json/nodes/pve1/qemu/300/config"))
                .willReturn(aResponse().withStatus(404).withBody("{\"data\":null}")));
        assertFalse(ProxmoxVms.confirmOwnedByCloud(client, "pve1", 300, "test-cloud"));
    }
}
