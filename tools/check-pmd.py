"""JDK 21 离线全仓检查。PMD 6 在部分内部分析失败时仍可能返回成功。"""
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]


def check():
    report = ROOT / "target" / "pmd.xml"
    previous = report.stat().st_mtime_ns if report.exists() else None
    failure = re.compile(r"\[ERROR\]|maximum iterations exceeded|Error while processing|"
                         r"exception applying rule|processing error|parseexception", re.I)
    errors = 0
    with subprocess.Popen(["mvn", "-o", "-s", "tools/maven-settings.xml", "pmd:check"],
                          cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as proc:
        for line in proc.stdout:
            sys.stdout.write(line)
            if failure.search(re.sub(r"\x1b\[[0-9;]*m", "", line)):
                errors += 1
    if proc.returncode or not report.is_file() or report.stat().st_mtime_ns == previous:
        sys.exit("PMD 进程失败或未生成本轮报告")
    tree = ET.parse(report)
    if tree.getroot().tag.split('}')[-1] != 'pmd':
        sys.exit("PMD 报告格式不符合预期")
    issues = sum(node.tag.split('}')[-1] in {'violation', 'error', 'configerror'}
                 for node in tree.iter())
    print(f"PMD 报告问题 {issues}，执行错误 {errors}")
    if issues or errors:
        sys.exit(1)


if __name__ == "__main__":
    check()
