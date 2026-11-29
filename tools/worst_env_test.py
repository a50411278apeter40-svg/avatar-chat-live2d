# 최악의 환경 흉내: OpenGL 창 생성 전부 실패 + miniaudio 임포트 실패 -> 그래도 앱이 뜨고 대화가 되어야 한다
import sys, os, time, builtins
sys.path.insert(0, "app")
import glfw
glfw.create_window = lambda *a, **k: None
_real = builtins.__import__
def _imp(name, *a, **k):
    if name == "miniaudio": raise ImportError("miniaudio DLL 로드 실패(시뮬레이션)")
    return _real(name, *a, **k)
builtins.__import__ = _imp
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
        yield ChatGenerationChunk(message=AIMessageChunk(content="[expr:happy]네, 안녕하세요. 잘 들려요?"))
class F:
    def __init__(self, **k): pass
    def bind_tools(self, t): return M()
A.ChatGoogleGenerativeAI = F
import main as MN
app = MN.App()
print("아바타:", app.avatar_ok, "| 오디오:", app.audio_ok, "| overlay:", type(app.overlay).__name__, "| player:", type(app.player).__name__, "| tts:", type(app.tts).__name__)
app.ask("안녕")
t0 = time.time(); shown = []
while time.time() - t0 < 6:
    app.root.update(); time.sleep(0.02)
    try: app._tick()
    except Exception as e: pass
print("히스토리 기록 수:", len(app.agent.chat.messages), "| 마지막 AI 응답:", [m.content for m in app.agent.chat.messages if m.type == "ai"][-1:])
