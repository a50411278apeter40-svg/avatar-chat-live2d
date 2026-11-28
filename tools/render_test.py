import sys, glob, os, time
import glfw, numpy as np
from OpenGL.GL import *
import live2d
from PIL import Image
glfw.init()
glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
glfw.window_hint(glfw.CONTEXT_VERSION_MAJOR, 3); glfw.window_hint(glfw.CONTEXT_VERSION_MINOR, 3)
glfw.window_hint(glfw.OPENGL_PROFILE, glfw.OPENGL_COMPAT_PROFILE)
W,H=600,800
win=glfw.create_window(W,H,"t",None,None)
if not win: print("창 생성 실패"); sys.exit(1)
glfw.make_context_current(win)
print("GL:",glGetString(GL_VERSION),glGetString(GL_RENDERER))
live2d.init(); live2d.glInit()
m=live2d.Model()
path=glob.glob("user_model/*/*.model3.json")[0]
t=time.time(); m.LoadModelJson(path); print("모델 로드 %.1fs"%(time.time()-t))
m.Resize(W,H)
print("canvas",m.GetCanvasSize(),m.GetCanvasSizePixel(),"ppu",m.GetPixelsPerUnit())
print("param",m.GetParamCount(),"part",m.GetPartCount(),"drawable",len(m.GetDrawableIds()))
m.SetAutoBlink(False); m.SetAutoBreath(False)
for i in range(30):
    live2d.clearBuffer(0.9,0.93,0.98,1.0); m.Update(1/60); m.Draw()
glFinish()
data=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
im=Image.frombytes("RGBA",(W,H),data).transpose(Image.FLIP_TOP_BOTTOM); im.save("shots/10_user_model.png")
a=np.array(im.convert("RGB")).astype(int); bg=np.array([230,237,250])
mask=(np.abs(a-bg).sum(axis=2)>30); ys,xs=np.where(mask)
print("그려진 픽셀 %.1f%%"%(mask.mean()*100), "bbox x%d-%d y%d-%d"%(xs.min(),xs.max(),ys.min(),ys.max()) if len(xs) else "비어있음")
live2d.dispose(); glfw.terminate()
