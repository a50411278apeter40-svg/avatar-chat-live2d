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
# 1) 스크린샷 그대로: 시간 질문 + 모델이 tool_choice 를 무시하고 생각만 함
rq, th, said = run("IGNORE_MODE 지금 몇 시야")
print("[시간] 요청 tool_choice:", rq); print("   생각:", th); print("   말:", said)
if len(rq) != 2: bad.append("시간: 서버 요청이 2번(최초+결과 후 답)이어야 함, 실제 %d: %s" % (len(rq), rq))
if any("다시 요청" in t for k, t in th): bad.append("시간: '다시 요청' 안내가 아직 나옴")
if not any(k == "act" for k, _ in th): bad.append("시간: 앱이 도구를 대신 실행하지 않음")
if not any("앱이 대신" in t for k, t in th): bad.append("시간: 대신 실행했다는 한국어 안내 없음")
if any("해야겠" in t for t in said): bad.append("시간: 계획 글이 말로 샘")
if not said or not any("지금은" in t for t in said): bad.append("시간: 최종 답을 말하지 않음")
# 2) 시간이 아닌 질문: 생각만 하면 재요청 없이 끝, 말은 안내 한 문장
rq, th, said = run("PLAN_MODE NONAME 네이버 열어줘")
print("[일반] 요청 tool_choice:", rq); print("   생각:", th); print("   말:", said)
if len(rq) != 1: bad.append("일반: 자동 재요청이 일어남(요청 %d번): %s" % (len(rq), rq))
if any("다시 요청" in t for k, t in th): bad.append("일반: '다시 요청' 안내가 나옴")
if any("해야겠" in t for t in said): bad.append("일반: 계획 글이 말로 샘")
if not said: bad.append("일반: 사용자가 아무 말도 못 들음(빈 화면)")
print("문제:", bad or "없음")
