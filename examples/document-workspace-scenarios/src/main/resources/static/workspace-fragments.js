"use strict";

for (const button of document.querySelectorAll("[data-workspace-load]")) {
    button.hidden = false;
}

document.addEventListener("htmx:beforeRequest", ({detail}) => {
    const button = detail.elt;
    const slot = button.closest("[data-workspace-slot]");
    if (!slot || !button.matches("[data-workspace-load]")) return;
    slot.setAttribute("aria-busy", "true");
    const status = slot.querySelector("[role=status]");
    status.hidden = false;
    status.textContent = "Loading…";
});

document.addEventListener("htmx:afterRequest", ({detail}) => {
    const button = detail.elt;
    const slot = button.closest("[data-workspace-slot]");
    if (!slot || !button.matches("[data-workspace-load]")) return;
    slot.removeAttribute("aria-busy");
    const status = slot.querySelector("[role=status]");
    status.hidden = detail.successful;
    if (detail.successful) return;

    // Remove old content when the permissions or availability may have changed.
    slot.querySelector(detail.elt.getAttribute("hx-target")).replaceChildren();
    status.textContent = [401, 403, 404].includes(detail.xhr.status)
        ? "This part of the workspace is not available to you."
        : "This part of the workspace could not be loaded. Try reloading it.";
});
