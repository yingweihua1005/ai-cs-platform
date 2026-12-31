"""AT-UI-11/12、AT-DQ-07。只读本机已授权账号的真实轮次，不打印或保存报文。
AICS_TRACE_HIT 与 AICS_TRACE_FOLLOW 为同一新会话的积分检索和追问。
AICS_TRACE_REVIEW 为触发旁路复核的轮次，AICS_TRACE_REJECT 为升级前的轮次。
"""
import json
import os
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright


def verify(browser):
    host = os.environ['AICS_TRACE_FIRST'].rstrip('/')
    assert urlparse(host).hostname in ('127.0.0.1', 'localhost')
    account = json.loads(os.environ['AICS_TRACE_ACCOUNTS'])[0]
    page = browser.new_page(viewport={'width': 1440, 'height': 960})
    errors = []
    page.on("pageerror", lambda e: errors.append(type(e).__name__))
    page.goto(host + '/login')
    for name in ('tenantId', 'username', 'password'):
        page.locator('#' + name).fill(str(account[name]))
    page.click('#loginBtn')
    page.wait_for_selector('#diagnosisBtn')
    seen = []

    def response(r):
        if '/models/' in r.url and r.status == 200:
            seen.append(r)

    page.on('response', response)

    def display(key):
        turn = str(int(os.environ['AICS_TRACE_' + key]))
        page.goto(host + '/diagnostics.html?turn=' + turn)
        page.wait_for_selector('.node', timeout=12000)
        assert not page.locator('.wire pre').count()
        return turn

    def nodes(kind):
        return page.locator('.node').filter(has=page.locator('.type.' + kind))

    def open_call(row):
        row.locator('.line').click()
        row.locator('.wire-out pre').wait_for(timeout=12000)
        inputs = json.loads(row.locator('.wire-in pre').text_content())
        result = json.loads(row.locator('.wire-out pre').text_content())
        assert 'no-store' in seen[-1].headers.get('cache-control', '')
        attempt, = seen[-1].json()['data']
        assert inputs == attempt['messages'] and result == attempt['output']
        assert 'reasoning_content' not in str(attempt) and 'Bearer ' not in str(attempt)
        assert inputs[0]['role'] == 'system' and inputs[0]['content']
        assert result['message']['role'] == 'assistant'
        assert row.locator('.wire button').count() == 2
        assert not row.locator('.wire script,.wire img').count()
        return inputs, result

    display('REJECT')
    nodes('MODEL').first.locator('.line').click()
    page.wait_for_selector('.wire:text("未采集原文")', timeout=12000)
    assert not page.locator('.wire pre').count()
    print('PASS old node without backfill')
    display('HIT')
    assert nodes('MODEL').count() == 2
    first = nodes('MODEL').first
    request, selection = open_call(first)
    assert any(m['role'] == 'user' and '<user_input>' in m['content'] and '积分' in m['content'] for m in request)
    assert selection['finish_reason'] == 'tool_calls'
    call, = selection['message']['tool_calls']
    assert call['function']['name'] == 'search_knowledge'
    assert json.loads(call['function']['arguments'])['_intent']
    for width in (1440, 800, 390, 320):
        page.set_viewport_size({'width': width, 'height': 960})
        assert page.locator('body').evaluate('el=>el.scrollWidth') <= width
        assert first.locator('.wire').evaluate('el=>el.scrollWidth<=el.clientWidth')
    page.set_viewport_size({'width': 1440, 'height': 960})
    first.locator('.line').click()
    assert not first.locator('.wire pre').count()
    context, result = open_call(nodes('MODEL').last)
    # 模型请求末尾可以追加系统合成的记忆段。按工具调用 ID 核对回执。
    receipt, = [m for m in context if m['role'] == 'tool' and m['tool_call_id'] == call['id']]
    assert receipt['content']
    assert result['finish_reason'] == 'stop' and '积分' in result['message']['content']
    assert '未找到版本化会话状态' in nodes('STATE_LOAD').inner_text()
    assert nodes('HISTORY').count() == 1 and nodes('STATE_SAVE').count() >= 1
    assert nodes('COMMIT').count() == 1 and nodes('COMPACT').count() >= 1
    written = page.locator('.follow-up b').first.text_content()
    assert '已写回' in written
    print('PASS main decision, arguments, linked tool, answer, cold state and four widths')
    display('FOLLOW')
    assert '复用历史' in nodes('SHORT_TERM').inner_text() and nodes('HISTORY').count() == 0
    assert '命中会话状态' in nodes('STATE_LOAD').inner_text()
    follow, _ = open_call(nodes('MODEL').first)
    assert '过滤的历史工具消息数' in nodes('MODEL').first.locator('.io-in').inner_text()
    assert any(m['content'] == result['message']['content'] for m in follow if m['role'] == 'assistant')
    assert all(m['role'] != 'tool' for m in follow)
    assert written != page.locator('.follow-up b').first.text_content()
    assert '会话蒸馏' in page.locator('.follow-up').inner_text()
    print('PASS warm history and previous tool isolation')
    display('REVIEW')
    assert nodes('SMALL_MODEL').count() > 0
    for row in nodes('SMALL_MODEL').all():
        prompt, verdict = open_call(row)
        assert prompt[-1]['role'] == 'user' and verdict['message']['content']
    page.click('#closeAll')
    assert not page.locator('.wire pre').count() and not errors
    print('PASS small model and collapse, no JS errors')
    page.close()


if __name__ == '__main__':
    with sync_playwright() as pw:
        chrome = pw.chromium.launch(channel='chrome', headless=True)
        try:
            verify(chrome)
        finally:
            chrome.close()
