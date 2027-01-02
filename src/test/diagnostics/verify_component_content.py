"""在真实的普通轮次上检查 V20 内容。两个副本使用同一数据库，普通登录账号在两侧均可查正文。
沿用 verify_live 的账号和地址，AICS_COMPONENT_BEFORE/AFTER 分别指定只变更过订单模板与 focusTurns
的两个轮次。本脚本不写库、不发布配置、不输出内部正文。
"""
import json
import os
import time


def check(fetch, before, after):
    def content(turn, key, other=None, **options):
        path = 'diagnostics/turns/' + turn + '/component-content?key=' + key
        if other:
            path += '&against=' + other
        return fetch(path, **options)

    key = 'prompt.role.ORDER'
    other_copy = content(before, key, replica=True)
    content(after, key, '999999999999999999', status=404)
    content(before, 'prompt.not_available', status=404)
    original = content(before, key)
    assert original == other_copy
    assert original['result'] == 'AVAILABLE'
    text = original['right'][0]['content']
    assert text and text not in json.dumps(fetch('diagnostics/turns/' + before + '/versions?size=100'),
                                           ensure_ascii=False)
    time.sleep(2.1)
    forward = content(after, key, before)
    reverse = content(before, key, after)
    assert forward['result'] == reverse['result'] == 'CHANGED'
    assert original['right'] == forward['left'] == reverse['right']
    assert forward['right'] == reverse['left']
    assert any(d.get('newLine') for d in forward['changes'])
    assert any(d.get('oldLine') for d in reverse['changes'])
    route = content(after, 'routing.policy', before)
    assert [d['path'] for d in route['changes']] == ['/focusTurns']
    assert route['changes'][0]['before'] != route['changes'][0]['after']
    assert content(after, 'model.primary', before)['result'] == 'SAME'
    assert 'apiKey' not in content(after, 'model.primary')['right'][0]['content']
    print('AT-RV-15/16/17 跨副本正文与不可见轮次拒绝、元数据隔离、双向模板和配置字段差异通过', flush=True)


if __name__ == '__main__':
    from verify_live import request, FIRST, SECOND
    account = json.loads(os.environ['AICS_TRACE_ACCOUNTS'])[0]
    token = request(FIRST, 'auth/login', body=account)['token']

    def read(path, replica=False, status=200):
        return request(SECOND if replica else FIRST, path, token, expect=status)

    check(read, os.environ['AICS_COMPONENT_BEFORE'], os.environ['AICS_COMPONENT_AFTER'])
