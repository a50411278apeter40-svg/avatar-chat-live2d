import glob, sys, numpy as np, glfw
from OpenGL.GL import *
import live2d
from PIL import Image
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
W,H=480,640
win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
ids=m.GetParamIds()
for i,pid in enumerate(ids):
    if pid in("Param19","Param20","Param14","ParamMouthForm","ParamCheek","ParamBreath","ParamHairBack"):
        print(pid,"min",m.GetParamMinByIndex(i),"max",m.GetParamMaxByIndex(i),"default",m.GetParamDefaultByIndex(i))
def shot(name,setv):
    m.ResetAllParameters()
    for k,v in setv.items(): m.SetParamById(k,v)
    for _ in range(8): live2d.clearBuffer(0.92,0.94,0.98,1); m.Update(1/60); m.Draw()
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return np.array(Image.frombytes("RGBA",(W,H),d).transpose(Image.FLIP_TOP_BOTTOM).convert("RGB")).astype(int)
base=shot("base",{})
for pid in ["Param19","Param20","Param14"]:
    i=ids.index(pid); lo,hi=m.GetParamMinByIndex(i),m.GetParamMaxByIndex(i)
    for v in (lo,hi):
        a=shot(pid,{pid:v}); d=(np.abs(a-base).sum(axis=2)>40)
        ys,xs=np.where(d)
        print(f"{pid}={v}: 변화 {d.mean()*100:.2f}%", f"영역 y{ys.min()}-{ys.max()} x{xs.min()}-{xs.max()}" if len(ys) else "변화없음")
live2d.dispose(); glfw.terminate()
