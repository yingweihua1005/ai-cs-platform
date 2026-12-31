"""使用与 verify_live.py 相同的环境变量和 Playwright Chrome 验证真实对话。
先执行 verify_live.py，确保授权本人最近有一条包含两轮的会话。
可提供 AICS_TRACE_AMBIGUOUS 指向本人的真实多检索同号轮次，另验歧义候选跳转。
截图只写入本地构建目录，禁止提交。
"""
import json
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright


def verify(browser):
    base = os.environ["AICS_TRACE_FIRST"].rstrip("/")
    assert urlparse(base).hostname in {"127.0.0.1", "localhost"}
    account = json.loads(os.environ["AICS_TRACE_ACCOUNTS"])[0]
    folder = Path("target/diagnostic-e2e")
    folder.mkdir(parents=True, exist_ok=True)
    page = browser.new_page(viewport={"width": 1440, "height": 920})
    errors = []
    page.on("pageerror", lambda error: errors.append(type(error).__name__))
    page.on("response", lambda response: errors.append(response.status)
            if response.status >= 400 else None)
    page.goto(base + "/login")
    for field in ("tenantId", "username", "password"):
        page.locator("#" + field).fill(str(account[field]))
    page.click("#loginBtn")
    page.wait_for_selector("#diagnosisBtn")
    # AT-EV-08 同号不能默认跳到第一项。逐一跳转到独立检索分支，再把焦点交还原候选。
    ambiguous = os.getenv("AICS_TRACE_AMBIGUOUS")
    if ambiguous:
        chat_url = page.url
        page.goto(base + "/diagnostics.html?turn=" + str(int(ambiguous)))
        group = page.locator(".response .block").filter(has_text="多处同号").first
        expect(group).to_be_visible(timeout=15000)
        expect(page.locator("#alert")).to_contain_text("需复核")
        number = group.inner_text().split("]")[0] + "]"
        assert number not in page.locator(".response .citation").all_text_contents()
        candidates = group.locator("button")
        assert candidates.count() >= 2
        targets = set()
        for candidate in candidates.all():
            candidate.press("Enter")
            target = page.locator(".block:focus")
            expect(target).to_have_count(1)
            targets.add(target.get_attribute("id"))
            page.get_by_text("返回回答").press("Enter")
            expect(candidate).to_be_focused()
        assert len(targets) == candidates.count()
        print("AT-EV-08 AT-UI-05 ambiguous", ambiguous, len(targets))
        page.goto(chat_url)
        page.wait_for_selector("#question")
    page.fill("#question", "请只检索一次“退货政策”，根据知识库提供的依据和编号回答。")
    page.press("#question", "Enter")
    page.get_by_text("查看链路 →").first.click(timeout=85000)
    page.wait_for_selector(".node", timeout=12000)
    assert page.url.startswith(base + "/diagnostics.html?turn=")
    print("AT-UI-08 AT-UI-02", page.url, "nodes", page.locator(".node").count())

    # AT-UI-04 父子折叠和行详情互不影响。
    page.locator(".fold").first.press("Enter")
    expect(page.locator(".node:visible")).to_have_count(1)
    page.click("#openAll")
    assert page.locator(".expand:visible").count() == page.locator(".node").count()
    page.click("#closeAll")
    expect(page.locator(".expand:visible")).to_have_count(0)
    page.locator(".response summary").press("Enter")
    cite = page.locator(".response .citation").first
    expect(cite).to_be_visible()
    cite.press("Enter")
    expect(page.locator(".block:focus")).to_have_count(1)
    page.get_by_text("返回回答").press("Enter")
    expect(cite).to_be_focused()
    print("AT-UI-05", page.locator(".response .block").count(), "references")
    page.click("#closeAll")
    page.locator(".response summary").press("Enter")
    for width in (1440, 1024, 800, 390, 320):
        page.set_viewport_size({"width": width, "height": 920})
        page.screenshot(path=folder / f"panel-{width}.png")
        assert page.locator("body").evaluate("(el)=>el.scrollWidth") <= width
        assert page.locator("aside").is_visible() == (width >= 1024)
        if width < 1024:
            page.locator("#choose").press("Enter")
            expect(page.locator("aside")).to_be_visible()
            page.keyboard.press("Escape")
            expect(page.locator("#choose")).to_be_focused()
        print("AT-UI-06", width)
    page.locator(".line").first.press("Enter")
    expect(page.locator(".expand").first).to_be_visible()

    # AT-UI-01 选择已完成的双轮会话，键盘选择较早的一轮后回退。
    page.set_viewport_size({"width": 1440, "height": 920})
    page.locator(".rec").filter(has_text="2 轮").first.press("Enter")
    expect(page.locator(".round")).to_have_count(2)
    latest = page.url
    older = page.locator(".round").nth(1)
    previous = older.inner_text().split("　")[0]
    older.press("Enter")
    expect(page.locator(".turnhead")).to_contain_text(previous)
    print("AT-UI-01", previous)
    # 同一账号第二个客户端实际触发全局限流，验证回退时最多重试一次。
    other = page.request.post(base + "/api/auth/login", data=account)
    assert other.ok
    headers = {"Authorization": "Bearer " + other.json()["data"]["token"]}
    for _ in range(7):
        code = page.request.get(base + "/api/diagnostics/sessions", headers=headers).status
        if code == 429:
            break
        assert code == 200
    assert code == 429
    page.go_back()
    expect(page).to_have_url(latest)
    expect(page.locator(".round").first).to_have_attribute("aria-current", "true")
    assert errors in ([], [429]), errors
    print("AT-UI-03 other client throttled, back restored", errors.count(429), "retry")
    page.close()


if __name__ == "__main__":
    with sync_playwright() as playwright:
        chrome = playwright.chromium.launch(channel="chrome", headless=True)
        try:
            verify(chrome)
        finally:
            chrome.close()
