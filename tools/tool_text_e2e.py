"""새 프로토콜(글 속 <tool_call>) 종단 시험 — 실제 AvatarAgent + 실제 도구. 서버가 프로토콜을 어기면 빈 응답을 주므로 통과 자체가 프로토콜 준수 증거."""
import os, sys, pathlib, tempfile, warnings, json; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
LOG = "/tmp/oa/reqs.jsonl"
def n_lines(): return len(open(LOG, encoding="utf-8").read().splitlines()) if os.path.exists(LOG) else 0
def run(q):
    agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
    said, th = [], []; a0 = n_lines()
    agent.stream_reply(q, on_segment=lambda s: said.append(s.text) if s.text and s.kind == "say" else None,
                       on_thought=lambda k, t: th.append((k, t[:80])) if t and k not in ("wait_start", "wait_end") else None)
    bodies = [json.loads(r)["body"] for r in open(LOG, encoding="utf-8").read().splitlines()[a0:]]
    return agent, said, th, bodies
bad = []
def show(l, said, th, bd): print(f"=== {l}\n  요청 {len(bd)}회 | 말 {said}\n  생각 {[(k, t[:48]) for k, t in th]}")
acts = lambda th: [t for k, t in th if k == "act"]
obs = lambda th: [t for k, t in th if k == "observe"]

ag, said, th, bd = run("TXT_TIME 지금 몇 시야"); show("1 시각(도구 1번)", said, th, bd)
chk = lambda c, m: bad.append(m) if not c else None
chk(len(bd) == 2, f"1: 요청 2번이어야 함 {len(bd)}")
chk(any("지금은" in t and "2026" in t for t in said), f"1: 도구 결과를 읽고 답하지 않음 {said}")
chk(all("tools" not in b or not b.get("tools") for b in bd), "프로토콜: 서버로 tools 를 보냄")
chk(all("<tool_call>" in str(b["messages"][0]["content"]) and "- datetime_info(" in str(b["messages"][0]["content"]) for b in bd), "프로토콜: 시스템 프롬프트에 도구 목록·규칙이 없음")
chk(not any(m.get("role") == "tool" for b in bd for m in b["messages"]), "프로토콜: role:tool 이 서버로 감")
chk(any(m.get("role") == "user" and str(m["content"]).startswith("도구 결과:") for m in bd[-1]["messages"]), "프로토콜: 결과가 user 메시지('도구 결과:')로 안 감")
chk(any(m.get("role") == "assistant" and "<tool_call>" in str(m["content"]) for m in bd[-1]["messages"]), "프로토콜: 호출이 글로 안 돌아감")
chk(not any("tool_call" in s.lower() or "{" in s for s in said), f"말에 호출 글자가 샘 {said}")

ag, said, th, bd = run("TXT_CHAIN 서울 날씨 확인하고 통계"); show("2 연쇄(결과를 보고 다음 호출)", said, th, bd)
chk(len(bd) == 3 and len(acts(th)) == 2, f"2: 요청 3·호출 2 여야 함 {len(bd)},{len(acts(th))}")
chk(any("두 단계를 마쳤어요" in t for t in said), f"2: 최종 답 없음 {said}")

ag, said, th, bd = run("TXT_PAR 서울 부산"); show("3 동시 2개(순서 보존)", said, th, bd)
chk(len(acts(th)) == 2 and any("둘 다 확인했어요" in t for t in said), f"3: 동시 호출 결과 순서 {said}")

ag, said, th, bd = run("TXT_STR 계산"); show("4 arguments 가 문자열", said, th, bd)
chk(obs(th) and "103" in obs(th)[0], f"4: 문자열 인자가 expression 으로 안 옮겨짐 {obs(th)}")

fw = pathlib.Path("a.txt")
ag, said, th, bd = run("TXT_CUT 길게 써줘"); show("5 토큰 한도로 끊긴 호출", said, th, bd)
chk(len(bd) <= 3, f"5: 끊긴 응답이 연속인데 계속 요청 {len(bd)}")
chk(not any("{" in t or "tool_call" in t for t in said if "끊겨" not in t), f"5: 잘린 호출 글이 말로 샘 {said}")
chk(any("끊겨" in t for t in said), f"5: 사용자에게 알림 없음 {said}")
from extra_tools import work_dir
chk(not (pathlib.Path(str(work_dir())) / "a.txt").exists(), "5: 끊긴 write_file 이 실행돼 파일이 생김")

ag, said, th, bd = run("TXT_LEAD 시각"); show("6 호출 앞 군말", said, th, bd)
chk(not any("확인해 볼게요" in t for t in said), f"6: 호출 응답의 군말이 말로 나감(생각이어야 함) {said}")
chk(len(acts(th)) == 1 and any("확인했어요" in t for t in said), f"6: 호출·최종 {th} {said}")

ag, said, th, bd = run("TXT_NONE 안녕"); show("7 도구 불필요한 대화", said, th, bd)
chk(len(bd) == 1 and any("안녕하세요" in t for t in said) and not acts(th), f"7: 대화 {len(bd)} {said}")

ag, said, th, bd = run("TXT_UNKNOWN 시간"); show("8 없는 도구 → 목록 안내 → 스스로 수정", said, th, bd)
chk(any("확인했어요" in t for t in said), f"8: 스스로 고치지 못함 {said}")

# ---- 이전 시험(reason·noretry·audit)이 지키던 사용자 요구를 새 프로토콜 위에서 다시 검증한다
# 9) [사용자 지시] 모델이 호출 지시를 무시하고 생각만 함 → 앱이 대신 실행하지 않고, 재요청도 없이, 한 문장만 말한다
ag, said, th, bd = run("TXT_IGNORE 지금 몇 시야"); show("9 모델이 무시(대신 실행·재요청 금지)", said, th, bd)
chk(len(bd) == 1, f"9: 요청 1번이어야 함(재요청 금지) {len(bd)}")
chk(not acts(th), "9: 앱이 도구를 대신 실행함(금지)")
chk(not any("앱이 대신" in t for k, t in th if k == "note"), "9: '앱이 대신' 안내가 나옴(금지)")
chk(any("도구를 쓰려다 실행하지 못했어요" in t for t in said), f"9: 사용자에게 한 문장도 안 함(빈 화면) {said}")
chk(not any("해야겠" in t for t in said), f"9: 계획 글이 말로 샘 {said}")
# 10) 마지막 사용자 메시지 끝의 '직접 호출' 지시: 첫 요청에만, 결과 뒤에는 없고, 저장 대화엔 없다
ag, said, th, bd = run("TXT_NUDGE 지금 몇 시야"); show("10 직접 호출 지시 한 줄", said, th, bd)
def last_user(b):
    for m in reversed(b["messages"]):
        if m["role"] == "user": return str(m["content"])
    return ""
chk(len(bd) == 2 and "도구를 직접 호출해서" in last_user(bd[0]), f"10: 첫 요청 끝에 지시가 없음({len(bd)})")
chk(len(bd) == 2 and not any(m["role"] == "user" and "도구를 직접 호출해서" in str(m["content"]) for m in bd[1]["messages"]), "10: 도구 결과 뒤 요청에 지시가 남음")
chk(acts(th) and any("지금은" in t for t in said), f"10: 지시를 보고 호출·답하지 않음 {th} {said}")
chk(not any("도구를 직접 호출해서" in str(m.content) for m in ag.chat.messages), "10: 저장 대화에 지시가 남음")
# 11) 호출 앞 평문 추론은 말로 새지 않고 생각 풍선에 간다
ag, said, th, bd = run("TXT_REASON 지금 몇 시야"); show("11 평문 추론", said, th, bd)
chk(not any("datetime_info" in t or "확인해야겠" in t for t in said), f"11: 추론 글이 말로 샘 {said}")
chk(any(k == "think" and "datetime_info" in t for k, t in th), f"11: 추론이 생각 풍선에 안 감 {th}")
chk(any("지금은" in t for t in said), f"11: 최종 답이 말로 안 감 {said}")
# 12) 서버가 분리해 준 reasoning_content 가 생각 풍선에 보인다
ag, said, th, bd = run("TXT_RC 지금 몇 시야"); show("12 reasoning_content", said, th, bd)
chk(any(k == "think" and "써야 한다" in t for k, t in th), f"12: reasoning_content 가 생각 풍선에 안 나옴 {th}")
# 13) 일반 대화는 생각으로 새지 않는다
ag, said, th, bd = run("TXT_NONE 안녕"); chk(not any(k == "think" for k, t in th), f"13: 일반 대화가 생각으로 샘 {th}")

# 14) 후속 질문: 같은 대화에서 도구를 쓴 뒤 새 질문을 해도 도구가 다시 불린다(이전 턴의 호출·결과가 기록에 있어도)
ag = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp())); outs = []
for qq in ("TXT_FOLLOW 지금 몇 시야", "TXT_FOLLOW 2+2 는", "TXT_FOLLOW 또 시간"):
    said, th = [], []; a0 = n_lines()
    ag.stream_reply(qq, on_segment=lambda s_: said.append(s_.text) if s_.text and s_.kind == "say" else None,
                    on_thought=lambda k, t: th.append((k, t[:60])) if t and k not in ("wait_start", "wait_end") else None)
    nb = n_lines() - a0
    outs.append((nb, len(acts(th)), said))
print("=== 14 후속 질문 3턴:", outs)
chk(all(nb == 2 and na == 1 and any("번째 답" in t for t in sd) for nb, na, sd in outs), f"14: 후속 질문에서 도구가 안 불리거나 요청 수가 다름 {outs}")
# 최대 토큰이 매 요청에 실린다(서버 기본 1024 는 긴 호출이 끊긴다)
mt = [b.get("max_completion_tokens") or b.get("max_tokens") for b in bd]
chk(all(mt) and min(mt) >= 2000, f"max_tokens 가 없거나 작음 {mt}")

# 15) 새 프롬프트가 가르치는 형태: [think:추론]<tool_call>…</tool_call> 연속 2번 → 최종. 생각은 풍선에, 호출은 실행, 말에는 [think:]·호출 글자가 안 샌다
ag, said, th, bd = run("TXT_THINKCALL 시각 확인하고 계산"); show("15 [think:]+호출 연속", said, th, bd)
chk(len(bd) == 3 and len(acts(th)) == 2, f"15: 요청 3·호출 2 여야 함 {len(bd)},{len(acts(th))}")
chk(sum(1 for k, t in th if k == "think") >= 2, f"15: 호출 앞 생각이 풍선으로 안 감 {th}")
chk(any("지금은" in t and "계산은 2" in t for t in said), f"15: 최종 답 {said}")
chk(not any("think" in t.lower() or "tool_call" in t or "[" in t or "{" in t for t in said), f"15: 말에 생각·호출 글자가 샘 {said}")

# 저장 기록: 짝(AIMessage.tool_calls + ToolMessage)은 그대로, 라벨·프로토콜 변환이 저장에 안 남는다
ag, said, th, bd = run("TXT_TIME 지금 몇 시야")
kinds = [type(m).__name__ + ("+calls" if getattr(m, "tool_calls", None) else "") for m in ag.chat.messages]
print("저장 기록:", kinds)
chk("AIMessage+calls" in kinds and "ToolMessage" in kinds, f"저장 형식이 바뀜 {kinds}")
chk(not any("<tool_call>" in str(m.content) or str(m.content).startswith("도구 결과:") for m in ag.chat.messages), "저장 기록에 글 프로토콜이 남음")
print("\n문제:", bad or "없음")
