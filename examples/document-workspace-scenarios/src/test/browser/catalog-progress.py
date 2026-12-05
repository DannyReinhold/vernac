"""Follow durable catalog refresh progress through the generated MVC endpoints."""
import os
import sys

from playwright.sync_api import expect, sync_playwright


base = sys.argv[1]
start = base + "/catalog/refresh"


def start_operation(page):
    page.goto(start)
    page.get_by_role("button", name="Start catalog refresh").click()
    expect(page.get_by_role("status")).to_have_text("Refresh queued.")
    return page.url


with sync_playwright() as playwright:
    browser = playwright.chromium.launch(executable_path=os.environ.get("VERNAC_CHROMIUM"))
    editor = browser.new_page()
    observer = browser.new_page()
    status_url = start_operation(editor)
    assert editor.request.post(status_url, max_redirects=0).status == 303
    assert editor.request.get(status_url + "/progress", headers={"Fixture-Actor": "other"}).status == 404
    assert editor.request.get(status_url + "/progress", headers={"Fixture-Tenant": "other"}).status == 404
    observer.goto(status_url)
    expect(observer.get_by_role("status")).to_have_text("Refresh queued.")
    assert editor.request.post(base + "/fixture/worker").ok
    expect(editor.get_by_role("status")).to_have_text("Refresh running.")
    expect(observer.get_by_role("status")).to_have_text("Refresh running.")
    assert editor.request.post(base + "/fixture/release").ok
    expect(editor.get_by_role("status")).to_have_text("Catalog refreshed.")
    expect(observer.get_by_role("status")).to_have_text("Catalog refreshed.")
    assert editor.locator("#catalog-progress[hx-trigger]").count() == 0
    assert observer.locator("#catalog-progress[hx-trigger]").count() == 0
    manual = browser.new_page(java_script_enabled=False)
    manual.goto(status_url)
    manual.get_by_role("link", name="Refresh status").click()
    expect(manual.get_by_role("status")).to_have_text("Catalog refreshed.")
    manual.close()

    start_operation(editor)
    assert editor.request.post(base + "/fixture/fail").ok
    assert editor.request.post(base + "/fixture/worker").ok
    expect(editor.get_by_role("status")).to_have_text("Catalog refresh failed.")
    assert editor.locator("#catalog-progress[hx-trigger]").count() == 0

    start_operation(editor)
    assert editor.request.post(base + "/fixture/revoke").ok
    expect(editor.get_by_role("status")).to_have_text("Live status is unavailable. Try a manual refresh.")
    assert editor.locator("#catalog-progress[hx-trigger]").count() == 0
    browser.close()
