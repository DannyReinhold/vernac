"use strict";

const draft = document.querySelector("[data-draft]");
const saveForm = draft?.querySelector("form.draftAutosave");
const commitForm = draft?.querySelector("form.draftCommit");

if (saveForm && commitForm) {
    const field = saveForm.elements.namedItem("title") ?? saveForm.elements.namedItem("notes");
    const commitField = commitForm.elements.namedItem(field.name);
    const revision = saveForm.elements.namedItem("revision");
    const commitRevision = commitForm.elements.namedItem("revision");
    const status = draft.querySelector("[data-draft-status]");
    const reload = draft.querySelector("[data-draft-reload]");
    const endpoint = field.name === "title" ? draft.dataset.titleUrl : draft.dataset.notesUrl;
    let saved = field.value;
    let timer;
    let request;
    let blocked = false;
    let committing = false;
    let allowSubmit = false;

    function announce(message) {
        status.textContent = message;
        status.hidden = !message;
    }

    function stop(message) {
        blocked = true;
        reload.hidden = false;
        announce(message);
    }

    async function save() {
        const value = field.value;
        const expected = revision.value;
        const parameters = new URLSearchParams(new FormData(saveForm));
        announce("Saving draft…");
        try {
            const response = await fetch(endpoint, {
                method: "POST",
                body: parameters,
                redirect: "error",
                signal: AbortSignal.timeout(15000)
            });
            if (response.status === 409) {
                stop("This draft changed in another session. Open the current draft to continue.");
                return false;
            }
            if (response.status === 422) {
                announce("Draft not saved. Check the entered value.");
                return false;
            }
            if (!response.ok) throw new Error("Autosave failed");
            const receipt = new DOMParser().parseFromString(await response.text(), "text/html")
                .querySelector("[data-draft-revision]")?.dataset.draftRevision;
            if (!/^\d+$/.test(receipt ?? "") || BigInt(receipt) !== BigInt(expected) + 1n) {
                throw new Error("Invalid revision receipt");
            }
            revision.value = receipt;
            commitRevision.value = receipt;
            saved = value;
            announce("Draft saved.");
            return true;
        } catch {
            stop("Could not confirm the save. Open the current draft before continuing.");
            return false;
        }
    }

    async function flush() {
        while (!blocked) {
            if (!request) {
                if (field.value === saved) return true;
                request = save().finally(() => { request = undefined; });
            }
            if (!await request) return false;
        }
        return false;
    }

    function edited(source, mirror) {
        mirror.value = source.value;
        clearTimeout(timer);
        if (!blocked && !committing) timer = setTimeout(flush, 400);
    }

    field.addEventListener("input", () => edited(field, commitField));
    commitField.addEventListener("input", () => edited(commitField, field));

    for (const form of [saveForm, commitForm]) {
        form.addEventListener("submit", async event => {
            if (allowSubmit) return;
            event.preventDefault();
            if (blocked || committing) return;
            committing = true;
            clearTimeout(timer);
            try {
                if (form === saveForm || request) {
                    if (!await flush()) return;
                }
                if (form === saveForm) return;
                // Let the browser finish dispatching the original submit event.
                await new Promise(resolve => setTimeout(resolve, 0));
                if (blocked) return;
                allowSubmit = true;
                form.requestSubmit(event.submitter ?? undefined);
            } finally {
                allowSubmit = false;
                committing = false;
            }
        });
    }
}
