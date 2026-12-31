"""AT-DQ-04 对比隔离库 V10 备份和迁移结果，仅读 MySQL。每个库由独立 Flyway 先验证。
AICS_TRACE_SCHEMA 指向已升级库，AICS_TRACE_BACKUP 指向旧版备份还原库或其二次升级结果。
备份只包含授权测试轮次。仅输出数量，不落盘或打印账户、消息、快照与校验摘要。
"""
import os
import re
import subprocess


def rows(query):
    return subprocess.check_output(
        ["mysql", "--protocol=tcp", "-h127.0.0.1", "-P3306", "-u" + os.environ["AICS_DB_USER"],
         "-BN", os.environ["AICS_TRACE_SCHEMA"]],
        input="START TRANSACTION READ ONLY;\n" + query + ";\nROLLBACK;", text=True,
        env={**os.environ, "MYSQL_PWD": os.environ["AICS_DB_PASSWORD"]}).strip().splitlines()


def check():
    backup = os.environ["AICS_TRACE_BACKUP"]
    current = os.environ["AICS_TRACE_SCHEMA"]
    assert __debug__ and backup != current
    assert all(re.fullmatch(r"aics_trace_[a-z0-9_]+", name) for name in (backup, current))
    count = int(rows(f"SELECT COUNT(*) FROM {backup}.turn")[0])
    assert count > 0
    # 按归属、业务状态、字节内容逐条对账。二次迁移时也以旧守卫判定独立推导允许回填的范围。
    result = rows(f"""
        SELECT COUNT(*), SUM(allowed), SUM(IF(allowed, BINARY question <=> BINARY context,
                                            context IS NULL)), SUM(unchanged)
        FROM (
          SELECT old.user_message question, t.model_user_message context,
                 IF(old.status='SUCCEEDED' AND old.model_calls>0 AND
                    JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(d.detail_json),d.detail_json,NULL),
                                              '$.guard.action'))='PASS',1,0) allowed,
                 ((BINARY old.answer <=> BINARY t.answer) AND (BINARY old.user_message <=> BINARY t.user_message)
                   AND (BINARY d.detail_json <=> BINARY n.detail_json) AND old.status=t.status
                   AND old.total_tokens=t.total_tokens AND old.model_calls=t.model_calls
                   AND d.status=n.status AND n.schema_version=1) unchanged
          FROM {backup}.turn old JOIN turn t USING(id,tenant_id,session_id,user_id)
          JOIN {backup}.turn_diagnostic d ON d.turn_id=old.id AND d.tenant_id=old.tenant_id
          JOIN turn_diagnostic n ON n.turn_id=t.id AND n.tenant_id=t.tenant_id
            AND n.user_id=t.user_id AND n.session_id=t.session_id
        ) checked
    """)
    matched, allowed, safe, unchanged = map(int, result[0].split())
    assert matched == safe == unchanged == count and 0 < allowed < count
    keys = set(rows("""
        SELECT CONCAT(table_name,':',GROUP_CONCAT(column_name ORDER BY seq_in_index))
        FROM information_schema.statistics WHERE table_schema=database() AND non_unique=0
        GROUP BY table_name,index_name
    """))
    assert {"turn:id", "turn:tenant_id,user_id,idempotency_key", "turn_event:turn_id,seq",
            "turn_diagnostic:turn_id"} <= keys
    print("AT-DQ-04 PASS", count, "unchanged", allowed, "context backfills")


if __name__ == "__main__":
    check()
