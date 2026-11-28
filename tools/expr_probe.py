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
def shot(setv, frames=40):
    m.ResetAllParameters()
    for _ in range(frames):
        live2d.clearBuffer(0.92,0.94,0.98,1); m.Update(1/60)
        for k,v in setv.items(): m.SetParamById(k,v)   # Update 이후, Draw 직전
        m.Draw()
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return np.array(Image.frombytes("RGBA",(W,H),d).transpose(Image.FLIP_TOP_BOTTOM).convert("RGB")).astype(int)
base=shot({}); base2=shot({})
print("잡음(같은 설정 재촬영): %.3f%%"%((np.abs(base-base2).sum(axis=2)>40).mean()*100))
tests={"P19=1":{"Param19":1},"P20=1":{"Param20":1},"P14=1":{"Param14":1},"P19+P20":{"Param19":1,"Param20":1},
 "눈웃음L":{"ParamEyeLSmile":1},"눈웃음R":{"ParamEyeRSmile":1},"볼":{"ParamCheek":1},"입꼬리올림":{"ParamMouthForm":1},"입꼬리내림":{"ParamMouthForm":-1},
 "입벌림+올림":{"ParamMouthOpenY":1,"ParamMouthForm":1},"눈썹Form":{"ParamBrowLForm":1,"ParamBrowRForm":1},"눈썹X":{"ParamBrowLX":1,"ParamBrowRX":1},"눈썹Y-":{"ParamBrowLY":-1,"ParamBrowRY":-1}}
for k,v in tests.items():
    a=shot(v); d=(np.abs(a-base).sum(axis=2)>40); ys,xs=np.where(d)
    print(f"{k:8s} 변화 {d.mean()*100:5.2f}%", f"y{ys.min()}-{ys.max()} x{xs.min()}-{xs.max()}" if len(ys) else "없음")
    Image.fromarray(a.astype('uint8')).save(f"shots/e_{k}.png")
Image.fromarray(base.astype('uint8')).save("shots/e_base.png")
live2d.dispose(); glfw.terminate()
