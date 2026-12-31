"""AT-TR-13、AT-TR-14 只读验收观察器。用法和隔离约束见 ops/diagnostics/README.md。

演练控制与观测分开。脚本无 Docker 或数据库写权限要求，不能自行断开依赖。
只输出固定指标名、采集状态和 UTC 时间，不输出抓取凭证与业务正文。
"""
import argparse
import datetime
import json
import os
import time
import urllib.parse
import urllib.request


def get(port, path):
    """只访问本机 Prometheus 或 Alertmanager API。"""
    with urllib.request.urlopen(f'http://127.0.0.1:{int(port)}/{path}', timeout=5) as response:
        return json.load(response)


PROM = os.getenv('AICS_TRACE_PROM_PORT', '19417')
AM = os.getenv('AICS_TRACE_AM_PORT', '19418')
CLUSTER = os.getenv('AICS_TRACE_CLUSTER', 'aics-local')
JOB = 'ai-cs-platform'


def healthy():
    """告警消失还必须有最新的正向观测，采集失联或禁用均不能算恢复。"""
    active = get(PROM, 'api/v1/targets')['data']['activeTargets']
    live = {t['labels']['instance'] for t in active
            if t['labels'].get('cluster') == CLUSTER and t['health'] == 'up'
            and t['labels'].get('job') == JOB}
    if len(live) != 2:
        return False
    selector = '{job="' + JOB + '",cluster=' + json.dumps(CLUSTER) + '}'
    for metric, predicate in [
        ('enabled', lambda v: v == 1), ('dependency_up', lambda v: v == 1),
        ('probe_timestamp', lambda v: 0 <= time.time() - v < 30),
        ('recovery_timestamp', lambda v: 0 <= time.time() - v < 60),
        ('pending', lambda v: v == 0), ('snapshots_pending', lambda v: v == 0),
        ('deliveries_pending', lambda v: v == 0), ('exhausted', lambda v: v == 0),
    ]:
        query = urllib.parse.urlencode({'query': 'aics_diagnostic_' + metric + selector})
        samples = get(PROM, 'api/v1/query?' + query)['data']['result']
        expected = {'mysql', 'redis', 'kafka'} if metric == 'dependency_up' else {None}
        for instance in live:
            values = [s for s in samples if s['metric']['instance'] == instance]
            if {s['metric'].get('dependency') for s in values} != expected:
                return False
            if not all(predicate(float(s['value'][1])) for s in values):
                return False
    return True


def state(name, dependency):
    """对比两端同一组实例或同一条集群告警，不把 pending 或静默当作送达。"""
    prom = get(PROM, 'api/v1/alerts')['data']['alerts']
    am = get(AM, 'api/v2/alerts')

    def select(rows, firing):
        return {r['labels'].get('instance', 'cluster') for r in rows
                if r['labels'].get('cluster') == CLUSTER and r['labels']['alertname'] == name
                and (not dependency or r['labels'].get('dependency') == dependency) and firing(r)}

    return (select(prom, lambda r: r['state'] == 'firing'),
            select(am, lambda r: r['status']['state'] == 'active'),
            select(prom + am, lambda r: True))


def verify():
    """等待完整生命周期。运行时应先启动观察再注入故障。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('alert', nargs='?')
    parser.add_argument('--dependency', choices=['mysql', 'redis', 'kafka'])
    parser.add_argument('--instances', type=int, choices=[1, 2], default=1)
    parser.add_argument('--timeout', type=int, default=540)
    args = parser.parse_args()
    deadline = time.monotonic() + args.timeout
    fired = False
    while time.monotonic() < deadline:
        now = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds')
        if not args.alert:
            if healthy():
                print(now, 'AT-TR-13', '两副本健康，积压为零')
                return
        else:
            prom, am, all_states = state(args.alert, args.dependency)
            if not fired and len(prom & am) >= args.instances:
                print(now, 'AT-TR-14', args.alert, '生效并接收', len(prom & am), flush=True)
                fired = True
            if fired and not all_states and healthy():
                print(now, 'AT-TR-14', args.alert, '已恢复')
                return
        time.sleep(1)
    raise TimeoutError('超时，未取得完整的生效与恢复证据' if args.alert else '未确认两副本健康')


if __name__ == '__main__':
    verify()
