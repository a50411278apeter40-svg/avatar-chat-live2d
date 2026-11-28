import os,sys,tempfile,time; sys.path.insert(0,"app")
from pathlib import Path
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessageChunk, AIMessage, ToolMessage, HumanMessage
from langchain_core.outputs import ChatGenerationChunk, ChatGeneration, ChatResult
import agent as A, chat_history as H
from avatar_tools import scan_model
H.TRIGGER_CHARS=2500; H.KEEP_RECENT_TURNS=2
SEEN=[]
class Fake(BaseChatModel):
    kind:str="chat"; n:int=0
    @property
    def _llm_type(self): return "fake"
    def bind_tools(self,t,**k): return self
    def _generate(self,messages,stop=None,run_manager=None,**kw):   # 요약기(invoke) 경로
        SEEN.append(("summ",messages[-1].content[:60]))
        return ChatResult(generations=[ChatGeneration(message=AIMessage(content="[요약] 사용자는 도구를 시험 중. 파일 memo.txt 작성함."))])
    def _stream(self,messages,stop=None,run_manager=None,**kw):
        # 모델이 받은 입력이 Gemini 규칙(도구호출/결과 짝, 사용자로 시작)을 지키는지 검사
        body=[m for m in messages if m.type!="system"]
        assert body[0].type=="human", "첫 메시지가 사용자 발화가 아님"
        ids={c["id"] for m in body if isinstance(m,AIMessage) for c in (m.tool_calls or [])}
        tids={m.tool_call_id for m in body if isinstance(m,ToolMessage)}
        assert ids==tids, f"도구 짝 불일치 {ids^tids}"
        SEEN.append(("chat",len(body),body[0].content[:20].replace("\n"," ")))
        last=body[-1]
        if isinstance(last,HumanMessage) and "도구" in str(last.content):
            yield ChatGenerationChunk(message=AIMessageChunk(content="",tool_call_chunks=[{"name":"system_status","args":"{}","id":f"t{len(SEEN)}","index":0}]))
        else:
            yield ChatGenerationChunk(message=AIMessageChunk(content="알겠어요. "+"답"*300))
class F:
    def __init__(self,**k): self.t=k.get("temperature")
    def bind_tools(self,t): return Fake()
    def invoke(self,m,**k): return Fake()._generate(m).generations[0].message
    def stream(self,*a,**k): raise RuntimeError
A.ChatGoogleGenerativeAI=F
cat=scan_model(Path("models/真寻2_GG")); hd=Path(tempfile.mkdtemp())/"history"
ag=A.AvatarAgent("x",cat,history_dir=hd); print("1) 최초 시작 복원 수:",ag.restored)
for i in range(3): ag.stream_reply(f"도구 써서 상태 알려줘 {i} "+"질"*200,on_segment=lambda s:None)
print("2) 3턴 후 메시지",len(ag.chat.messages),"| 요약 있음:",bool(ag.chat.summary))
for i in range(4): ag.stream_reply(f"일반 질문 {i} "+"문"*200,on_segment=lambda s:None)
if ag._sum_thread: ag._sum_thread.join(10)
print("3) 7턴 후 요약 발동:",bool(ag.chat.summary),"| 요약:",ag.chat.summary[:40],"| 남은 메시지",len(ag.chat.messages),"| 요약된 턴",ag.chat.summarized_turns)
ag.stream_reply("요약 이후 질문입니다",on_segment=lambda s:None); print("4) 요약 후 다음 턴 정상 응답(예외 없음)")
ag2=A.AvatarAgent("x",cat,history_dir=hd); print("5) 재시작 복원:",ag2.restored,"개 | 요약 유지:",ag2.chat.summary==ag.chat.summary)
ag2.stream_reply("재시작 후 질문",on_segment=lambda s:None)
print("   재시작 후 모델 입력 첫 메시지:",[x for x in SEEN if x[0]=="chat"][-1][2])
n=sum(1 for _ in open(hd/"log.jsonl",encoding="utf-8")); print("6) log.jsonl 줄 수(전체 보관):",n,"| 요약기록:",sum(1 for _ in open(hd/"summaries.jsonl",encoding="utf-8")),"회")
ag2.reset(); print("7) /초기화 후: 메시지",len(ag2.chat.messages),"| log 유지:",sum(1 for _ in open(hd/"log.jsonl",encoding="utf-8"))==n)
