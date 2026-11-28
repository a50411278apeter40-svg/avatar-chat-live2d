import glob, numpy as np, glfw
from OpenGL.GL import *
import live2d
glfw.init()
glfw.window_hint(glfw.VISIBLE, glfw.FALSE); glfw.window_hint(glfw.TRANSPARENT_FRAMEBUFFER, glfw.TRUE)
glfw.window_hint(glfw.DECORATED, glfw.FALSE); glfw.window_hint(glfw.FLOATING, glfw.TRUE)
glfw.window_hint(glfw.ALPHA_BITS, 8)
W,H=300,400
win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
print("투명 프레임버퍼 지원:",glfw.get_window_attrib(win,glfw.TRANSPARENT_FRAMEBUFFER))
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
for _ in range(20):
    live2d.clearBuffer(0,0,0,0); m.Update(1/60); m.Draw()
glFinish(); d=np.frombuffer(glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE),dtype=np.uint8).reshape(H,W,4)
a=d[:,:,3]
print("알파 분포: 완전투명(0) %.1f%% | 반투명 %.1f%% | 불투명(255) %.1f%%"%((a==0).mean()*100,((a>0)&(a<255)).mean()*100,(a==255).mean()*100))
ys,xs=np.where(a>10); print("캐릭터 영역(알파>10) bbox x%d-%d y%d-%d"%(xs.min(),xs.max(),ys.min(),ys.max()))
# 투명 영역의 RGB 가 검정이 아니라 premultiplied 인지(번짐/테두리 검사): 반투명 가장자리 평균색
edge=(a>0)&(a<255); print("가장자리 픽셀 수",int(edge.sum()),"| 가장자리 평균 RGB",d[edge][:,:3].mean(axis=0).round(0).tolist() if edge.any() else None)
live2d.dispose(); glfw.terminate()
