# 이 모델에서 입 관련 파라미터가 실제로 입 모양을 얼마나 바꾸는지, 입 영역만 잘라 측정한다
import glob, numpy as np, glfw
from OpenGL.GL import *
import live2d
from PIL import Image
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
W,H=900,1200
win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
def shot(setv,frames=30):
    m.ResetAllParameters()
    for _ in range(frames):
        live2d.clearBuffer(0.92,0.94,0.98,1); m.Update(1/60)
        for k,v in setv.items(): m.SetParamById(k,v)
        m.Draw()
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return np.frombuffer(d,dtype=np.uint8).reshape(H,W,4)[::-1,:,:3].astype(int)
base=shot({})
# 입 영역: 이전 측정(480x640 기준 y324-342,x229-254)을 900x1200으로 환산해 여유있게
sx,sy=W/480,H/640; box=(int(200*sx),int(300*sy),int(285*sx),int(365*sy))
def region(a): return a[box[1]:box[3],box[0]:box[2]]
def chg(a): d=(np.abs(region(a)-region(base)).sum(axis=2)>40); ys,xs=np.where(d); return d.mean()*100,(xs.max()-xs.min() if len(xs) else 0,ys.max()-ys.min() if len(ys) else 0)
print("입 박스",box)
for name,v in [("OpenY 0.3",{"ParamMouthOpenY":0.3}),("OpenY 0.6",{"ParamMouthOpenY":0.6}),("OpenY 1.0",{"ParamMouthOpenY":1}),
               ("Form +1",{"ParamMouthForm":1}),("Form -1",{"ParamMouthForm":-1}),("Open1+Form+1",{"ParamMouthOpenY":1,"ParamMouthForm":1}),("Open1+Form-1",{"ParamMouthOpenY":1,"ParamMouthForm":-1}),
               ("Param20 0.5",{"Param20":0.5}),("Param20 1",{"Param20":1}),("Param19 1",{"Param19":1}),("Param19 1+Open1",{"Param19":1,"ParamMouthOpenY":1})]:
    p,(w,h)=chg(shot(v)); print(f"{name:14s} 입영역 변화 {p:5.1f}%  변화폭 {w}x{h}px")
live2d.dispose(); glfw.terminate()
