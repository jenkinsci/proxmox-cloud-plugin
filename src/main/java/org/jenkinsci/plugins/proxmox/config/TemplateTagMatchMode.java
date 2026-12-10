package org.jenkinsci.plugins.proxmox.config;

public enum TemplateTagMatchMode {
    ALL("Match all tags"),
    ANY("Match any tag");

    private final String displayName;

    TemplateTagMatchMode(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
