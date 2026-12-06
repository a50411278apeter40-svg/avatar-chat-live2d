import os, sys, pathlib, tempfile, warnings, json; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
LOG = "/tmp/oa/reqs.jsonl"
def reqs():
    return [json.loads(l)["body"] for l in open(LOG, encoding="utf-8")] if os.path.exists(LOG) else []
def run(msg):
    agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
    n0 = len(reqs()); said, th = [], []
    agent.stream_reply(msg, on_segment=lambda s: said.append(s.text) if s.text else None,
                       on_thought=lambda k, t: th.append((k, t[:40])) if t and k not in ("wait_start", "wait_end") else None)
    out = []
    for b in reqs()[n0:]:
        tc = b.get("tool_choice"); out.append((len(b.get("tools", [])), (tc or {}).get("function", {}).get("name") if isinstance(tc, dict) else tc))
    return said, th, out
bad = []
s1, t1, r1 = run("안녕 반가워")
print("일반 대화  서버가 받은 (도구수, tool_choice):", r1)
if not r1 or r1[0][0] > 6: bad.append(f"일반 대화에 도구 {r1[0][0] if r1 else '?'}개 보냄")
s2, t2, r2 = run("FORCE_MODE 지금 몇 시야")
print("시간 질문  :", r2, "| 도구 실행:", [t for k, t in t2 if k == "act"])
if not r2 or r2[0][1] != "datetime_info": bad.append("시간 질문에 tool_choice 없음")
if len(r2) > 1 and r2[1][1] is not None: bad.append("도구 결과 뒤에도 강제함")
if len(r2) > 1 and r2[1][0] < 40: bad.append(f"도구 실행 뒤 요청에 전체 도구가 안 감({r2[1][0]}개)")
s3, t3, r3 = run("MISSING_MODE 파일 하나 열어서 읽어 줘")
print("파일 질문  :", r3, "| 도구 실행:", [t for k, t in t3 if k == "act"], "| 말:", s3)
if not r3 or r3[0][0] < 7 or r3[0][0] > 25: bad.append(f"파일 질문 도구 수 이상: {r3[0][0] if r3 else '?'}")
s4, t4, r4 = run("MISSING_MODE 안녕 이거 해 줘")
print("목록 밖 호출:", r4, "| 안내:", [t for k, t in t4 if k == "note"], "| 도구 실행:", [t for k, t in t4 if k == "act"])
if not any("전체 도구" in t for k, t in t4 if k == "note"): bad.append("목록에 없는 도구를 불렀는데 전체로 재요청 안 함")
if not r4 or len(r4) < 2 or r4[1][0] < 40: bad.append("재요청에 전체 도구가 안 감")
print("문제:", bad or "없음")
