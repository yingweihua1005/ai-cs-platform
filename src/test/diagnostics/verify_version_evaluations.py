"""AT-RV-21~24 只读复测。使用两台客服实例、现有工作台和两个不同的配套批次。

沿用 verify_live 地址。AICS_TRACE_ACCOUNTS 前两项为授权账号和无评测权限的同租户账号。
AICS_VERSION_BATCHES 为两个 [普通快照编号, 工作台批次 UUID] 的 JSON 数组。
运行期间不创建试次、不改授权，工作台应已对两个批次完成首判。
"""
import json
import math
import os
import time
from uuid import UUID

from verify_live import FIRST, SECOND, request


def check_score(score, run, bound):
    """首判的四种结果互斥，缺报不能被并入计分分母。"""
    fields = ('passed', 'failed', 'unknown', 'errors')
    assert set(score) == {'runId', *fields}
    assert score['runId'] == run
    assert all(type(score[key]) is int and score[key] >= 0 for key in fields)
    assert sum(score[key] for key in fields) == bound
    graded = score['passed'] + score['failed']
    return score['passed'] / graded if graded == bound and graded else None


def history(fetch, snapshot, run, other):
    """跨实例核对分页和授权边界。复测选择两个没有混装的已完成批次。"""
    path = f'diagnostics/versions/{snapshot}/evaluations'
    fetch(SECOND, path + '/' + other, expect=404)
    number = 1
    while True:
        query = path + '?page=' + str(number)
        data = fetch(FIRST, query)
        assert data['connected'] and data == fetch(SECOND, query)
        batches = data['batches']
        for item in batches['items']:
            assert set(item) == {'runId', 'started', 'bound', 'complete', 'signed', 'assemblies'}
            if item['runId'] == run:
                assert item['assemblies'] == 1 and 0 < item['bound'] == item['complete'] == item['signed']
                return item['bound']
        assert number * batches['size'] < batches['total'], '未找到指定批次'
        number += 1
        time.sleep(2.1)


def verify():
    """比较两个实际批次并交换左右，拒绝跨侧拼接。"""
    accounts = json.loads(os.environ['AICS_TRACE_ACCOUNTS'])
    reader, denied = [request(FIRST, 'auth/login', body=account)['token'] for account in accounts[:2]]
    left, right = [(int(i), str(UUID(run))) for i, run in json.loads(os.environ['AICS_VERSION_BATCHES'])]
    assert left[0] != right[0] and left[1] != right[1]

    def fetch(host, path, expect=200):
        return request(host, path, reader, expect=expect)

    def report(pair, base):
        return f'diagnostics/versions/{pair[0]}/evaluations/{pair[1]}?against={base[0]}&baseline={base[1]}'

    request(FIRST, report(right, left), denied, expect=403)
    sizes = []
    for selected, other in ((left, right), (right, left)):
        sizes.append(history(fetch, *selected, other[1]))
        time.sleep(2.1)
    fetch(SECOND, report(right, (left[0], right[1])), expect=404)
    result = fetch(FIRST, report(right, left))
    reverse = fetch(SECOND, report(left, right))
    assert result['current'] == reverse['baseline'] and result['baseline'] == reverse['current']
    before = check_score(result['baseline'], left[1], sizes[0])
    after = check_score(result['current'], right[1], sizes[1])
    assert result['comparison'] == reverse['comparison']
    if result['comparison'] == 'COMPARABLE':
        assert math.isclose(result['difference'], (after - before) * 100, abs_tol=1e-9)
        assert result['difference'] == -reverse['difference']
    else:
        assert result['comparison'] in ('INCOMPLETE', 'DIFFERENT_CRITERIA')
        assert result.get('difference') is reverse.get('difference') is None
    print('AT-RV-21~24 配套批次与首判反向核对通过', result['comparison'])


if __name__ == '__main__':
    verify()
