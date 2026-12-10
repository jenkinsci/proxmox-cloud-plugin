Behaviour.specify("input.proxmox-clone-tags", "proxmox-clone-tags", 0, function (input) {
    var checkbox = input.closest(".optionalBlock-container").querySelector(".optional-block-control");
    function update() {
        input.disabled = !checkbox.checked;
        // Jenkins builds its own form JSON. Exclude the entry entirely to preserve inheritance.
        input.closest(".jenkins-form-item").toggleAttribute("field-disabled", !checkbox.checked);
    }
    checkbox.addEventListener("change", update);
    update();
});
