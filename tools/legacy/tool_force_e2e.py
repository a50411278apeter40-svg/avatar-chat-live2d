import os, sys, pathlib, tempfile, warnings, json; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
def run(msg):
    agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
    said, th = [], []
    agent.stream_reply(msg, on_segment=lambda s: said.append(s.text) if s.text else None,
                       on_thought=lambda k, t: th.append((k, t[:40])) if t and k not in ("wait_start", "wait_end") else None)
    return said, th
bad = []
said, th = run("FORCE_MODE 지금 몇 시야")
print("시간 질문 → 말:", said, "| 도구:", [t for k, t in th if k == "act"])
if not any(k == "act" for k, _ in th): bad.append("시간 질문인데 도구가 안 불림")
if any("지어낸" in t for t in said): bad.append("지어낸 시간을 말함")
if not any("3시" in t for t in said): bad.append("도구 결과로 답하지 않음")
said2, th2 = run("FORCE_MODE 안녕 반가워")
print("일반 대화 → 말:", said2, "| 도구:", [t for k, t in th2 if k == "act"])
if any(k == "act" for k, _ in th2): bad.append("일반 대화인데 도구가 불림")
print("문제:", bad or "없음")
