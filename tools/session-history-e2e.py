"""AT-WEB-107。仅对本机真实服务运行，默认只读。--live 新建并关闭一条真实会话。"""
import argparse
import os
from urllib.parse import urlparse
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


def verify(page, options):
    """从登录页开始，核对分页、切换、刷新和另一个标签页的只读历史。"""
    origin = options.url.rstrip("/")
    errors = []
    posts = []
    page.on("pageerror", lambda error: errors.append(error.name))
    page.on("request", lambda request: posts.append(request.url)
            if request.method == "POST" and request.url == origin + "/api/turns" else None)
    page.goto(origin + "/login", wait_until="networkidle")
    for name, field in (("TENANT_ID", "tenantId"), ("USERNAME", "username"), ("PASSWORD", "password")):
        if "AICS_E2E_" + name in os.environ:
            page.fill("#" + field, os.environ["AICS_E2E_" + name])
    page.click("#loginBtn")
    page.wait_for_url(origin + "/")
    page.wait_for_load_state("networkidle")
    token = page.evaluate("localStorage.getItem('aics_token')")
    headers = {"Authorization": "Bearer " + token}

    def get(path, status=200):
        response = page.request.get(origin + "/api/session" + path, headers=headers)
        assert response.status == status, (path, response.status)
        if status == 200:
            assert "no-store" in response.headers["cache-control"]
        return response.json().get("data")

    assert page.request.get(origin + "/api/session").status == 401
    assert get("?page=0", 400) is None
    if options.foreign:
        assert get(f"/{options.foreign}/turns", 404) is None
    data = get("")
    items = data["items"]
    buttons = page.locator(".session-item")
    expect(buttons).to_have_count(len(items))
    if data["hasMore"]:
        assert len(items) == 20
        page.click("#moreSessions")
        items.extend(get("?page=2")["items"])
        expect(buttons).to_have_count(len(items))
    # 长列表滚动时新建入口仍应固定在品牌下方，不能跟随条目滚出视口。
    create = page.get_by_role("button", name="新建会话", exact=True)
    expect(create).to_be_in_viewport()
    position = create.bounding_box()
    page.locator(".nav").evaluate("nav => nav.scrollTop = nav.scrollHeight")
    expect(create).to_be_in_viewport()
    assert create.bounding_box() == position
    # 底部操作必须各占一行，防止全宽按钮被父容器的 overflow:hidden 裁掉。
    sidebar = page.locator("#sidebar").bounding_box()
    previous_bottom = position["y"] + position["height"]
    expect(page.locator("#logoutBtn")).to_be_in_viewport()
    for button in page.locator(".sidebar-foot button:visible").all():
        box = button.bounding_box()
        assert box["x"] >= sidebar["x"] and box["x"] + box["width"] <= sidebar["x"] + sidebar["width"]
        assert box["y"] >= previous_bottom
        previous_bottom = box["y"] + box["height"]
        assert previous_bottom <= sidebar["y"] + sidebar["height"]
    ids = [s["sessionId"] for s in items]
    assert len(ids) >= 2 and len(set(ids)) == len(ids)
    assert ids == buttons.evaluate_all("nodes => nodes.map(n=>n.dataset.session)")
    assert [s["lastActive"] for s in items] == sorted([s["lastActive"] for s in items], reverse=True)
    assert str(options.foreign) not in ids
    target = str(options.session) if options.session else ids[0]
    other = next(s for s in ids if s != target)

    def choose(key):
        page.locator(f'button[data-session="{key}"]').click()

    def check_history(key, rows):
        expect(page.locator("#sessionHint")).to_have_text("会话 #" + key)
        expect(page.locator(".msg.user .bubble")).to_have_count(len(rows))
        assert page.locator(".msg.user .bubble").all_text_contents() == [r["question"] for r in rows]
        for i, row in enumerate(rows):
            if row["status"] == "SUCCEEDED":
                assert page.locator(".msg.assistant .bubble").nth(i).text_content() == row["answer"]
            if row["status"] == "INTERRUPTED":
                assert not row.get("answer")

    latest = get(f"/{target}/turns")
    rows = latest["items"]
    choose(target)
    check_history(target, rows)
    if len(rows) > 1:
        earlier = get(f"/{target}/turns?before=" + rows[-1]["turnId"])["items"]
        assert earlier[-1] == rows[-2]
    if latest["hasMore"]:
        previous = get(f"/{target}/turns?before=" + rows[0]["turnId"])
        page.click("#olderMessages")
        check_history(target, previous["items"] + rows)
        assert int(previous["items"][-1]["turnId"]) < int(rows[0]["turnId"])
    choose(other)
    check_history(other, get(f"/{other}/turns")["items"])
    choose(target)
    page.reload(wait_until="networkidle")
    check_history(target, rows)
    if latest["status"] == "CLOSED":
        create.click()
        expect(page.locator("#sessionHint")).to_have_text("新会话")
        expect(page.locator("#messages")).to_be_empty()
        expect(page.locator("#question")).to_be_enabled()
        choose(target)
        check_history(target, rows)
    assert not posts
    print("PASS 列表、身份检查、切换、刷新", len(items), "会话，目标", target, len(rows), "轮", flush=True)
    if options.live:
        # 新开独立标签页，不触发旧会话的显式关闭。
        live = page.context.new_page()
        live.on("pageerror", lambda error: errors.append(error.name))
        live.on("request", lambda request: posts.append(request.url)
                if request.method == "POST" and request.url == origin + "/api/turns" else None)
        live.goto(origin, wait_until="networkidle")
        expect(live.locator("#sessionHint")).to_have_text("新会话")
        question = "你好，请用两句话介绍一下你可以提供的帮助。"
        live.fill("#question", question)
        with live.expect_response("**/api/turns") as accepted:
            live.click("#sendBtn")
        assert accepted.value.ok, accepted.value.status
        created = accepted.value.json()["data"]
        key = str(created["sessionId"])
        assert key not in ids
        live.wait_for_function("id => sessionStorage.aics_session === id", arg=key)
        with live.expect_response("**/session/" + key + "/turns") as recovered:
            live.reload()
        progress = recovered.value.json()["data"]["items"][-1]["status"]
        expect(live.locator("#sendBtn")).to_be_enabled(timeout=120000)
        result = get(f"/{key}/turns")["items"]
        assert len(result) == len(posts) == 1 and result[0]["status"] == "SUCCEEDED"
        assert result[0]["answer"] and live.locator(".assistant .bubble").text_content() == result[0]["answer"]
        expect(live.locator(".session-item").first).to_have_attribute("data-session", key)
        expect(live.locator(".session-item span").first).to_have_text(question)
        with live.expect_response("**/session/" + key + "/close") as closed:
            live.click("#newSessionBtn")
        assert closed.value.ok
        repeated = live.request.post(origin + f"/api/session/{key}/close", headers=headers)
        assert repeated.ok and repeated.json()["data"] is False
        expect(live.locator("#sessionHint")).to_have_text("新会话")
        expect(live.locator("#messages")).to_be_empty()
        live.locator(f'[data-session="{key}"]').click()
        expect(live.locator("#historyStatus")).to_contain_text("已关闭")
        expect(live.locator("#question")).to_be_disabled()
        assert live.locator(".assistant .bubble").text_content() == result[0]["answer"]
        assert page.request.post(origin + "/api/turns", headers=headers, data={
            "sessionId": key, "message": question, "idempotencyKey": "web-" + uuid4().hex}).status == 409
        assert len(get(f"/{key}/turns")["items"]) == 1
        check_history(target, rows)
        print("PASS 双标签、刷新恢复、新建、关闭只读", key, "刷新时", progress, "模型调用", result[0]["modelCalls"])
    assert not errors, errors


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:7070")
    parser.add_argument("--session", type=int, help="前两页中用于核对历史的会话编号")
    parser.add_argument("--foreign", type=int, help="已知不属于当前账号的会话编号")
    parser.add_argument("--live", action="store_true")
    args = parser.parse_args()
    if urlparse(args.url).hostname not in ("localhost", "127.0.0.1"):
        parser.error("仅支持本机测试服务")
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(headless=True, executable_path=os.getenv("AICS_CHROMIUM"))
        try:
            verify(browser.new_context().new_page(), args)
        finally:
            browser.close()
