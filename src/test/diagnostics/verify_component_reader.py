"""AT-RV-25/26，真实浏览器验证。按顺序传入对照版本、所选版本、对照轮次、所选轮次。
选择可见的两版及其普通轮次，要求 focusTurns 有变化，所选版本有输入检查规则。
只读本机控制台，不记录正文、凭据或截图。
"""
import argparse
import json

from playwright.sync_api import sync_playwright

ORIGIN = 'http://127.0.0.1:7070'


def check_guard(view):
    """以同次响应保存的完整原文核对文案、规则顺序、筛选数量和展开后的表达式。"""
    view.locator('.vc-rule').first.wait_for()
    raw = view.locator('.vc-raw pre')
    assert not raw.is_visible()
    config = json.loads(raw.text_content())
    assert view.locator('.vc-message p').text_content() == config['blockText']
    rules = config['rules']
    assert view.locator('.vc-rule').count() == len(rules)
    for title, rule in zip(view.locator('.vc-rule>summary').all_text_contents(), rules):
        assert rule['description'] in title
    for action, label in [('BLOCK', '直接拦截'), ('SUSPICIOUS', '需要复核')]:
        matches = [rule for rule in rules if rule['action'] == action]
        if not matches:
            continue
        view.locator('.vc-filters').get_by_text(label).click()
        visible = view.locator('.vc-rule:visible')
        assert visible.count() == len(matches)
        visible.first.locator('summary').first.click()
        assert matches[0]['pattern'] in visible.first.locator('dd').all_text_contents()
    view.locator('.vc-raw summary').click()
    assert raw.is_visible()


def check_diff(view, source, before, after):
    """不假定数值大小或版本先后，逐侧核对路径与显示单位。"""
    view.locator('.vc-pair').first.wait_for()
    change = view.locator('.vc-change').filter(has_text='/focusTurns')
    assert '追问' in change.locator('h3').inner_text()
    values = []
    for index, number in enumerate((before, after)):
        assert change.locator('.vc-pair span').nth(index).inner_text() == f'{source} #{number}'
        side = view.locator('.vc-side').nth(index)
        side.locator('summary').first.click()
        values.append(json.loads(side.locator('.vc-raw pre').text_content())['focusTurns'])
        assert change.locator('.vc-pair b').nth(index).inner_text() == f'{values[-1]} 轮'
    assert values[0] != values[1]
    return values


def check(page, base, selected, first, second):
    """两处入口均走真实登录和只读查询，验证桌面、窄屏和反向比较。"""
    errors = []
    page.on('pageerror', lambda error: errors.append(type(error).__name__))
    page.goto(ORIGIN + '/login')
    page.locator('#loginBtn').click()
    page.locator('#catalogBtn').click()
    page.wait_for_url('**/versions.html*')
    page.goto(f'{ORIGIN}/versions.html#detail?id={selected}')
    dialog = page.locator('dialog')
    page.locator('tbody tr').filter(has_text='guard.input').get_by_text('查看内容').click()
    check_guard(dialog)
    page.set_viewport_size({'width': 390, 'height': 844})
    assert dialog.evaluate('d=>d.scrollWidth<=d.clientWidth+1')
    page.keyboard.press('Escape')
    pairs = []
    for a, b in [(base, selected), (selected, base)]:
        page.goto(f'{ORIGIN}/versions.html#compare?id={b}&base={a}')
        page.locator('tbody tr').filter(has_text='routing.policy').get_by_text('查看差异').click()
        pairs.append(check_diff(dialog, '版本', a, b))
        page.keyboard.press('Escape')
    assert pairs[0] == pairs[1][::-1]

    page.goto(ORIGIN + '/diagnostics.html')
    page.locator('#versionsOpen').click()
    page.locator('#versionTurn').fill(str(second))
    page.locator('#versionQuery .submit').click()
    # 调用证据也包含同名组件键，只在组件列表内定位。
    items = page.locator('#versionData>details:has(.rv-content)')
    guard = items.filter(has_text='guard.input')
    guard.locator('summary').first.click()
    guard.get_by_text('查看组件内容').click()
    check_guard(guard)
    assert dialog.evaluate('d=>d.scrollWidth<=d.clientWidth+1')
    page.locator('#versionAgainst').fill(str(first))
    page.locator('#versionQuery .submit').click()
    route = items.filter(has_text='routing.policy')
    route.get_by_text('查看内容差异').wait_for(state='attached')
    route.locator('summary').first.click()
    route.get_by_text('查看内容差异').click()
    assert check_diff(route, '轮次', first, second) == pairs[0]
    assert not errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('base', 'selected', 'first', 'second'):
        parser.add_argument(name, type=int)
    args = parser.parse_args()
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel='chrome', headless=True)
        try:
            check(browser.new_page(), args.base, args.selected, args.first, args.second)
            print('AT-RV-25/26 规则阅读和版本、轮次双入口对比通过')
        finally:
            browser.close()
