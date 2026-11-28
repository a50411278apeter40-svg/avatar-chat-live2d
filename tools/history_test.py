import sys,json,shutil,tempfile; sys.path.insert(0,"app")
from pathlib import Path
from langchain_core.messages import HumanMessage, AIMessage, ToolMessage
import chat_history as H
H.TRIGGER_CHARS=3000; H.KEEP_RECENT_TURNS=3
d=Path(tempfile.mkdtemp())/"history"
calls=[]
def summ(prev,tr): calls.append((prev,tr)); return (prev+" | " if prev else "")+f"요약{len(calls)}: 사용자가 {tr.count('사용자:')}번 요청"
h=H.ChatHistory(d,summarizer=summ)
def turn(i,tool=True,big=0):
    h.add(HumanMessage(content=f"질문{i} "+"가"*big))
    if tool:
        h.add(AIMessage(content="",tool_calls=[{"name":"screen_capture","args":{"n":i},"id":f"c{i}","type":"tool_call"}]))
        h.add(ToolMessage(content=[{"type":"text","text":f"화면{i}"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,"+"A"*5000}}],tool_call_id=f"c{i}",name="screen_capture"))
    h.add(AIMessage(content=f"답변{i}"))
    h.commit()
for i in range(3): turn(i,big=100)
print("1) 짧은 대화 요약 필요?",h.needs_summary(),"(False 여야 함)")
for i in range(3,9): turn(i,big=400)
print("2) 긴 대화 요약 필요?",h.needs_summary(),"(True)")
ok=h.summarize_if_needed(); print("   요약 실행:",ok,"| 호출수",len(calls))
print("   요약문:",h.summary)
m=h.messages; print("   남은 메시지",len(m),"| 첫 메시지 종류",type(m[0]).__name__,"(HumanMessage 여야 함)")
ids={c["id"] for x in m if isinstance(x,AIMessage) for c in (x.tool_calls or [])}; tids={x.tool_call_id for x in m if isinstance(x,ToolMessage)}
print("   도구호출/결과 짝 일치:",ids==tids, "| 남은 사용자 턴",sum(isinstance(x,HumanMessage) for x in m),"(=3)")
fm=h.for_model(); print("3) 모델 입력 앞부분:",type(fm[0]).__name__,fm[0].content[:30].replace("\n"," "),"|",type(fm[1]).__name__)
print("   이미지 base64 파일 저장 여부:", "AAAAA" in (d/"log.jsonl").read_text(encoding="utf-8"),"(False 여야 함) | log 줄수",sum(1 for _ in open(d/"log.jsonl",encoding="utf-8")))
# 재시작 복원
h2=H.ChatHistory(d,summarizer=summ); n=h2.load()
print("4) 재시작 복원:",n,"개 메시지 | 요약 유지:",h2.summary==h.summary,"| 사용자 턴",sum(isinstance(x,HumanMessage) for x in h2.messages))
# state 깨짐 -> log 복구
(d/"state.json").write_text("{깨진 json",encoding="utf-8"); h3=H.ChatHistory(d); print("5) state 깨짐 -> log 복구:",h3.load(),"개 | 첫 메시지",type(h3.messages[0]).__name__)
# 중간이 잘려 짝이 깨진 기록
bad=[AIMessage(content="",tool_calls=[{"name":"x","args":{},"id":"z","type":"tool_call"}]),ToolMessage(content="r",tool_call_id="z",name="x"),HumanMessage(content="q"),
     AIMessage(content="",tool_calls=[{"name":"x","args":{},"id":"y","type":"tool_call"}]),HumanMessage(content="r2")]
s=H.sanitize(bad); print("6) 깨진 짝 정리:",[type(x).__name__ for x in s],"(Human, Human)")
# 요약 실패
h4=H.ChatHistory(Path(tempfile.mkdtemp())/"h",summarizer=lambda p,t:(_ for _ in ()).throw(RuntimeError("api"))); 
for i in range(8): 
    h4.add(HumanMessage(content=f"q{i} "+"나"*500)); h4.add(AIMessage(content="a"*500))
r=[h4.summarize_if_needed() for _ in range(3)]
print("7) 요약 API 연속 실패 1,2회째는 원문 유지:",r[:2],len(h4.messages)==16,"| 3회째 발췌로 접음:",r[2],"| 원문은 log 에 보관:",sum(1 for _ in open(h4.log_path,encoding="utf-8"))==16)
