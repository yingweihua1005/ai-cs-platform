"""AT-UI-09/10 只读浏览器验收。指定本机 AICS_TRACE_FIRST、AICS_TRACE_ACCOUNTS、
AICS_TRACE_REJECT（单次缺意图的知识选择）、AICS_TRACE_HIT（真实知识命中）。
可传 AICS_TRACE_NEW 核对升级后采集的结构字段。不会提交新问题或重放轮次。
"""
import json
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright


def verify(browser):
    host = os.environ["AICS_TRACE_FIRST"].rstrip("/")
    assert urlparse(host).hostname in ("127.0.0.1", "localhost")
    account = json.loads(os.environ["AICS_TRACE_ACCOUNTS"])[0]
    folder = Path("target/diagnostic-e2e")
    folder.mkdir(parents=True, exist_ok=True)
    page = browser.new_page(viewport={"width": 1440, "height": 960})
    page.context.grant_permissions(["clipboard-read", "clipboard-write"], origin=host)
    errors = []
    page.on("pageerror", lambda e: errors.append(type(e).__name__))
    page.goto(host + "/login")
    for name in ("tenantId", "username", "password"):
        page.locator("#" + name).fill(str(account[name]))
    page.click("#loginBtn")
    page.wait_for_selector("#diagnosisBtn")

    def display(key):
        page.goto(host + "/diagnostics.html?turn=" + str(int(os.environ[key])))
        page.wait_for_selector(".node", timeout=12000)

    display("AICS_TRACE_REJECT")
    alert = page.locator("#alert .incident")
    expect(alert).to_have_count(1)
    for text in ["ai-cs-platform", "意图与工具授权", "_intent", "search_knowledge", "未执行"]:
        expect(alert).to_contain_text(text)
    cause = page.locator(".node").filter(has=page.locator(".VALIDATE"))
    expect(cause.locator(".expand")).to_be_visible()
    expect(cause.locator(".io-out")).to_contain_text("MISSING_INTENT")
    expect(cause.locator(".io-in")).not_to_contain_text("检索词")
    expect(page.locator(".stats")).to_contain_text("调用被拦截")
    page.screenshot(path=folder / "node-failure.png")
    page.click(".fold")
    alert.get_by_role("button").first.press("Enter")
    expect(cause.locator(".line")).to_be_focused()
    expect(cause.locator(".io-in")).to_be_visible()
    cause.screenshot(path=folder / "node-validation.png")
    for width in (1440, 1024, 800, 390, 320):
        page.set_viewport_size({"width": width, "height": 960})
        assert page.locator("body").evaluate("el=>el.scrollWidth") <= width
        assert cause.locator(".expand").evaluate("el=>el.scrollWidth<=el.clientWidth")
        if width == 390:
            page.screenshot(path=folder / "node-mobile.png", full_page=True)
    print("AT-UI-09 failure, expanded cause, keyboard, 5 widths")
    page.set_viewport_size({"width": 1440, "height": 960})
    for key in ("AICS_TRACE_HIT", "AICS_TRACE_NEW"):
        if key not in os.environ:
            continue
        display(key)
        expect(page.locator(".incident")).to_have_count(0)
        page.click("#openAll")
        assert page.locator(".io-in:visible").count() == page.locator(".node").count()
        assert page.locator(".io-out:visible").count() == page.locator(".node").count()
        rag = page.locator(".node").filter(has=page.locator(".RAG")).first
        expect(rag.locator(".io-in")).to_contain_text("检索词")
        expect(rag.locator(".io-out")).to_contain_text("返回块数")
        rag.locator(".io-in button").first.click()
        copied = json.loads(page.evaluate("navigator.clipboard.readText()"))
        assert copied["检索词"] and "secret" not in str(copied).lower()
        rag.screenshot(path=folder / "node-rag.png")
        if key == "AICS_TRACE_NEW":
            http = page.locator(".node").filter(has=page.locator(".HTTP")).first
            expect(http.locator(".io-in")).to_contain_text("topK")
            expect(http.locator(".io-out")).to_contain_text("HTTP 状态码")
            expect(http.locator(".io-out")).to_contain_text("200")
            expect(page.locator(".node").filter(has=page.locator(".CHOICE")).first).to_contain_text("EXPLAIN")
            http.screenshot(path=folder / "node-http.png")
        for width in (320, 390, 800, 1024, 1440):
            page.set_viewport_size({"width": width, "height": 960})
            assert page.locator("body").evaluate("el=>el.scrollWidth") <= width
            assert page.locator(".expand").evaluate_all("els=>els.every(el=>el.scrollWidth<=el.clientWidth)")
        page.click("#closeAll")
        expect(page.locator(".expand:visible")).to_have_count(0)
        print("AT-UI-10 safe values, JSON clipboard, collapse", key)
    assert not errors, errors
    page.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        chrome = pw.chromium.launch(channel="chrome", headless=True)
        try:
            verify(chrome)
        finally:
            chrome.close()
