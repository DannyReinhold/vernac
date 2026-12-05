"""Exercise the actual generated MVC routes in Chromium."""
import os
import sys

from playwright.sync_api import expect, sync_playwright


with sync_playwright() as playwright:
    browser = playwright.chromium.launch(executable_path=os.environ.get("VERNAC_CHROMIUM"))
    editor = browser.new_page()
    stale = browser.new_page()
    url = sys.argv[1]
    manual = browser.new_page(java_script_enabled=False)
    manual.goto(url)
    manual.locator("form.draftAutosave input[name=title]").fill("Manual draft")
    manual.get_by_role("button", name="Save draft").click()
    expect(manual.locator("form.draftAutosave input[name=title]")).to_have_value("Manual draft")
    manual.close()
    editor.goto(url)
    stale.goto(url)
    field = editor.locator("form.draftAutosave input[name=title]")
    field.fill("Minutes")
    expect(editor.get_by_role("status")).to_have_text("Draft saved.")
    editor.reload()
    expect(field).to_have_value("Minutes")

    stale.locator("form.draftAutosave input[name=title]").fill("Stale edit")
    expect(stale.get_by_role("status")).to_contain_text("another session")
    expect(stale.get_by_role("link", name="Open current draft")).to_be_visible()
    stale.get_by_role("link", name="Open current draft").click()
    expect(stale.locator("form.draftAutosave input[name=title]")).to_have_value("Minutes")

    editor.get_by_role("button", name="Continue").click()
    notes = editor.locator("form.draftAutosave textarea[name=notes]")
    expect(notes).to_be_visible()

    # Hold the response in the browser after the server saves the first edit.
    pending = []
    editor.route("**/notes/autosave", lambda route: pending.append(route))
    with editor.expect_request("**/notes/autosave"):
        notes.fill("Working notes")
    expect(editor.get_by_role("status")).to_have_text("Saving draft…")
    notes.fill("Final notes")
    editor.get_by_role("button", name="Submit draft").evaluate("(button) => button.click()")
    assert len(pending) == 1
    with editor.expect_request("**/notes/autosave"):
        pending.pop(0).continue_()
    expect(editor.get_by_role("status")).to_have_text("Saving draft…")
    with editor.expect_request("**/submit") as submit:
        pending.pop(0).continue_()
    assert "notes=Final+notes" in submit.value.post_data
    expect(editor.get_by_text("Submitted", exact=True)).to_be_visible()
    expect(editor.get_by_text("Final notes", exact=True)).to_be_visible()
    browser.close()
