"""안드로이드 도구 호출 점검(Audit.java)과 같은 5가지를 exe 에이전트로 시험한다. 실제 도구를 쓴다.
1 서버의 reasoning_content 가 생각 풍선에 나온다  2 서버가 {"input": ...} 로 감싼 인자가 도구에 닿는다  3 없는 도구 이름이면 목록을 알려 준다
4 토큰 한도로 끊긴 응답(finish_reason=length)의 도구는 실행하지 않고 연속 2번이면 멈춰 사용자에게 알린다(LangChain 이 잘린 JSON 을 보정해 돌려주므로 파일이 잘린 채 쓰일 수 있었다)
5 요청에 max_tokens 가 실린다 6 도구 결과 앞에 어느 호출의 것인지 표시가 모델에게만 붙고 저장 기록은 그대로다"""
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
                       on_thought=lambda k, t: th.append((k, t[:90])) if t and k not in ("wait_start", "wait_end") else None)
    bodies = [json.loads(r)["body"] for r in open(LOG, encoding="utf-8").read().splitlines()[a0:]]
    return agent, said, th, bodies
bad = []
def show(label, said, th, bodies): print(f"=== {label}\n  요청 {len(bodies)}회 | 생각 {th}\n  말 {said}")
# 1
ag, said, th, bd = run("SRV_REASON 지금 몇 시야"); show("1 reasoning_content", said, th, bd)
if not any(k == "think" and "datetime_info 도구를 써야 한다" in t for k, t in th): bad.append("1: 서버의 reasoning_content 가 생각 풍선에 안 나옴")
# 2
ag, said, th, bd = run("SRV_INPUT 2+3*4 계산해"); show("2 {input:...} 인자", said, th, bd)
obs = [t for k, t in th if k == "observe"]
if not obs or "14" not in obs[0] or "지원하지" in obs[0]: bad.append(f"2: {{input:...}} 인자가 도구에 안 닿음: {obs}")
# 3
ag, said, th, bd = run("SRV_NOTOOL 시간 알려줘"); show("3 없는 도구 이름", said, th, bd)
if len(bd) > 3 or any("전체 도구로 다시 요청" in t for k, t in th): bad.append(f"3: 없는 도구를 불렀다고 같은 요청을 또 보냄(요청 {len(bd)}회)")
tm = [m for m in ag.chat.messages if type(m).__name__ == "ToolMessage"]
if not tm or "datetime_info" not in str(tm[0].content) or "사용할 수 있는" not in str(tm[0].content): bad.append("3: 없는 도구일 때 쓸 수 있는 도구 목록을 안 알려 줌")
# 4: 끊긴 응답. 파일을 만들면 안 된다
target = pathlib.Path("a.txt"); 
from extra_tools import work_dir
wd = pathlib.Path(str(work_dir())); before = (wd / "a.txt").exists() if wd.exists() else False
ag, said, th, bd = run("SRV_LENGTH 파일에 길게 써줘"); show("4 잘린 응답", said, th, bd)
if (wd / "a.txt").exists() and not before: bad.append(f"4: 끊긴 응답의 write_file 이 잘린 내용으로 실제 실행돼 파일이 생김: {wd / 'a.txt'}")
if len(bd) > 3: bad.append(f"4: 끊긴 응답이 연속인데 계속 요청함({len(bd)}회)")
if not said or "끊겨" not in " ".join(said): bad.append("4: 연속으로 끊겼는데 사용자에게 알리는 문장이 없음")
if not any("실행하지 않았어요" in t for k, t in th if k == "note"): bad.append("4: 끊겨서 실행하지 않았다는 안내가 풍선에 없음")
# 5
mt = [b.get("max_completion_tokens") or b.get("max_tokens") for b in bd]      # LangChain 은 max_completion_tokens 로 보낸다(서버는 둘 다 읽고 이쪽이 우선)
if not all(mt) or min(mt) < 2000: bad.append(f"5: 요청에 최대 토큰이 없거나 작음: {mt}")
# 7: 동시 호출 2개. 결과가 호출 순서대로 모두 모델에 돌아가야 한다
ag, said, th, bd = run("SRV_PARALLEL 서울이랑 부산"); show("7 동시 호출", said, th, bd)
if not any("둘 다 확인했어요" in t for t in said): bad.append(f"7: 동시 호출의 결과가 순서대로 모델에 안 돌아감: {said}")
# 6: 모델에게 가는 메시지에는 라벨이 있고, 저장 기록에는 없다
ag, said, th, bd = run("SRV_REASON 지금 몇 시야")
sent_tool = [m for m in bd[-1]["messages"] if m.get("role") == "tool"]
print("6 모델이 받은 도구 결과:", [str(m.get("content"))[:70] for m in sent_tool])
if not sent_tool or not str(sent_tool[0]["content"]).startswith("다음은 datetime_info"): bad.append("6: 모델이 받은 도구 결과에 어느 호출의 것인지 표시가 없음")
stored = [str(m.content) for m in ag.chat.messages if type(m).__name__ == "ToolMessage"]
if any(c.startswith("다음은 ") for c in stored): bad.append("6: 라벨이 저장 기록에 남음")
print("\n문제:", bad or "없음")
