import os, sys, pathlib, tempfile, warnings, json; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
LOG = "/tmp/oa/reqs.jsonl"
def n_lines(): return len(open(LOG, encoding="utf-8").read().splitlines()) if os.path.exists(LOG) else 0
def sent_counts(frm):
    rows = open(LOG, encoding="utf-8").read().splitlines()[frm:]
    return [(len(json.loads(r)["body"].get("tools") or []), [t["function"]["name"] for t in json.loads(r)["body"].get("tools") or []]) for r in rows]
agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
def ask(msg):
    said, th = [], []
    agent.stream_reply(msg, on_segment=lambda s: said.append(s.text) if s.text else None,
                       on_thought=lambda k, t: th.append((k, t[:44])) if t and k not in ("wait_start", "wait_end") else None)
    return said, th
bad = []
# 1턴: 키워드가 있어(열어줘) 웹 도구가 가서 실제로 열린다
a0 = n_lines(); said1, th1 = ask("FOLLOW_MODE 네이버 열어줘")
print("1턴 말:", said1, "| 도구:", [t for k, t in th1 if k == "act"], "| 서버가 받은 도구수:", [c for c, _ in sent_counts(a0)])
if not any(k == "act" for k, _ in th1): bad.append("1턴: 도구가 안 불림")
# 2턴: 사진의 '다시 해 봐'. 키워드가 없어도 직전에 쓰던 navigate_browser 가 목록에 있어야 실제로 호출된다
a1 = n_lines(); said2, th2 = ask("FOLLOW_MODE 다시 해 봐")
sc = sent_counts(a1)
print("2턴 말:", said2, "| 도구:", [t for k, t in th2 if k == "act"], "| 서버가 받은 도구수:", [c for c, _ in sc], "| 첫 요청에 navigate_browser:", "navigate_browser" in sc[0][1])
if "navigate_browser" not in sc[0][1]: bad.append("2턴: 후속 질문의 첫 요청에 직전 도구가 빠짐")
if not any(k == "act" for k, _ in th2): bad.append("2턴: 도구가 실제로 안 불림(사진의 문제)")
if any("navigate_browser(" in t for t in said2): bad.append("2턴: 흉내 글이 말로 샘")
# 새 대화(직전 도구 없음)에서 '다시 해 봐'만 오면: 글로 흉내 → 교정 재요청부터 전체 도구라 실제 호출로 구제
agent2 = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
a2 = n_lines(); said3, th3 = [], []
agent2.stream_reply("FOLLOW_MODE 아까 그거 해 줘", on_segment=lambda s: said3.append(s.text) if s.text else None, on_thought=lambda k, t: th3.append((k, t[:44])) if t and k not in ("wait_start", "wait_end") else None)
sc3 = sent_counts(a2)
print("3(구제: 새 대화에서 키워드 없음) 말:", said3, "| 도구:", [t for k, t in th3 if k == "act"], "| 서버가 받은 도구수:", [c for c, _ in sc3], "| 안내:", [t for k, t in th3 if k == "note"])
if not any(k == "act" for k, _ in th3): bad.append("3: 글로 흉내 낸 뒤 전체 도구로 재요청해도 실제 호출이 안 됨")
if len(sc3) >= 2 and sc3[1][0] < 40: bad.append("3: 재요청이 전체 도구가 아님")
print("문제:", bad or "없음")
