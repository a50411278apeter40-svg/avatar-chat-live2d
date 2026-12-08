import os, sys, pathlib, tempfile, warnings, time; warnings.filterwarnings("ignore")
os.environ["AVATAR_LLM_BASE_URL"] = "https://peterpeter8585-ai-workflow.hf.space/v1"
sys.path.insert(0, "/tmp/liv5/app")
from agent import AvatarAgent
from avatar_tools import ModelCatalog
cat = ModelCatalog.__new__(ModelCatalog); cat.name = "x"; cat.motions = {}; cat.expressions = {}; cat.describe = lambda: "-"
agent = AvatarAgent(cat, history_dir=pathlib.Path(tempfile.mkdtemp()))
print("도구", len(agent._tool_map), "개 | 시스템 프롬프트", len(agent.system.content), "자 | <tool_call> 규칙 포함:", "<tool_call>" in agent.system.content)
for q in sys.argv[1:]:
    said, th = [], []; t0 = time.time()
    agent.stream_reply(q, on_segment=lambda s: said.append(s.text) if s.text and s.kind == "say" else None,
                       on_thought=lambda k, t: th.append((k, t[:70])) if t and k not in ("wait_start", "wait_end") else None)
    print(f"\n=== {q} ({int(time.time()-t0)}s)\n  호출: {[t for k, t in th if k == 'act']}\n  결과: {[t for k, t in th if k == 'observe']}\n  말: {said}")
    leaked = [s for s in said if 'tool_call' in s.lower() or '<turn' in s]
    if leaked: print("  ⚠ 샘:", leaked)
