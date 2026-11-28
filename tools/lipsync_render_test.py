# 립싱크 타임라인을 사용자 모델에 적용해 '실제 화면의 입 높이'가 타임라인과 일치하는지 측정한다
import sys, glob, asyncio, numpy as np, glfw, edge_tts, miniaudio
sys.path.insert(0,"app")
from OpenGL.GL import *
import live2d
from lipsync import analyze, refine_with_words
from motion_engine import MotionEngine
async def tts(t,v):
    buf=bytearray(); wb=[]
    async for ch in edge_tts.Communicate(t,v,boundary="WordBoundary").stream():
        if ch["type"]=="audio": buf+=ch["data"]
        elif ch["type"]=="WordBoundary": wb.append((ch["text"],ch["offset"]/1e7,ch["duration"]/1e7))
    return bytes(buf),wb
mp3,wb=asyncio.run(tts("안녕하세요! 만나서 반가워요.","ko-KR-SunHiNeural"))
d=miniaudio.decode(mp3,output_format=miniaudio.SampleFormat.SIGNED16,nchannels=1,sample_rate=24000)
track=refine_with_words(analyze(np.array(d.samples,dtype=np.int16),24000),wb)
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
W,H=900,1200; win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
E=MotionEngine(m)
sx,sy=W/480,H/640; x0,y0,x1,y1=int(215*sx),int(318*sy),int(270*sx),int(352*sy)   # 입 주변
def grab():
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return np.frombuffer(d,dtype=np.uint8).reshape(H,W,4)[::-1,:,:3].astype(int)
closed=None; rows=[]
m.ResetAllParameters()
E.set_speaking(True)
FPS=30; N=int(track.duration*FPS)
for f in range(N):
    t=f/FPS
    live2d.clearBuffer(0.92,0.94,0.98,1); m.Update(1/FPS)
    o,form=track.at(t); E.set_voice_level(0)      # 엔진의 음량 립싱크는 끄고 타임라인 값으로 직접 구동
    # 측정 순도를 위해 idle 은 끄고 입만 구동
    m.SetParamById("ParamMouthOpenY",float(o))     # 립싱크는 엔진 이후에 최종 덮어쓰기
    m.Draw()
    g=grab()[y0:y1,x0:x1]
    if closed is None and o<0.01: closed=g.copy()
    rows.append((t,o,g))
# 입 높이 = 닫힌 입 대비 변한 픽셀이 차지하는 세로 범위
hs=[]
for t,o,g in rows:
    dd=(np.abs(g-closed).sum(axis=2)>60); ys=np.where(dd.any(axis=1))[0]
    hs.append(float(len(ys)))
o_arr=np.array([r[1] for r in rows]); h_arr=np.array(hs)
corr=np.corrcoef(o_arr,h_arr)[0,1]
print(f"프레임 {N}개 | 타임라인 입 벌림 vs 실제 화면 입 높이(px) 상관계수 = {corr:.3f}")
print("입 벌림(타임라인): ","".join(" .:-=+*#%@"[min(9,int(v*9.99))] for v in o_arr))
print("실제 화면 입 높이: ","".join(" .:-=+*#%@"[min(9,int(v/max(1,h_arr.max())*9.99))] for v in h_arr))
print("화면에서 입이 닫힌 프레임 비율 %.0f%% (타임라인 닫힘 %.0f%%)"%((h_arr<2).mean()*100,(o_arr<0.05).mean()*100))
live2d.dispose(); glfw.terminate()
