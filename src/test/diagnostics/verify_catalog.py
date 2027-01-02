"""AT-RV-18/19/20。真实双副本，两个版本存在订单角色变更，排查版本中至少一次决策、一次硬拦截。
沿用 verify_live 的两个本机地址和第一个账号。两个副本都使用普通登录账号。使用真实版本编号，禁止输出正文。
"""
import json
import os
import time


def check(fetch, old, new):
    root = 'diagnostics/versions'
    page = fetch(root + '?size=1')
    assert page['total'] >= 2 and len(page['items']) == 1
    assert fetch(root + '?page=2&size=1')['items'][0]['id'] != page['items'][0]['id']
    key = 'prompt.role.ORDER'
    path = root + '/' + new
    assert fetch(path + '/content?key=' + key, replica=True)['result'] == 'AVAILABLE'
    fetch(path + '?against=99999999999999999', status=404)
    fetch(root + '?key=' + key, status=400)
    time.sleep(2.1)
    data = fetch(path + '?size=100&against=' + old)
    assert data['contentReadable'] is True
    assert data['against'] == old and data['id'] == new
    entry = next(r for r in data['entries']['items'] if r['key'] == key)
    assert entry['configuration'] == 'CHANGED'
    assert 'count' not in entry['right'] and 'observed' not in entry['right']
    diff = fetch(path + '/content?key=' + key + '&against=' + old)
    reverse = fetch(root + '/' + old + '/content?key=' + key + '&against=' + new)
    assert diff['result'] == 'CHANGED' and diff['right'] == reverse['left']
    assert diff['left'] == reverse['right']
    assert diff['right'][0]['content'] not in json.dumps(data, ensure_ascii=False)
    history = fetch(root + '/components?key=' + key)
    assert history['total'] >= 2
    digest = entry['right']['digest']
    references = fetch(root + '?key=' + key + '&digest=' + digest)
    assert references['total'] == next(x['snapshots'] for x in history['items'] if x['digest'] == digest)
    assert new in {row['id'] for row in references['items']}
    time.sleep(2.1)
    all_runs = fetch(path + '/runs?key=prompt.decision')
    used = fetch(path + '/runs?key=prompt.decision&used=true', replica=True)
    assert 0 < used['total'] < all_runs['total']
    assert all(row['uses'] > 0 for row in used['items'])
    fetch(path + '/runs?used=true', status=400)
    print('AT-RV-18/19/20 分页、双向差异、修订反查、实际调用、权限通过', flush=True)


if __name__ == '__main__':
    from verify_live import request, FIRST, SECOND
    token = request(FIRST, 'auth/login', body=json.loads(os.environ['AICS_TRACE_ACCOUNTS'])[0])['token']

    def read(path, replica=False, status=200):
        return request(SECOND if replica else FIRST, path, token, expect=status)

    check(read, os.environ['AICS_SNAPSHOT_BEFORE'], os.environ['AICS_SNAPSHOT_AFTER'])
