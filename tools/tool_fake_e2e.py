import os, sys, time, pathlib, tempfile, warnings; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
def run(label, msg):
    agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
    said, thought = [], []
    agent.stream_reply(msg, on_segment=lambda s: said.append(s.text) if s.text else None,
                       on_thought=lambda k, t: thought.append((k, t[:44])) if t and k not in ("wait_start", "wait_end") else None)
    print(f"\n=== {label}\n  말: {said}\n  생각: {thought}")
    return said, thought, agent
LOG = "/tmp/oa/reqs.jsonl"
def n_lines(): return len(open(LOG, encoding="utf-8").read().splitlines()) if os.path.exists(LOG) else 0
bad = []
# 사용자 지시: 생각만 하거나 도구를 글로만 흉내 냈다고 자동 재요청하지 않는다. 흉내 글은 말로 새지 않고, 저장 대화에도 남지 않는다.
for label, msg in [("글로 흉내('(행동) calculator(1+1)')", "FAKE_MODE 1+1 계산해"),
                   ("계속 흉내만 내는 모델", "FAKE_MODE ALWAYS_FAKE 1+1 계산해"),
                   ("대괄호형 흉내('[calculator(...)]')", "FAKE_MODE BRACKET 1+1 계산해 아무 말도 하지 마")]:
    a0 = n_lines()
    said, th, ag = run(label, msg)
    nreq = n_lines() - a0
    print("  서버 요청 횟수:", nreq)
    if nreq != 1: bad.append(f"{label}: 자동 재요청이 일어남(요청 {nreq}번)")
    if any("다시 요청" in t for k, t in th): bad.append(f"{label}: '다시 요청' 안내가 나옴")
    if any("calculator(" in t or "(행동)" in t for t in said): bad.append(f"{label}: 흉내 글이 말로 샘")
    if not said: bad.append(f"{label}: 사용자가 아무 말도 못 들음(빈 화면)")
    saved = [(type(m).__name__, getattr(m, "content", "")) for m in ag.chat.messages]
    leak = [c for t, c in saved if t == "AIMessage" and isinstance(c, str) and ("calculator(" in c or "(행동)" in c)]
    if leak: bad.append(f"{label}: 저장된 대화에 흉내 글이 남음: {leak}")
    if any("실제 도구는 부르지" in str(c) for _, c in saved): bad.append(f"{label}: 교정 안내가 저장됨")
print("\n문제:", bad or "없음")
