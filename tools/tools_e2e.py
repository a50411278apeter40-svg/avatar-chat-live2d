# 새 도구들이 에이전트 루프에서 실제로 호출/반환되는지 검증 (가짜 LLM, 실제 도구)
import os, sys, types
sys.path.insert(0,"app")
os.environ["DISPLAY"]=os.environ.get("DISPLAY",":99")
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessageChunk, ToolMessage
from langchain_core.outputs import ChatGenerationChunk
import agent as A
from avatar_tools import scan_model
from pathlib import Path

PLAN=[ [("write_file",{"file_path":"memo.txt","text":"안녕 파일"})],
       [("screen_capture",{})],
       [("media_read",{"path":"media/img.png"})],
       [("media_read",{"path":"media/a.wav"})],
       [("media_read",{"path":"media/vid.mp4","max_frames":4})],
       [("process_list",{"name_filter":"python","limit":3})],
       [("system_status",{})],
       [("arxiv",{"query":"1706.03762"})],
       [("wikipedia",{"query":"서울특별시"})],
       [("google_search",{"query":"서울 날씨","num_results":3})],
       [] ]
class Fake(BaseChatModel):
    step:int=0
    @property
    def _llm_type(self): return "fake"
    def bind_tools(self,t,**k): return self
    def _generate(self,*a,**k): raise NotImplementedError
    def _stream(self,messages,stop=None,run_manager=None,**kw):
        calls=PLAN[min(self.step,len(PLAN)-1)]; self.step+=1
        # 직전 ToolMessage 에 이미지가 실제로 들어왔는지 기록
        tm=[m for m in messages if isinstance(m,ToolMessage)]
        if tm:
            c=tm[-1].content
            kinds=sorted({p.get("type") for p in c if isinstance(p,dict)}) if isinstance(c,list) else []
            print(f"  [모델이 받은 직전 결과] {tm[-1].name}: 블록={kinds or '문자열'} | {str(c if not kinds else c[0].get('text'))[:80]!r}")
        if calls:
            yield ChatGenerationChunk(message=AIMessageChunk(content="",tool_call_chunks=[
                {"name":n,"args":__import__('json').dumps(a),"id":f"c{self.step}_{i}","index":i} for i,(n,a) in enumerate(calls)]))
        else:
            yield ChatGenerationChunk(message=AIMessageChunk(content="[expr:happy]모든 도구를 확인했어요."))
class F:
    def __init__(self,**k): pass
    def bind_tools(self,t): self.tools=t; return Fake()
A.ChatGoogleGenerativeAI=F
A.MAX_TOOL_ROUNDS=len(PLAN)
cat=scan_model(Path("models/真寻2_GG"))
ag=A.AvatarAgent("dummy",cat)
print("추가 도구 로드 실패:",ag.extra_errors,"| 총 도구:",len(ag._tools))
segs=[]; out=ag.stream_reply("테스트",on_segment=lambda s:segs.append(s))
print("최종 발화:",out)
imgs=sum(1 for m in ag.history if isinstance(m,ToolMessage) and isinstance(m.content,list))
print("히스토리에 남은 이미지 ToolMessage 수(최근 2장만 유지돼야 함):",imgs)
print("workspace/memo.txt:",Path("workspace/memo.txt").read_text(encoding="utf-8") if Path("workspace/memo.txt").exists() else "없음")
