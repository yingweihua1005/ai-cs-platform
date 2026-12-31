"""AT-UI-13。只读本机真实轮次，SOURCE 是关闭后写入偏好的轮次，RECALL 为新会话。
可选 FOLLOW、EMPTY、RAG 验证去重、零写入与引用。不得打印、截图或保存模型报文。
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
    page.set_default_timeout(12000)
    errors = []
    page.on('pageerror', lambda e: errors.append(type(e).__name__))
    page.goto(host + '/login')
    for name in ('tenantId', 'username', 'password'):
        page.locator('#' + name).fill(str(account[name]))
    page.click('#loginBtn')
    page.wait_for_selector('#diagnosisBtn')
    source = str(int(os.environ['AICS_TRACE_SOURCE']))

    def nodes(kind):
        return page.locator('.node').filter(has=page.locator('.type.' + kind))

    def display(key, background=False):
        tid = str(int(os.environ['AICS_TRACE_' + key]))
        with page.expect_response(lambda r: r.ok and r.url.endswith('/api/diagnostics/turns/' + tid)) as res:
            page.goto(host + '/diagnostics.html?turn=' + tid + ('&phase=distill' if background else ''))
        page.wait_for_selector('.node')
        assert not page.locator('.wire pre').count()
        return res.value.json()['data']

    def model(kind, path):
        row = nodes(kind).first
        with page.expect_response(lambda r: path in r.url and r.ok) as res:
            row.locator('.line').click()
            row.locator('.wire-out pre').wait_for()
        assert 'no-store' in res.value.headers['cache-control']
        call = res.value.json()['data'][-1]
        assert json.loads(row.locator('.wire-in pre').last.text_content()) == call['messages']
        assert json.loads(row.locator('.wire-out pre').last.text_content()) == call['output']
        return call

    view = display('SOURCE', True)
    assert view['distillationState'] == 'DISTILL_DONE' and view['writtenMemories'] > 0
    assert view['totalMs'] == view['detail']['totalMs']
    assert '不计入对话耗时' in page.locator('.job-info').inner_text()
    assert 'messages":[' not in json.dumps(view, separators=(',', ':'))
    rows = view['distillation']['nodes']
    for kind in ('DISTILL', 'DISTILL_READ', 'SMALL_MODEL', 'MEMORY_CHECK', 'MEMORY_WRITE',
                 'MEMORY_DB', 'EMBED', 'MEMORY_INDEX', 'MEMORY_CONFIRM', 'SUMMARY_SAVE'):
        assert nodes(kind).count()
        assert all(r['service'] and r['outputs'] and r['status'] == 'OK' for r in rows if r['type'] == kind)
    ids = {r['attributes']['memoryId'] for r in rows if r['type'] == 'MEMORY_DB'}
    old = {r['attributes']['replacedId'] for r in rows if r['type'] == 'MEMORY_REPLACE'}
    call = model('SMALL_MODEL', '/distillation/models/')
    assert '<transcript>' in call['messages'][-1]['content'] and call['output']['message']['content']
    for width in (1440, 800, 390, 320):
        page.set_viewport_size({'width': width, 'height': 960})
        assert page.locator('body').evaluate('el=>el.scrollWidth') <= width
    page.set_viewport_size({'width': 1440, 'height': 960})
    page.locator('.phase-tab').first.click()
    assert not nodes('DISTILL').count() and not page.locator('.wire pre').count()
    assert nodes('TURN').count() == 1
    print('PASS background steps, model, phase isolation and four widths')

    recall = display('RECALL')
    assert recall['sessionId'] != view['sessionId']
    timeline = recall['detail']['nodes']
    hits = [r['attributes'] for r in timeline if r['type'] == 'MEMORY_INJECT']
    assert old.isdisjoint({h['memoryId'] for h in hits})
    item = next(h for h in hits if h['memoryId'] in ids and str(h['sourceTurn']) == source)
    assert str(item['sourceSession']) == view['sessionId']
    assert any(r['type'] == 'SUMMARY_INJECT' and r['attributes']['summaryId'] == view['summaryId']
               for r in timeline)
    for kind in ('EMBED', 'MEMORY_KNN', 'MEMORY_VERIFY', 'MEMORY_INJECT', 'SUMMARY_INJECT'):
        assert nodes(kind).count()
    knn = next(r['attributes'] for r in timeline if r['type'] == 'MEMORY_KNN')
    assert knn['count'] + knn['removed'] == knn['candidates']
    assert knn['topScore'] >= item['score'] >= knn['minScore']
    nodes('MEMORY_KNN').first.locator('.line').click()
    assert '最低相关分' in nodes('MEMORY_KNN').first.locator('.io-in').inner_text()
    assert '候选最高分' in nodes('MEMORY_KNN').first.locator('.io-out').inner_text()
    call = model('MODEL', '/turns/' + recall['turnId'] + '/models/')
    for tag in ('<long_term_memory>', '<session_summaries>'):
        assert any(tag in str(m.get('content')) for m in call['messages'])
    row = nodes('MEMORY_INJECT').filter(has_text='#' + str(item['memoryId'])).first
    row.locator('.line').click()
    row.locator('.node-meta button').click()
    page.wait_for_selector('.type.DISTILL')
    assert page.url.endswith('?turn=' + source + '&phase=distill')
    assert not page.locator('.wire pre').count()
    print('PASS exact recall, summary, model input and source navigation')
    if os.environ.get('AICS_TRACE_FOLLOW'):
        follow = display('FOLLOW')
        assert follow['sessionId'] == recall['sessionId']
        assert not nodes('SUMMARY_INJECT').count() and nodes('MEMORY_INJECT').count()
        print('PASS same session summary deduplication')
    if os.environ.get('AICS_TRACE_EMPTY'):
        empty = display('EMPTY', True)
        assert empty['writtenMemories'] == 0 and empty['distillationState'] == 'DISTILL_DONE'
        assert nodes('SUMMARY_SAVE').count() and not nodes('MEMORY_WRITE').count()
        print('PASS summary without memory write')
    if os.environ.get('AICS_TRACE_RAG'):
        rag = display('RAG')
        assert not nodes('MEMORY_INJECT').count()
        assert all(r['attributes']['topScore'] < r['attributes']['minScore']
                   for r in rag['detail']['nodes'] if r['type'] == 'MEMORY_KNN')
        assert nodes('RAG').count() and page.locator('button.citation').count()
        print('PASS RAG citations')
    assert not errors
    page.close()


if __name__ == '__main__':
    with sync_playwright() as pw:
        chrome = pw.chromium.launch(channel='chrome', headless=True)
        try:
            verify(chrome)
        finally:
            chrome.close()
