"""仅在两个原工程中构建或启动本地单轮评测。不会建库、生成密钥、写入 .env 或签发授权。"""
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
from urllib.parse import urlsplit

CS = Path(__file__).resolve().parents[1]
EVAL = CS.parent / 'agent-eval-platform'


def read_env(root):
    """按行读取原文件，不执行 Shell，也不让 JDBC 参数中的 & 截断地址。"""
    values = {}
    for line in (root / '.env').read_text().splitlines():
        pair = re.fullmatch(r'\s*(?:export\s+)?([A-Za-z_]\w*)=(.*)', line)
        if pair:
            key, raw = pair.groups()
            raw = raw.strip()
            if raw.startswith(("'", '"')):
                values[key] = shlex.split(raw, comments=True)[0]
            else:
                values[key] = raw.split(' #', 1)[0].strip()
    return values


def jar(root):
    """锁定当前模块的可执行包，排除旧模块改名前遗留的文件。"""
    path, = (root / 'target').glob(root.name + '-*.jar')
    return path


def fingerprint(root):
    """将源码提交与真实包摘要绑定，工作区源码变化必须先重新提交构建。"""
    changes = subprocess.check_output(['git', 'status', '--porcelain', '--', 'src', 'pom.xml'], cwd=root)
    if changes:
        raise SystemExit('源码尚未提交，不能声明构建版本')
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD:src'], cwd=root, text=True).strip()
    pom = hashlib.sha256((root / 'pom.xml').read_bytes()).hexdigest()
    return dict(tree=revision, pom=pom, digest=hashlib.sha256(jar(root).read_bytes()).hexdigest())


def build(root):
    """离线打包并在目标目录记录实际构建时的提交与摘要。"""
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
    # 侧栏版本随制品固化，禁止运行时读取可变工作目录的 HEAD。
    props = ['-Dconsole.revision=' + revision[:8]] if root == CS else []
    subprocess.run(['mvn', '-o', '-s', str(CS / 'tools/maven-settings.xml'), *props, 'package'], cwd=root, check=True)
    stamp = dict(revision=revision, artifact=fingerprint(root))
    (root / 'target/eval-build.json').write_text(json.dumps(stamp))


def verified(root):
    """拒绝包、依赖声明或代码与构建记录不一致的部署。"""
    stamp = json.loads((root / 'target/eval-build.json').read_text())
    if stamp['artifact'] != fingerprint(root):
        raise SystemExit('源码或包已变更，请重新构建')
    return stamp


def settings(root):
    """仅向当前子进程注入当前工程的原配置及评测通道参数。"""
    env = {k: v for k, v in os.environ.items()
           if k in ('HOME', 'JAVA_HOME', 'PATH', 'LANG', 'LC_ALL', 'USER', 'TMPDIR')}
    env.update(read_env(root))
    stamp = verified(CS)
    digest = stamp['artifact']['digest']
    if root == CS:
        # 原配置优先。旧版 .env 缺少企微租户时仅接受启动者显式传入的绑定，不猜测租户。
        if 'AICS_WECOM_TENANT_ID' in os.environ:
            env.setdefault('AICS_WECOM_TENANT_ID', os.environ['AICS_WECOM_TENANT_ID'])
        url = urlsplit(env['AICS_DB_URL'].removeprefix('jdbc:'))
        if (url.hostname, url.port, url.path) != ('localhost', 3306, '/ai_cs_platform'):
            raise SystemExit('客服原库地址不符')
        env.update(SERVER_ADDRESS='127.0.0.1', SERVER_PORT='7070', AI_CS_EVALUATION_ENABLED='true',
                   AI_CS_EVALUATION_BUILD=digest, AI_CS_EVALUATION_REVISION=stamp['revision'],
                   AICS_GUARD_ENABLED='true',
                   AICS_DIAGNOSTICS_ENABLED='true', AICS_DIAGNOSTICS_CAPTURE='true')
    else:
        verified(EVAL)
        if (env['AQP_DB_NAME'], env['AQP_DB_PORT']) != ('agent_eval_platform', '3306'):
            raise SystemExit('评测原库地址不符')
        # 多目标工作台只更新客服的制品摘要，保留其他目标、默认协议和比较配置。
        env.update(AQP_AICS_BUILD=digest, AQP_SIMULATION='false')
        if env.get('AQP_AGENT_PROTOCOL') == 'AICS-EVAL/1':
            # 兼容以客服为唯一目标的旧版启动配置。
            env.update(AQP_AGENT_PORT='7070', AQP_AGENT_USER=env['AQP_AICS_USER'],
                       AQP_AGENT_PASSWORD=env['AQP_AICS_PASSWORD'], AQP_BUILD=digest)
    return env


if __name__ == '__main__':
    os.umask(0o077)
    if sys.argv[1:] == ['build']:
        for repo in (CS, EVAL):
            build(repo)
    elif sys.argv[1:] == ['build-cs']:
        # 只更新客服制品，避免联调时覆盖工作台正在开发的版本。
        build(CS)
    elif sys.argv[1:] in (['cs'], ['eval']):
        repo = CS if sys.argv[1] == 'cs' else EVAL
        config = settings(repo)
        os.chdir(repo)
        os.execve(Path(config['JAVA_HOME']) / 'bin/java', ['java', '-jar', str(jar(repo))], config)
    else:
        raise SystemExit('python3 tools/evaluation.py build | build-cs | cs | eval')
