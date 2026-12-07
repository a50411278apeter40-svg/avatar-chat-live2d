"""사용자 지시 검증: 생각만 하고 도구를 안 불러도 '자동 재요청'을 하지 않는다. 시각 질문은 앱이 datetime_info 를 대신 실행한다."""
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
    agent.stream_reply(q, on_segment=lambda s: said.append(s.text) if s.text else None,
                       on_thought=lambda k, t: th.append((k, t[:70])) if t and k not in ("wait_start", "wait_end") else None)
    rq = []
    for r in open(LOG, encoding="utf-8").read().splitlines()[a0:]:
        b = json.loads(r)["body"]; tc = b.get("tool_choice")
        rq.append(tc if isinstance(tc, str) else ((tc or {}).get("function", {}).get("name") if tc else None))
    return rq, th, said
bad = []
# 1) 스크린샷 그대로: 시간 질문 + 모델이 tool_choice 와 지시를 모두 무시하고 생각만 함 -> 앱이 대신 실행하지 않는다(사용자 지시: 반드시 모델이 도구로), 재요청도 없다
rq, th, said = run("IGNORE_MODE 지금 몇 시야")
print("[시간·모델이 무시] 요청 tool_choice:", rq); print("   생각:", th); print("   말:", said)
if len(rq) != 1: bad.append("시간: 서버 요청이 1번이어야 함(재요청·대신 실행 없음), 실제 %d: %s" % (len(rq), rq))
if any(k == "act" for k, _ in th): bad.append("시간: 앱이 도구를 대신 실행함(금지)")
if any("앱이 대신" in t for k, t in th): bad.append("시간: '앱이 대신' 안내가 나옴(금지)")
if any("다시 요청" in t for k, t in th): bad.append("시간: '다시 요청' 안내가 나옴")
if any("해야겠" in t for t in said): bad.append("시간: 계획 글이 말로 샘")
if not said: bad.append("시간: 사용자가 아무 말도 못 들음(빈 화면)")
# 1-b) 모델이 지시에 따르면 실제로 도구를 부른다: 서버로 가는 요청에 지시가 있고, 저장 대화엔 없다
import tempfile as _tf
a0 = n_lines(); agent2 = AvatarAgent(cat, history_dir=pathlib.Path(_tf.mkdtemp())); said2, th2 = [], []
agent2.stream_reply("NUDGE_MODE 지금 몇 시야", on_segment=lambda s: said2.append(s.text) if s.text else None, on_thought=lambda k, t: th2.append((k, t[:60])) if t and k not in ("wait_start", "wait_end") else None)
bodies = [json.loads(r)["body"] for r in open(LOG, encoding="utf-8").read().splitlines()[a0:]]
print("[시간·지시] 요청 수:", len(bodies), "| 생각:", th2, "| 말:", said2)
def last_user_text(b):
    for m in reversed(b["messages"]):
        if m["role"] == "user": return str(m["content"])
    return ""
if len(bodies) != 2: bad.append("지시: 요청이 2번(도구 호출+결과 후 답)이어야 함: %d" % len(bodies))
elif "도구를 직접 호출해서" not in last_user_text(bodies[0]): bad.append("지시: 첫 요청의 마지막 사용자 메시지에 도구 호출 지시가 없음")
elif any(m["role"] == "user" and "도구를 직접 호출해서" in str(m["content"]) for m in bodies[1]["messages"]): bad.append("지시: 도구 결과 뒤 요청에도 지시가 남음")
if not any(k == "act" for k, _ in th2): bad.append("지시: 모델이 도구를 부르지 않음")
if not any("지금은" in t for t in said2): bad.append("지시: 최종 답을 말하지 않음")
stored = [str(getattr(m, "content", "")) for m in agent2.chat.messages if type(m).__name__ == "HumanMessage"]
if any("도구를 직접 호출해서" in c for c in stored): bad.append("지시: 저장된 대화에 지시가 남음")
# 2) 시간이 아닌 질문: 생각만 하면 재요청 없이 끝, 말은 안내 한 문장
rq, th, said = run("PLAN_MODE NONAME 네이버 열어줘")
print("[일반] 요청 tool_choice:", rq); print("   생각:", th); print("   말:", said)
if len(rq) != 1: bad.append("일반: 자동 재요청이 일어남(요청 %d번): %s" % (len(rq), rq))
if any("다시 요청" in t for k, t in th): bad.append("일반: '다시 요청' 안내가 나옴")
if any("해야겠" in t for t in said): bad.append("일반: 계획 글이 말로 샘")
if not said: bad.append("일반: 사용자가 아무 말도 못 들음(빈 화면)")
print("문제:", bad or "없음")
