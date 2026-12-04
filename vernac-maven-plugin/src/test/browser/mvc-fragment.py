"""Verify actual htmx swaps against the generated MVC fixture."""
import os
import sys

from playwright.sync_api import expect, sync_playwright


with sync_playwright() as playwright:
    browser = playwright.chromium.launch(executable_path=os.environ.get("VERNAC_CHROMIUM"))
    page = browser.new_page()
    page.goto(sys.argv[1])
    for title, status in (("valid", 200), ("budget", 409)):
        page.locator("[name=title]").fill(title)
        with page.expect_response(lambda response: response.url.endswith("/submit-fragment")) as result:
            page.get_by_role("button", name="Save").click()
        response = result.value
        assert response.status == status
        assert response.request.headers.get("hx-request") == "true"
        panel = page.locator("#result section")
        expect(panel).to_have_count(1)
        expect(panel.locator("span")).to_have_text(title)
        expect(page.get_by_text("Full layout", exact=True)).to_have_count(0)
        expect(page.locator("#result")).not_to_contain_text("private-input")
        if status == 409:
            expect(panel).to_contain_text("No planning budget remains.")
    browser.close()
