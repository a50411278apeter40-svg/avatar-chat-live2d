import glob, numpy as np, glfw
from OpenGL.GL import *
import live2d
from PIL import Image
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
W,H=480,640
win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
def grab():
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return np.array(Image.frombytes("RGBA",(W,H),d).transpose(Image.FLIP_TOP_BOTTOM).convert("RGB")).astype(int)
def run(order,val):
    m.ResetAllParameters()
    for _ in range(30):
        live2d.clearBuffer(0.92,0.94,0.98,1)
        if order=="set_before":
            m.SetParamById("ParamAngleX",val); m.Update(1/60)
        elif order=="set_after":
            m.Update(1/60); m.SetParamById("ParamAngleX",val)
        elif order=="add_after":
            m.Update(1/60); m.AddParamById("ParamAngleX",val)
        m.Draw()
    rb=m.GetParamValueById("ParamAngleX")
    return grab(),rb
base,_=run("set_before",0.0)
for order in ["set_before","set_after","add_after"]:
    a,rb=run(order,30.0); d=(np.abs(a-base).sum(axis=2)>40)
    print(f"{order:11s} 읽은값={rb:6.2f}  화면변화 {d.mean()*100:.2f}%")
# 비교: 수동 Update 대신 인자 없는 Update()
m.ResetAllParameters()
for _ in range(30):
    live2d.clearBuffer(0.92,0.94,0.98,1); m.SetParamById("ParamAngleX",30.0); m.Update(); m.Draw()
a=grab(); print("Update() 인자없음 변화 %.2f%%"%((np.abs(a-base).sum(axis=2)>40).mean()*100), "값",m.GetParamValueById("ParamAngleX"))
live2d.dispose(); glfw.terminate()
