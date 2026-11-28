import sys, glob, math, numpy as np, glfw
sys.path.insert(0,"app")
from OpenGL.GL import *
import live2d
from motion_engine import MotionEngine
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
W,H=360,480
win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
E=MotionEngine(m)
def frame(dt=1/60):
    live2d.clearBuffer(0.92,0.94,0.98,1); m.Update(dt); E.update(dt); m.Draw()
def grab():
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return np.frombuffer(d,dtype=np.uint8).reshape(H,W,4)[:,:,:3].astype(int)
watch=["ParamAngleX","ParamAngleY","ParamAngleZ","ParamEyeLOpen","ParamMouthOpenY","ParamBreath","ParamBodyAngleY"]
rec={w:[] for w in watch}; diffs=[]; prev=None; events=[]
T=12
for f in range(T*60):
    t=f/60
    if f==60: E.play_gesture("nod",0.8); events.append((1.0,"nod"))
    if f==180: E.set_expression("surprised",0.9); events.append((3.0,"surprised"))
    if f==300: E.play_gesture("tilt_head",0.7); events.append((5.0,"tilt"))
    if f==420: E.set_speaking(True); events.append((7.0,"speak"))
    if E.speaking: E.set_voice_level(max(0,0.5+0.4*math.sin(t*14)+0.1*math.sin(t*31)))
    if f==600: E.set_speaking(False); E.set_voice_level(0); E.set_expression("neutral"); events.append((10.0,"end"))
    frame()
    if f%2==0:
        g=grab()
        if prev is not None: diffs.append((np.abs(g-prev).sum(axis=2)>40).mean()*100)
        prev=g
    for w in watch: rec[w].append(m.GetParamValueById(w))
def st(a): 
    a=np.array(a); return f"min {a.min():6.2f} max {a.max():6.2f} 프레임최대변화 {np.abs(np.diff(a)).max():.3f}"
for w in watch: print(f"{w:16s}",st(rec[w]))
d=np.array(diffs); print("화면 프레임간 변화(%%): 평균 %.3f 최대 %.3f 정지(<0.0005)프레임 %d/%d"%(d.mean(),d.max(),(d<0.0005).sum(),len(d)))
bad=[w for w in watch if not np.all(np.isfinite(rec[w]))]; print("NaN:", bad or "없음")
eye=np.array(rec["ParamEyeLOpen"]); print("눈 깜빡임 횟수:",int(((eye[1:]<0.35)&(eye[:-1]>=0.35)).sum()))
live2d.dispose(); glfw.terminate()
