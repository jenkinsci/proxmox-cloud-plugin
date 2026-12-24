package org.jenkinsci.plugins.proxmox;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.jenkinsci.plugins.proxmox.api.ProxmoxClient;
import org.jenkinsci.plugins.proxmox.api.ProxmoxException;
import org.jenkinsci.plugins.proxmox.api.ProxmoxResourceNotFoundException;

/**
 * Helpers for safely destroying the VMs this plugin manages, shared by the per-agent teardown
 * ({@link ProxmoxAgent#_terminate}) and the periodic reconcile ({@link ProxmoxOrphanCleanup}).
 *
 * <p>VM ids are reused: Proxmox hands back the lowest free id, so a freed agent id can be re-cloned
 * immediately. A stale or duplicate terminate must therefore never destroy a VM by id alone, or it
 * could kill a newer agent's VM (or a manually-created VM) that happens to share the id. These
 * helpers gate destruction on the exact cloud name in the VM description and treat a
 * missing VM as already-destroyed so a double-terminate is a no-op rather than an error.
 */
final class ProxmoxVms {

    private static final String CLOUD_FIELD = ";cloud:";
    private static final String PREFIX = "jenkins-managed" + CLOUD_FIELD;
    private static final String TEMPLATE_FIELD = ";template:";

    private ProxmoxVms() {}

    static String managedDescription(String cloudName, String templateName) {
        String description = PREFIX + cloudName + TEMPLATE_FIELD + templateName;
        if (!matchesCloud(description, cloudName)) {
            throw new IllegalArgumentException(
                    "Cloud and template names must be nonblank and cannot contain line breaks, ;cloud: or ;template:");
        }
        return description;
    }

    /**
     * Accept the complete cloud-only or cloud-and-template marker. An unescaped field
     * delimiter makes ownership ambiguous, and a cloud name can be a prefix of another.
     */
    static boolean isManagedByCloud(JsonObject config, String cloudName) {
        if (config == null || !(config.get("description") instanceof JsonPrimitive value) || !value.isString()) {
            return false;
        }
        return matchesCloud(value.getAsString(), cloudName);
    }

    private static boolean matchesCloud(String description, String cloudName) {
        if (!description.startsWith(PREFIX) || description.contains("\n") || description.contains("\r")) {
            return false;
        }
        String fields = description.substring(PREFIX.length());
        if (fields.contains(CLOUD_FIELD)) {
            return false;
        }
        // Preserve empty fields. A third part means there are two possible template boundaries.
        String[] names = fields.split(TEMPLATE_FIELD, 3);
        return !names[0].isBlank() && names[0].equals(cloudName)
                && (names.length == 1 || (names.length == 2 && !names[1].isBlank()));
    }

    /**
     * Whether a Proxmox error means the VM is already gone, so destruction can be treated as done.
     * Covers both a clean 404 and the 500 Proxmox returns when destroying a VM whose config file no
     * longer exists ({@code Configuration file '.../NNN.conf' does not exist}). Pure and
     * package-private for unit testing.
     */
    static boolean isAlreadyGone(ProxmoxException e) {
        if (e instanceof ProxmoxResourceNotFoundException) {
            return true;
        }
        String message = e.getMessage();
        return message != null && message.contains("does not exist");
    }

    /**
     * Confirm a VM still belongs to this cloud before destroying it. Returns {@code false} (skip the
     * destroy) when the VM is gone or no longer carries this cloud's marker, e.g. its id has been
     * reused. Logging is left to the caller, which has the agent/node context.
     */
    static boolean confirmOwnedByCloud(ProxmoxClient client, String node, int vmId, String cloudName) {
        try {
            return isManagedByCloud(client.getVmConfig(node, vmId), cloudName);
        } catch (ProxmoxResourceNotFoundException e) {
            return false; // VM gone
        }
    }
}
