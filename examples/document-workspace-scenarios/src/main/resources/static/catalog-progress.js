"use strict";

const pollingDeadline = Date.now() + 120_000;

function stopPolling(section, message) {
    // Deinitializing the poll target cancels htmx's timer.
    const manual = section.cloneNode(true);
    for (const name of ["hx-get", "hx-trigger", "hx-swap", "hx-sync", "hx-request"]) {
        manual.removeAttribute(name);
    }
    manual.querySelector("[role=status]").textContent = message;
    section.before(manual);
    htmx.remove(section);
}

document.addEventListener("htmx:beforeRequest", event => {
    const section = event.detail.elt;
    if (section.id === "catalog-progress" && Date.now() >= pollingDeadline) {
        event.preventDefault();
        stopPolling(section, "Automatic refresh paused. Check the current status manually.");
    }
});

document.addEventListener("htmx:afterRequest", event => {
    const section = event.detail.elt;
    if (section.id === "catalog-progress" && section.isConnected && !event.detail.successful) {
        stopPolling(section, "Live status is unavailable. Try a manual refresh.");
    }
});
