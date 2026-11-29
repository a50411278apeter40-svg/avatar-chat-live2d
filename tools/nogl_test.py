# GL 창 생성이 전부 실패하는 윈레이터 상황을 흉내: glfw.create_window 가 항상 None, 가짜 LLM, 입력창은 실제 tkinter
import sys, os, time
sys.path.insert(0, "app")
import glfw
glfw.create_window = lambda *a, **k: None          # OpenGL 창 생성 전부 실패
os.environ["GEMINI_API_KEY"] = "dummy"
import agent as A
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.outputs import ChatGenerationChunk
from langchain_core.messages import AIMessageChunk
class M(BaseChatModel):
    @property
    def _llm_type(self): return "f"
    def bind_tools(self, t, **k): return self
    def _generate(self, *a, **k): raise NotImplementedError
    def _stream(self, m, stop=None, run_manager=None, **kw):
        yield ChatGenerationChunk(message=AIMessageChunk(content="네, 안녕하세요."))
class F:
    def __init__(self, **k): pass
    def bind_tools(self, t): return M()
A.ChatGoogleGenerativeAI = F
import main as MN
app = MN.App()
print("아바타 사용 가능:", app.avatar_ok, "| overlay:", type(app.overlay).__name__, "| engine:", type(app.engine).__name__)
t0 = time.time()
while time.time() - t0 < 3:
    app.root.update(); time.sleep(0.02)
print("tkinter 루프 3초 정상")
