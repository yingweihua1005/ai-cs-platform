"""AT-WEB-108、AT-UI-07。仅访问本机真实服务，--profile 可复用上个版本的专用测试缓存。"""
import argparse
import os
from tempfile import TemporaryDirectory
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from playwright.sync_api import expect, sync_playwright

ORIGIN = "http://127.0.0.1:7070"


def check_cache():
    """旧包时间戳和失效标签都要取回内容，仅匹配当前内容的标签可返回 304。"""
    for path in ("/", "/index.html", "/login", "/changelog.html", "/diagnostics.html",
                 "/js/releases.js", "/js/diagnostics.js", "/css/app.css", "/css/diagnostics.css",
                 "/versions.html", "/js/versions.js", "/css/versions.css", "/js/version-content.js",
                 "/css/version-content.css"):
        url = ORIGIN + path
        with urlopen(Request(url, headers={"If-Modified-Since": "Fri, 01 Feb 1980 00:00:00 GMT"})) as response:
            tag = response.headers["ETag"]
            assert response.status == 200 and tag and not response.headers["Last-Modified"], path
            assert "no-cache" in response.headers["Cache-Control"], path
            data = response.read()
        with urlopen(Request(url, headers={"If-None-Match": '"previous"'})) as response:
            assert response.status == 200 and response.read() == data and data, path
        try:
            with urlopen(Request(url, headers={"If-None-Match": tag})):
                raise AssertionError(path)
        except HTTPError as result:
            assert result.code == 304 and result.headers["ETag"] == tag, path
            result.close()
    print("PASS 控制台 13 个路径的旧时间戳、失效标签、当前标签", flush=True)


def verify(page, options):
    """普通导航，不禁缓存。已登录的测试上下文须可直接升级。检查跨用户诊断及聊天隔离。"""
    errors = []
    page.on("pageerror", lambda error: errors.append(error.name))
    page.goto(ORIGIN + "/", wait_until="networkidle")
    if options.profile:
        # 首次从没有 Cache-Control 的旧版本迁移，模拟 Cmd+R，保留缓存和登录态。
        page.reload(wait_until="networkidle")
    if page.url.startswith(ORIGIN + "/login"):
        for name, field in (("TENANT_ID", "tenantId"), ("USERNAME", "username"), ("PASSWORD", "password")):
            if "AICS_E2E_" + name in os.environ:
                page.fill("#" + field, os.environ["AICS_E2E_" + name])
        page.click("#loginBtn")
        page.wait_for_url(ORIGIN + "/")
        page.wait_for_load_state("networkidle")
    expect(page.locator("#newSessionBtn")).to_be_in_viewport()
    expect(page.locator("#diagnosisBtn")).to_be_in_viewport()
    expect(page.locator(".session-item").first).to_be_visible()
    version = page.locator("#sidebarVer").inner_text()
    assert version.endswith(" · " + options.build), version
    page.click("#sidebarVer")
    expect(page.locator(".release.current .ver")).to_have_text(version)
    assert page.locator(".release").count() >= 5
    print("PASS 新建会话、历史、诊断、更新记录", version, flush=True)
    page.click("#backLink")
    page.click("#diagnosisBtn")
    expect(page.locator("nav .rec").first).to_be_visible(timeout=12000)
    page.fill("#keyword", "#" + str(options.peer_turn))
    page.click("#search .submit")
    expect(page.locator(".turnhead")).to_contain_text("轮次 #" + str(options.peer_turn), timeout=12000)
    expect(page.locator("#tree")).to_be_visible()
    owner = page.locator("nav .rec .owner").first.inner_text()
    assert owner
    expect(page.locator("#top .owner")).to_contain_text(owner)
    auth = {"Authorization": "Bearer " + page.evaluate("localStorage.getItem('aics_token')")}
    assert page.request.get(ORIGIN + "/api/turns/" + str(options.peer_turn), headers=auth).status == 404
    page.set_viewport_size({"width": 390, "height": 844})
    expect(page.locator("#top .owner")).to_be_visible()
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
    assert not errors, errors
    print("PASS 他人诊断可查，普通聊天隔离，390px 显示正常", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", help="仅用于本机联调的 Chrome 用户目录")
    parser.add_argument("--peer-turn", required=True, type=int, help="同租户其他用户的真实诊断轮次")
    parser.add_argument("--build", required=True, help="待验证制品的短提交号或构建时间")
    args = parser.parse_args()
    check_cache()
    with TemporaryDirectory() as folder, sync_playwright() as playwright:
        context = playwright.chromium.launch_persistent_context(
            args.profile or folder, headless=True, executable_path=os.getenv("AICS_CHROMIUM"))
        try:
            verify(context.new_page(), args)
        finally:
            context.close()
