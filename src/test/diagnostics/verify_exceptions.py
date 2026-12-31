"""只读复核隔离环境真实轮次。按账号调用 verify，按场景传入轮次，不提交或重放模型请求。
AICS_TRACE_CASES 为场景名到轮号的 JSON 对象，使用 verify_live 的本机地址和首个账号。
场景名见下方检查函数。多账号分次运行，全部通过后方能合并证据。
"""
import json
import os
import time
from verify_live import FIRST, request


def verify(case, view):
    data = view["detail"]
    assert view["availability"] == "SAVED"
    nodes = data["nodes"]
    assert len({n["seq"] for n in nodes}) == len(nodes)

    def select(kind):
        return [n for n in nodes if n["type"] == kind]

    choices = {n["seq"]: n for n in select("CHOICE")}
    remote = select("HTTP")
    rag = select("RAG")
    facts = data.get("knowledge", [])
    models = select("MODEL")
    if case == "auth":  # AT-EV-02
        assert view["status"] == "FAILED" and data["answerType"] == "FALLBACK"
        assert len(models) == 1 and models[0]["status"] == "FAILED" and "401" in models[0]["note"]
        assert view["calls"] == view["tokens"] == 0 and not (choices or remote or rag or facts or select("MCP"))
        assert "input" not in models[0].get("attributes", {})
    elif case == "reviews":  # AT-EV-01
        side = select("SMALL_MODEL")
        assert [n["name"] for n in side] == ["注入风险复核", "内容安全复核"]
        assert len(models) == view["calls"] == 2
        assert all(n["status"] == "OK" and n["branchId"] for n in side + models)
        assert all(n["attributes"]["total"] > 0 and n["attributes"]["attempts"] >= 1 for n in side)
        assert len({n["attributes"]["model"] for n in side} |
                   {n["model"] for n in data["usage"]["calls"]}) == 1
        assert view["tokens"] == sum(n["attributes"]["input"] + n["attributes"]["output"] for n in models)
    elif case == "reject":  # AT-EV-04
        assert choices and any(n["status"] == "FAILED" and n["note"] for n in select("VALIDATE"))
        assert not (remote or select("MCP") or rag or select("TOOL"))
    elif case in ("parallel", "mcp"):  # AT-EV-05
        calls = rag if case == "parallel" else select("MCP")
        assert len(calls) == 2 and len({c["attributes"]["choiceSeq"] for c in calls}) == 2
        assert len({choices[c["attributes"]["choiceSeq"]]["name"] for c in calls}) == 1
        assert len({c["attributes"]["callId"] for c in calls}) == 2
        for c in calls:
            origin = choices[c["attributes"]["choiceSeq"]]
            assert origin["attributes"]["callId"] == c["attributes"]["callId"]
            assert origin["attributes"]["selectedBy"] in {n["seq"] for n in models}
        if case == "parallel":
            assert {n["status"] for n in calls} == {"OK", "FAILED"}
            assert sorted(f["attempts"] for f in facts) == [0, 1]
            assert len(remote) == 1 and remote[0]["parentSeq"] == next(n["seq"] for n in calls if n["status"] == "OK")
            assert any(f["reason"] == "LOCAL_QUOTA" for f in facts if not f["attempts"])
        else:
            assert all(n["name"] == choices[n["attributes"]["choiceSeq"]]["name"] for n in calls)
            assert len({n["branchId"] for n in calls}) == 2
    elif case == "side_auth":
        side = select("SMALL_MODEL")
        assert len(side) == 1 and side[0]["status"] == "FAILED" and "401" in side[0]["note"]
        assert data["guard"]["action"] == "BLOCK" and data["answerType"] == "BLOCKED"
        assert not (choices or models or remote or rag or select("MCP") or view["calls"])
    elif case == "partial":  # AT-TR-05
        assert view["status"] == "SUCCEEDED" and data["routeV2"]["reason"] == "PARTIAL_FAILURE"
        assert len(rag) == 2 and len(select("OUTPUT")) == 1 and not select("SUBTASK")
        assert len(remote) == 2 and {n["note"] for n in rag} == {"TIMEOUT", "ANSWER_FROM_EVIDENCE"}
        assert len({n["attributes"]["choiceSeq"] for n in rag}) == 2
        assert {n["parentSeq"] for n in remote} == {n["seq"] for n in rag}
        assert data["references"] and all(r["state"] == "MATCHED" for r in data["references"])
    elif case == "disabled":  # AT-EV-07
        assert data["knowledgeEnabled"] is False and not (remote or rag or facts)
    elif case == "timeout":
        assert len(facts) == len(rag) > 0 and len(remote) == 2 * len(rag)
        assert all(f["reason"] == "TIMEOUT" and f["attempts"] == 2 for f in facts)
        for n in rag:
            assert n["status"] == "FAILED"
            assert sum(h["parentSeq"] == n["seq"] and h["status"] == "FAILED" for h in remote) == 2
    elif case in ("ESCALATE", "BLOCKED_BY_POLICY"):
        assert len(rag) == len(facts) == len(remote) == 1
        assert facts[0]["decision"] == case and facts[0]["outcome"] == "EMPTY" and facts[0]["attempts"] == 1
        # ESCALATE 也可能返回低置信候选块，按实际响应比对，不能据此认定回答有依据。
        assert rag[0]["note"] == case and rag[0]["attributes"]["blockCount"] == facts[0]["blockCount"]
        if case == "BLOCKED_BY_POLICY":
            assert facts[0]["blockCount"] == 0
        assert remote[0]["status"] == "OK" and remote[0]["parentSeq"] == rag[0]["seq"]
        assert not data.get("references")
    else:
        raise ValueError("未知验收场景")
    print(case, view["turnId"], "PASS")


if __name__ == "__main__":
    token = request(FIRST, "auth/login", body=json.loads(os.environ["AICS_TRACE_ACCOUNTS"])[0])["token"]
    cases = json.loads(os.environ["AICS_TRACE_CASES"])
    assert cases and __debug__
    for key, tid in cases.items():
        verify(key, request(FIRST, "diagnostics/turns/" + str(int(tid)), token))
        time.sleep(0.45)
