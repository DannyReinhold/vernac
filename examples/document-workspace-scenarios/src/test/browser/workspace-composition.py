"""Compose two service processes and exercise isolated failure and recovery."""
import os
import sys

from playwright.sync_api import expect, sync_playwright


origin, draft_id, card_id = sys.argv[1:]
shell = f"{origin}/workspace/{draft_id}/{card_id}"
catalog_panel = f"{origin}/catalog/cards/{card_id}/panel"
draft_panel = f"{origin}/drafts/{draft_id}/panel"


def session(browser, name, **options):
    context = browser.new_context(**options)
    context.add_cookies([{"name": "fixture-session", "value": name, "url": origin}])
    return context.new_page()


with sync_playwright() as playwright:
    browser = playwright.chromium.launch(executable_path=os.environ.get("VERNAC_CHROMIUM"))
    editor = session(browser, "editor")
    editor.goto(shell)
    draft = editor.get_by_role("region", name="Draft")
    catalog = editor.get_by_role("region", name="Catalog")
    title = draft.locator("form.draftAutosave input[name=title]")
    expect(title).to_have_value("Draft from Documents")
    expect(catalog.get_by_text("<strong>Catalog summary</strong>", exact=True)).to_be_visible()
    assert catalog.locator("strong").count() == 0
    expect(catalog.get_by_text("Last indexed revision")).to_be_visible()
    assert editor.request.get(origin + "/catalog/cards/not-a-resource/panel").status == 404
    assert editor.request.post(catalog_panel).status == 404
    assert editor.request.post(f"{origin}/drafts/{draft_id}/title",
                               form={"revision": "1", "title": "Missing CSRF"}).status == 403
    assert editor.request.get(draft_panel).ok

    viewer = session(browser, "viewer")
    viewer.goto(shell)
    expect(viewer.get_by_role("region", name="Catalog").get_by_role("status")).to_have_text(
        "This part of the workspace is not available to you.")
    assert viewer.request.get(draft_panel).status == 403
    other = session(browser, "other-tenant")
    assert other.request.get(catalog_panel).status == 404
    assert other.request.get(draft_panel).status == 403

    assert editor.request.post(origin + "/__fixture/catalog/stop").ok
    catalog.get_by_role("button", name="Reload catalog").click()
    expect(catalog.get_by_role("status")).to_contain_text("could not be loaded")
    assert catalog.get_by_text("Catalog summary", exact=False).count() == 0
    expect(title).to_have_value("Draft from Documents")
    title.fill("Edited while Catalog was offline")
    draft.get_by_role("button", name="Save draft").click()
    expect(editor.locator("form.draftAutosave input[name=title]")).to_have_value(
        "Edited while Catalog was offline")
    editor.goto(shell)
    expect(catalog.get_by_role("status")).to_contain_text("could not be loaded")
    expect(title).to_have_value("Edited while Catalog was offline")

    assert editor.request.post(origin + "/__fixture/catalog/start").ok
    catalog.get_by_role("button", name="Reload catalog").click()
    expect(catalog.get_by_text("<strong>Catalog summary</strong>", exact=True)).to_be_visible()
    expect(title).to_have_value("Edited while Catalog was offline")

    manual = session(browser, "editor", java_script_enabled=False)
    manual.goto(shell)
    manual.get_by_role("link", name="Open catalog page").click()
    expect(manual.get_by_role("heading", name="Catalog card")).to_be_visible()
    browser.close()
