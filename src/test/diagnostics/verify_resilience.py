"""AT-TR-01/02/04/07/15 真服务功能回归。账号、地址同 verify_live.py。只验证小规模竞争，不作压测。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
import threading

from verify_live import FIRST, SECOND, payload, request


def login(index):
    account = json.loads(os.environ['AICS_TRACE_ACCOUNTS'])[index]
    return request(FIRST, 'auth/login', body=account)['token']


def validate_tree(data):
    """序号唯一且父序号必须已出现，递推到唯一根。"""
    seen = set()
    for node in data['nodes']:
        seq = node['seq']
        assert seq not in seen
        if not seen:
            assert node['type'] == 'TURN' and node.get('parentSeq') is None
        else:
            assert node.get('parentSeq') in seen
        seen.add(seq)
    assert seen and data['completeness'] == 'COMPLETE'


def contend():
    """两个租户各用同一个请求体，同时在两副本提交，检查租户内去重与租户间隔离。"""
    accounts = [login(0), login(2)]
    args = payload('平台的退货政策是怎么规定的？什么情况下可以退货？')
    gate = threading.Barrier(4)

    def submit(host, token):
        gate.wait(timeout=10)
        return request(host, 'turns', token, args)

    with ThreadPoolExecutor(max_workers=4) as pool:
        futures = [pool.submit(submit, host, key) for key in accounts for host in (FIRST, SECOND)]
        rows = [f.result() for f in futures]
    ids = [str(row['turnId']) for row in rows]
    assert ids[0] == ids[1] and ids[2] == ids[3] and ids[0] != ids[2]
    for index, key in enumerate(accounts):
        tid = ids[index * 2]
        path = 'turns/' + tid
        events = request(SECOND, path + '/events?after=0', key, stream=True)
        seq = [(e['type'], e['seq']) for e in events if e['type'] != 'heartbeat']
        assert seq == [('status', 1), ('delta', 2), ('terminal', 3)]
        before = request(SECOND, 'diagnostics/' + path, key)
        assert before['status'] == 'SUCCEEDED' and before['availability'] == 'SAVED'
        validate_tree(before['detail'])
        request(FIRST, 'diagnostics/' + path, accounts[1 - index], expect=404)
        assert str(request(FIRST, 'turns', key, args)['turnId']) == tid
        view = request(SECOND, path, key)
        assert view['modelCalls'] == before['calls'] and view['totalTokens'] == before['tokens']
        assert request(FIRST, 'diagnostics/' + path, key)['detail'] == before['detail']
        print('AT-TR-01 AT-TR-02 AT-TR-04', tid, before['calls'], before['tokens'])


def capture_off(history):
    """两个副本关闭明细时，历史仍可读，业务答复及幂等均正常。"""
    key = login(0)
    for host in (FIRST, SECOND):
        assert request(host, 'diagnostics/turns/' + str(history), key)['availability'] == 'SAVED'
        args = payload('平台的退货政策是怎么规定的？')
        tid = str(request(host, 'turns', key, args)['turnId'])
        events = request(host, 'turns/' + tid + '/events?after=0', key, stream=True)
        assert sum(e['type'] == 'terminal' for e in events) == 1
        assert any(e['type'] == 'delta' and e['payload'] for e in events)
        view = request(host, 'diagnostics/turns/' + tid, key)
        assert view['status'] == 'SUCCEEDED' and view['availability'] == 'DISABLED'
        assert not view.get('detail') and not view.get('answer')
        assert str(request(host, 'turns', key, args)['turnId']) == tid
        print('AT-TR-15', tid, view['availability'], view['status'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--capture-off-history', type=int)
    options = parser.parse_args()
    if options.capture_off_history:
        capture_off(options.capture_off_history)
    else:
        contend()
