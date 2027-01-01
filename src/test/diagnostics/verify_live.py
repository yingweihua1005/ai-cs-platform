"""原工程诊断验收。两个副本共用隔离的 MySQL、Redis 和 Kafka，需要真实账号和模型额度。

用 AICS_TRACE_FIRST、AICS_TRACE_SECOND 指定两个本机服务地址。
AICS_TRACE_ACCOUNTS 为四个真实登录请求的 JSON 数组，依次是本人、同租户他人、
异租户用户和无临时调试权限的普通内部账号。测试不创建或修改权限。
"""
import json
import os
import time
import urllib.error
import urllib.request
import uuid
from urllib.parse import urlparse, urlencode

FIRST = os.environ['AICS_TRACE_FIRST']
SECOND = os.environ['AICS_TRACE_SECOND']
for url in (FIRST, SECOND):
    assert urlparse(url).hostname in ('127.0.0.1', 'localhost')
assert FIRST != SECOND


def request(host, path, key=None, body=None, expect=200, stream=False):
    headers = {'Content-Type': 'application/json'}
    if key:
        headers['Authorization'] = 'Bearer ' + key
    payload = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(host + '/api/' + path, payload, headers)
    try:
        response = urllib.request.urlopen(req, timeout=100)
    except urllib.error.HTTPError as exc:
        assert exc.code == expect, (path, exc.code, expect)
        return None
    with response:
        assert response.status == expect or (expect == 200 and response.status == 202), path
        if path.startswith('diagnostics/'):
            assert 'no-store' in response.headers['Cache-Control']
        if stream:
            return [json.loads(line[5:]) for line in response.read().decode().splitlines()
                    if line.startswith('data:') and line[5:].strip().startswith('{')]
        return json.load(response)['data']


def payload(question, session=None):
    return dict(message=question, idempotencyKey=uuid.uuid4().hex, sessionId=session)


def verify():
    owner, peer, other, ordinary = [
        request(FIRST, 'auth/login', body=account)['token']
        for account in json.loads(os.environ['AICS_TRACE_ACCOUNTS'])
    ]
    # AT-TR-01、AT-TR-06、AT-EV-06 受理、跨实例订阅、同键重放、证据核验。
    args = payload('平台的退货政策是怎么规定的？什么情况下可以退货？')
    turn = request(FIRST, 'turns', owner, args)
    tid, sid = str(turn['turnId']), str(turn['sessionId'])
    assert str(request(SECOND, 'turns', owner, args)['turnId']) == tid
    events = request(SECOND, 'turns/' + tid + '/events?after=0', owner, stream=True)
    assert sum(item['type'] == 'terminal' for item in events) == 1
    seq = [item['seq'] for item in events if item['type'] != 'heartbeat']
    assert seq == sorted(set(seq))
    view = request(SECOND, 'diagnostics/turns/' + tid, owner)
    data = view['detail']
    kinds = [n['type'] for n in data['nodes']]
    assert view['status'] == 'SUCCEEDED' and view['availability'] == 'SAVED'
    assert {'CHOICE', 'RAG', 'HTTP', 'OUTPUT'} <= set(kinds) and kinds.count('MODEL') >= 2
    assert data['references'] and all(r['state'] == 'MATCHED' for r in data['references'])
    assert 'content' not in json.dumps(data['references'])
    print('AT-TR-01 AT-TR-06 AT-EV-06', tid, view['totalMs'], kinds, len(data['references']))
    # 对已提交终态的续读仅返回最后一帧，序号与第一次收到的完全一致。
    end = seq[-1]
    replay = request(FIRST, 'turns/' + tid + '/events?after=' + str(end - 1), owner, stream=True)
    assert [(e['type'], e['seq']) for e in replay if e['type'] != 'heartbeat'] == [('terminal', end)]
    assert all(c['block']['modelVisible'] == 'CONFIRMED'
               for ref in data['references'] for c in ref['candidates'])
    print('replay terminal', end, 'confirmed citations', len(data['references']))
    # AT-TR-07 合并式和重放必须复用相同业务轮次。
    followup = payload('平台维修类订单的售后申请时效是多久？', sid)
    for host in (SECOND, FIRST):
        result = request(host, 'turns/stream', owner, followup, stream=True)
        terminal = [entry for entry in result if entry['type'] == 'terminal']
        assert len(terminal) == 1
        if host == SECOND:
            follow_id = str(terminal[0]['turnId'])
        else:
            assert str(terminal[0]['turnId']) == follow_id
    current = request(FIRST, 'diagnostics/turns/' + follow_id, owner)
    assert current['availability'] == 'SAVED' and current['delivery'] == 'WRITTEN'
    request(FIRST, 'turns/' + follow_id + '/events?after=0', owner, expect=404)
    print('AT-TR-07', follow_id, current['status'], current['delivery'])
    # AT-DQ-01 身份矩阵，不存在对象与越权对象不得分辨。
    detail = 'diagnostics/turns/' + tid
    for path in ('diagnostics/sessions', 'diagnostics/sessions/' + sid + '/turns', detail):
        request(FIRST, path, expect=401)
    assert request(FIRST, 'diagnostics/available', ordinary) is True
    # 管理权限不改变业务会话和模型原文的读取边界。
    shared = request(SECOND, detail + '?tenantId=0&userId=0', peer)
    assert shared['turnId'] == tid and not shared['modelDebug'] and 'ownerId' not in shared
    assert request(FIRST, 'diagnostics/sessions?turnId=' + tid, peer)[0]['sessionId'] == sid
    assert any(entry['turnId'] == tid for entry in request(SECOND, 'diagnostics/sessions/' + sid + '/turns', peer))
    request(FIRST, detail + '/models/1', peer, expect=404)
    request(FIRST, 'turns/' + tid, peer, expect=404)
    request(SECOND, detail + '?userId=1&tenantId=1', other, expect=404)
    assert request(SECOND, 'diagnostics/sessions/' + sid + '/turns', other) == []
    assert request(FIRST, 'diagnostics/sessions?turnId=' + tid, other) == []
    request(FIRST, 'turns/' + tid, other, expect=404)
    print('AT-DQ-01 shared diagnostics, private chat and model data, other tenant, anonymous')
    # AT-DQ-03 精确定位历史命中、稳定翻页、异常后清页。
    time.sleep(2.1)
    paths = 'diagnostics/sessions/' + sid + '/turns?size=1&page='
    assert request(FIRST, paths + '1', owner)[0]['turnId'] == follow_id
    assert request(FIRST, paths + '2', owner)[0]['turnId'] == tid
    request(FIRST, paths + '0', owner, expect=400)
    match = request(FIRST, 'diagnostics/sessions?' + urlencode({'q':'退货政策','sessionId':sid}), owner)
    assert len(match) == 1 and match[0]['turnId'] == tid and match[0]['rounds'] == 2
    assert not match[0].get('detail')
    print('AT-DQ-03 session', sid, 'rounds', match[0]['rounds'])

    # AT-TR-06 跨实例协作取消，重复取消和终态回放不另起一轮。
    cancel_args = payload('请详细说明平台退货政策及退换货的具体流程。')
    cancelled = request(FIRST, 'turns', owner, cancel_args)
    path = 'turns/' + str(cancelled['turnId'])
    assert request(SECOND, path + '/cancel', owner, {})['accepted']
    signals = request(SECOND, path + '/events?after=0', owner, stream=True)
    assert sum(e['type'] == 'terminal' for e in signals) == 1
    assert request(FIRST, path + '/cancel', owner, {})['accepted']
    stopped = request(FIRST, 'diagnostics/' + path, owner)
    print('AT-TR-06 cancel', stopped['turnId'], stopped['status'], stopped['availability'])
    assert stopped['status'] == 'INTERRUPTED' and stopped['availability'] == 'SAVED'
    assert not stopped.get('answer') and not request(FIRST, path, owner).get('answer')
    assert not any(e['type'] == 'delta' for e in signals)
    replay = request(SECOND, 'turns/stream', owner, cancel_args, stream=True)
    assert [e['type'] for e in replay if e['type'] != 'heartbeat'] == ['terminal']
    assert str(next(e['turnId'] for e in replay if e['type'] == 'terminal')) == str(cancelled['turnId'])


if __name__ == '__main__':
    verify()
