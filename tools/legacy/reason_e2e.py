import os, sys, time, pathlib, tempfile, warnings; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "http://127.0.0.1:8765/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "시험"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "동작: wave"
agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
print("등록된 도구 중 datetime_info 있음:", "datetime_info" in agent._tool_map, "| 도구 수", len(agent._tool_map))
def run(label, msg):
    said, thought = [], []
    t0 = time.time()
    agent.stream_reply(msg, on_segment=lambda s: said.append((round(time.time()-t0, 2), s.text)) if s.text else None,
                       on_thought=lambda k, t: thought.append((round(time.time()-t0, 2), k, t[:40])) if t and k not in ("wait_start", "wait_end") else None)
    print(f"\n=== {label}")
    print("  말(TTS·말풍선):", [t for _, t in said])
    print("  생각 풍선    :", [(k, t) for _, k, t in thought])
    return said, thought
said, thought = run("사용자 사례: 평문 추론+도구 호출", "REASON_MODE 지금 몇 시야?")
bad = []
if any("datetime_info" in t or "도구를 사용" in t or "확인해야겠" in t for _, t in said): bad.append("추론 글이 말로 샘")
if not any("8시 30분" in t for _, t in said): bad.append("최종 답이 말로 안 감")
if not any("datetime_info" in t for _, k, t in thought): bad.append("추론이 생각 풍선에 안 감")
said2, thought2 = run("도구 없는 평범한 대화", "안녕")
if not any("반가워요" in t for _, t in said2): bad.append("평범한 대화가 말로 안 감")
if any(k == "think" for _, k, t in thought2): bad.append("평범한 대화가 생각으로 샘")
print("\n문제:", bad or "없음")
