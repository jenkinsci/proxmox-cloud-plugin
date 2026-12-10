Behaviour.specify("input.proxmox-source-tags", "proxmox-source-tags", 0, function (input) {
    const chunk = input.closest(".repeated-chunk");
    if (!chunk) return;
    const mode = chunk.querySelector('select[name="templateTagMatchMode"]');
    const rule = mode.closest(".jenkins-form-item");
    const item = input.closest(".jenkins-form-item");
    const feedback = item.querySelector(".validation-error-area");
    const help = item.querySelector(".proxmox-tag-help");
    const meaning = rule.querySelector(".proxmox-match-help");
    const id = "proxmox-tags-" + Math.random().toString(36).slice(2);
    help.id = id + "-help";
    feedback.id = id + "-status";
    meaning.id = id + "-mode";
    input.setAttribute("aria-describedby", help.id + " " + feedback.id);
    mode.setAttribute("aria-describedby", meaning.id);
    feedback.setAttribute("aria-live", "polite");
    const dependencies = ["node", "templateLocation", "selectedTargetNodes", "templateTagMatchMode",
        "../apiUrl", "../credentialsId", "../ignoreSslErrors"];
    let generation = 0;
    function refresh(editing) {
        const current = ++generation;
        const tags = input.value.split(";").map(tag => tag.trim().toLowerCase());
        rule.hidden = new Set(tags.filter(Boolean)).size < 2;
        meaning.textContent = mode.value === "ANY" ? "Each source template needs at least one listed tag."
            : "Each source template must carry every listed tag.";
        let error = "";
        if (!input.value.trim()) error = "Enter at least one source template tag.";
        else if (tags.includes("") && !(editing && !tags[tags.length - 1] && tags.slice(0, -1).every(Boolean))) {
            error = "Enter a tag on each side of every semicolon.";
        }
        input.setAttribute("aria-invalid", String(Boolean(error)));
        updateValidationArea(feedback, error ? '<div class="error">' + error + '</div>' : "");
        if (editing || tags.includes("")) return;
        const params = qs(input).addThis();
        dependencies.forEach(name => params.nearBy(name));
        fetch(rootURL + "/descriptor/org.jenkinsci.plugins.proxmox.ProxmoxTemplate/checkSourceTags", {
            method: "POST", headers: crumb.wrap({}), body: new URLSearchParams(params.toString().slice(1))
        }).then(response => {
            if (!response.ok) throw new Error("Validation request failed");
            return response.text();
        }).then(html => {
            if (current === generation) updateValidationArea(feedback, html);
        }).catch(() => {
            if (current === generation) updateValidationArea(feedback, '<div class="warning">Source tag preview unavailable.</div>');
        });
    }
    input.addEventListener("input", () => refresh(true));
    input.addEventListener("blur", () => refresh(false));
    dependencies.forEach(name => {
        const dependency = findNearBy(input, name);
        if (dependency) dependency.addEventListener("change", () => refresh(false));
    });
    refresh(false);
});
