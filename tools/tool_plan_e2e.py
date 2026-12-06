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
# 사용자 지시: '~해야겠다'는 생각만 하고 도구를 안 불러도 자동 재요청하지 않는다(요청 1번). 계획 글은 말로 새지 않고 한 문장만 말한다.
if len(rq) != 1: bad.append("자동 재요청이 일어남(요청 %d번): %s" % (len(rq), rq))
if rq and rq[0][0] < 40: bad.append("첫 요청이 전체 도구가 아님(%d개)" % rq[0][0])
if any("다시 요청" in t for k, t in th): bad.append("'다시 요청' 안내가 나옴")
if any("해야겠" in t for t in said): bad.append("계획 글이 말로 샘")
if not said: bad.append("사용자가 아무 말도 못 들음(빈 화면)")
print("문제:", bad or "없음")
