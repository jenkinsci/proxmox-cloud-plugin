package org.jenkinsci.plugins.proxmox.config;

public enum TemplateSelectionMode {
    STATIC_ID("Static template VM id"),
    NAME_REGEX("Newest template whose name matches a regex"),
    TAG("Newest template matching source tags");

    private final String displayName;

    TemplateSelectionMode(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
