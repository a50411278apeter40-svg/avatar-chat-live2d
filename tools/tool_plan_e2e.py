import os, sys, pathlib, tempfile, warnings, json; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
LOG = "/tmp/oa/reqs.jsonl"
def n_lines(): return len(open(LOG, encoding="utf-8").read().splitlines()) if os.path.exists(LOG) else 0
def reqs(frm):
    out = []
    for r in open(LOG, encoding="utf-8").read().splitlines()[frm:]:
        b = json.loads(r)["body"]; tc = b.get("tool_choice")
        out.append((len(b.get("tools") or []), tc if isinstance(tc, str) else (tc or {}).get("function", {}).get("name") if tc else None))
    return out
agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
said, th = [], []
a0 = n_lines()
agent.stream_reply(os.environ.get("PLAN_Q", "PLAN_MODE 네이버 열어줘"), on_segment=lambda s: said.append(s.text) if s.text else None,
                   on_thought=lambda k, t: th.append((k, t[:60])) if t and k not in ("wait_start", "wait_end") else None)
rq = reqs(a0)
print("서버가 받은 요청(도구수, tool_choice):", rq)
print("생각:", th)
print("말:", said)
bad = []
if rq[0][0] < 40: bad.append("첫 요청이 전체 도구가 아님(%d개)" % rq[0][0])
if not any(k == "act" for k, _ in th): bad.append("결국 도구가 실제로 안 불림")
if len(rq) >= 3 and rq[-1][1] is not None: bad.append("도구 실행 뒤에도 강제가 남음: %s" % (rq,))
if len(rq) < 2 or rq[1][1] != os.environ.get("PLAN_EXPECT", "navigate_browser"): bad.append("재요청에서 생각에 쓴 도구(navigate_browser)를 지정하지 않음: %s" % (rq[1:] ,))
if any("해야겠" in t for t in said): bad.append("계획 글이 말로 샘")
if not any("네이버" in t for t in said): bad.append("최종 답이 없음")
print("문제:", bad or "없음")
