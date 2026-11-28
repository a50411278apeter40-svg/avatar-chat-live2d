# 통합 시험: 실제 오버레이/모션/TTS/립싱크/플레이어/말풍선 + 가짜 LLM(키 없음)
import os, sys, time, types, threading
os.environ["GEMINI_API_KEY"]="dummy"
sys.modules['sounddevice']=types.ModuleType('sounddevice')
sys.path.insert(0,"app")
import main as M
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessageChunk
from langchain_core.outputs import ChatGenerationChunk
class Fake(BaseChatModel):
    @property
    def _llm_type(self): return "fake"
    def bind_tools(self,t,**k): return self
    def _generate(self,*a,**k): raise NotImplementedError
    def _stream(self,messages,stop=None,run_manager=None,**kw):
        for p in ["[gest:wave][expr:happy]안녕하세요! 만나서 ","반가워요. [expr:neutral][gest:nod]네, ","무엇이든 물어보세요."]:
            yield ChatGenerationChunk(message=AIMessageChunk(content=p))
import agent as A
orig=A.ChatGoogleGenerativeAI
class FakeFactory:
    def __init__(self,**k): pass
    def bind_tools(self,t): return Fake()
class FakeFactory2:
    def __init__(self,**k): pass
    def bind_tools(self,t): return Fake()
A.ChatGoogleGenerativeAI=FakeFactory2
import tempfile, pathlib
_orig=A.AvatarAgent.__init__
A.AvatarAgent.__init__=lambda self,*a,**k:_orig(self,*a,history_dir=pathlib.Path(tempfile.mkdtemp())/'h',**k)
app=M.App()
log=[]; oh=app._handle
def spy(ev):
    k=ev[0]
    if k=="segment": log.append(("segment",ev[1].text,[a.get('name') for a in ev[1].actions],ev[2] is not None))
    elif k in("clip_start","turn_done","error"): log.append((k,getattr(ev[1],'text',None) if len(ev)>1 else None))
    oh(ev)
app._handle=spy
app.root.after(1500,lambda:app.ask("안녕"))
mouth=[]; 
of=app._frame
def f2():
    mouth.append(app.overlay.model.GetParamValueById("ParamMouthOpenY")); 
    if time.time()-t0>16: app.shutdown(); return
    of()
t0=time.time(); app._frame=f2
app.root.after(10,f2); app.root.mainloop()
for l in log: print(l)
import numpy as np; m=np.array(mouth)
print("프레임",len(m),"| 입 벌림 최대 %.2f, 0.1 이상 프레임 %.0f%%"%(m.max(),(m>0.1).mean()*100))
