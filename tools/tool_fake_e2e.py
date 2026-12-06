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
said, thought, ag = run("흉내 → 교정 → 실제 호출 → 최종 답", "FAKE_MODE 1+1 계산해")
bad = []
if not any(k == "act" for k, _ in thought): bad.append("실제 도구 호출(act)이 안 일어남")
if not any("답은 둘" in t for t in said): bad.append("최종 답이 말로 안 나감")
if any("calculator(" in t for t in said): bad.append("도구 흉내 글이 말로 샘")
msgs = [getattr(m, "content", "") for m in ag.chat.messages]
print("  대화 기록에 교정 메시지가 사용자 말로 남음:", any("실제 도구는 부르지" in str(c) for c in msgs))
said2, thought2, ag2 = run("계속 흉내만 내는 모델(ALWAYS_FAKE): 무한 재시도 없이 끝나야 함", "FAKE_MODE ALWAYS_FAKE 1+1 계산해")
t0 = time.time()
print("\n문제:", bad or "없음")
said3, th3, ag3 = run("대괄호형 흉내", "FAKE_MODE BRACKET 1+1 계산해 아무 말도 하지 마")
print("대괄호형 흉내 말:", said3)
if not any(k == "act" for k, _ in th3): print("실패: 대괄호형 흉내가 교정돼 실제 호출로 이어지지 않음")
elif any("calculator(" in t for t in said3): print("실패: 흉내 글이 말로 샘")
else: print("대괄호형 흉내: 교정 후 실제 호출 성공")

# 저장된 대화 기록 검사: 흉내 글·추론이 저장되지 않고, 최종 말만 남는다
saved = [(type(m).__name__, getattr(m, "content", ""), bool(getattr(m, "tool_calls", None))) for m in ag.chat.messages]
print("저장 기록:", [(t, (str(c)[:30]), tc) for t, c, tc in saved])
leak = [c for t, c, tc in saved if t == "AIMessage" and isinstance(c, str) and ("calculator(" in c or "(행동)" in c)]
print("저장된 흉내 글:", leak or "없음")
