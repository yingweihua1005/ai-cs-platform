"""AT-33/34。核验本机同一客服制品上的普通会话与工作台已完成的单题批次，不重发评测。"""
import argparse
import base64
import http.client
import json
import os
from uuid import UUID, uuid4

from evaluation import CS, EVAL, read_env, verified


def request(path, *, port=7070, body=None, headers=None, expected=200):
    """只访问回环服务，禁止跳转和回显响应正文、口令或凭证。"""
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=120)
    try:
        conn.request('GET' if body is None else 'POST', path,
                     None if body is None else json.dumps(body).encode(),
                     {'Content-Type': 'application/json', **(headers or {})})
        response = conn.getresponse()
        raw = response.read()
        if response.status != expected:
            raise RuntimeError(f'{port} {path} HTTP {response.status}，期望 {expected}')
        if expected != 200:
            return None
        if 'text/event-stream' in response.getheader('Content-Type', ''):
            return [json.loads(line[5:]) for line in raw.splitlines() if line.startswith(b'data:')]
        return json.loads(raw)
    finally:
        conn.close()


def login(tenant, username, password):
    """从真实登录入口取得凭证，只保存在当前校验进程。"""
    result = request('/api/auth/login', body=dict(tenantId=tenant, username=username, password=password))
    return {'Authorization': 'Bearer ' + result['data']['token']}


def check(args):
    """在同一对登录态下验证双向拒绝、事件续读、工作台报告及客服封存原件的归属。"""
    config = read_env(EVAL)
    digest = verified(CS)['artifact']['digest']
    account = login(int(os.environ['AICS_E2E_TENANT_ID']), os.environ['AICS_E2E_USERNAME'],
                    os.environ['AICS_E2E_PASSWORD'])
    dedicated = login(int(config['AQP_AICS_TENANT_ID']), config['AQP_AICS_USER'], config['AQP_AICS_PASSWORD'])
    protocol = {'X-AQP-Protocol': 'AICS-EVAL/1', 'X-AQP-Channel': config['AQP_AICS_CHANNEL']}
    channel = {**dedicated, **protocol}
    manifest = '/api/evaluation/manifest'
    assert json.loads(request(manifest, headers=channel)['data']['snapshot'])['build'] == digest
    for path, headers in [(manifest, account), (manifest, {**account, **protocol}), (manifest, dedicated),
                          ('/api/session', dedicated), ('/api/session', channel),
                          ('/api/session', {**account, 'X-AQP-Run-Id': str(uuid4())})]:
        request(path, headers=headers, expected=403)
    request('/api/session', headers=account)
    print('AT-34 双向通道隔离通过')

    # 工作台已对原件验签。复核批次、试次、实际运行包和客服轮次，不将 UNKNOWN 视为评分通过。
    basic = base64.b64encode(('evaluator:' + config['AQP_PASSWORD']).encode()).decode()
    report = request('/aqp/v1/workflow/reports/' + str(args.run), port=8091,
                     headers={'Authorization': 'Basic ' + basic, 'X-AQP-Version': str(args.version)})
    detail = report['detail']
    assert detail['run']['status'] == 'DONE' and detail['run']['plan']['build'] == digest
    trial, = detail['trials']
    assert trial['status'] == 'DONE'
    trial_id = str(UUID(trial['id']))
    record = request('/api/evaluation/trials/' + trial_id, headers=channel)['data']
    assert record['runId'] == str(args.run) and record['evidenceState'] == 'READY'
    turn = int(record['turnId'])
    envelope = request(f'/api/evaluation/turns/{turn}/evidence?trialId={trial_id}', headers=channel)['data']
    receipt = json.loads(envelope['receipt'])
    assert envelope['proof'] and receipt['build'] == digest and receipt['versionState'] == 'MATCH'
    for key in ('runId', 'trialId', 'turnId', 'sessionId', 'executionId', 'manifestDigest'):
        assert record[key] == receipt[key]
    request(f'/api/turns/{turn}', headers=account, expected=404)
    request(f'/api/turns/{args.ordinary}', headers=channel, expected=404)
    for tid, headers in [(turn, channel), (args.ordinary, account)]:
        view = request(f'/api/turns/{tid}', headers=headers)['data']
        assert view['status'] == 'SUCCEEDED' and view['answer']
        events = request(f'/api/turns/{tid}/events', headers=headers)
        terminal, = [e for e in events if e['type'] == 'terminal']
        assert terminal['turnId'] == tid and json.loads(terminal['payload'])['status'] == 'SUCCEEDED'
    print('AT-33 轮次与终帧核对通过', args.ordinary, turn, '工作台判定', trial['result']['verdict'])

    # 仅在显式要求时产生一轮额外模型用量，校验普通合并式入口没有被评测接管。
    if args.live:
        events = request('/api/turns/stream', headers=account,
                         body=dict(message='你好，请一句话介绍你能提供的帮助。', idempotencyKey='web-' + str(uuid4())))
        terminal, = [e for e in events if e['type'] == 'terminal']
        assert json.loads(terminal['payload'])['status'] == 'SUCCEEDED'
        assert any(e['type'] == 'delta' and e['payload'] for e in events)
        print('合并式问答通过', terminal['turnId'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', required=True, type=UUID, help='本次构建的工作台单题批次')
    parser.add_argument('--version', required=True, type=UUID, help='工作台登记的客服版本')
    parser.add_argument('--ordinary', required=True, type=int, help='同一时间的普通分离式轮次 ID')
    parser.add_argument('--live', action='store_true', help='额外执行一次真实合并式问答')
    options = parser.parse_args()
    if not __debug__:
        raise SystemExit('必须开启断言')
    check(options)
