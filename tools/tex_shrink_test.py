import sys, os, time; sys.path.insert(0,"app")
import glfw, live2d, numpy as np
from OpenGL.GL import *
import crashlog; crashlog.install()
import overlay as O
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
w=glfw.create_window(480,720,"t",None,None); glfw.make_context_current(w)
mj="models/真寻2_GG/真寻2_GG.model3.json"
def render(path):
    live2d.init(); live2d.glInit(); m=live2d.Model(); m.LoadModelJson(path); m.Resize(480,720)
    for _ in range(6):
        glClearColor(0,0,0,0); glClear(GL_COLOR_BUFFER_BIT); m.Update(); m.Draw()
    d=glReadPixels(0,0,480,720,GL_RGBA,GL_UNSIGNED_BYTE); return np.frombuffer(d,np.uint8).reshape(720,480,4)[::-1].copy()
class Fake(O.Overlay):
    def __init__(self): pass
f=Fake(); f.size=[480,720]
# 1) 한도 충분(큰 GL) -> SAFE_TEX(4096) 로 축소
t0=time.time(); p1=f._prepare_safe_model(mj); print("1) 경로:",p1.replace(os.getcwd(),"."),"| %.1fs"%(time.time()-t0))
from PIL import Image
import json
tex=json.load(open(p1,encoding="utf-8"))["FileReferences"]["Textures"][0]
print("   축소 텍스처 크기:",Image.open(os.path.join(os.path.dirname(p1),tex)).size)
# 2) 캐시 재사용
t0=time.time(); p2=f._prepare_safe_model(mj); print("2) 캐시 재사용:",p2==p1,"| %.2fs"%(time.time()-t0))
# 3) GL 한도가 작은 환경(2048) 흉내
f._gl_max_texture=lambda:2048; p3=f._prepare_safe_model(mj)
print("3) 한도 2048:", Image.open(os.path.join(os.path.dirname(p3),tex)).size)
# 4) 렌더링 비교: 원본(8192) vs 4096 축소 vs 2048 축소 -> 모양이 같은지(알파 마스크 겹침 비율)
a=render(mj)[:,:,3]>40; b=render(p1)[:,:,3]>40; c=render(p3)[:,:,3]>40
iou=lambda x,y:(x&y).sum()/max(1,(x|y).sum())
print("4) 실루엣 일치도(IoU)  원본 vs 4096: %.4f | 원본 vs 2048: %.4f"%(iou(a,b),iou(a,c)))
print("   원본 불투명 픽셀",int(a.sum()),"| 4096",int(b.sum()),"| 2048",int(c.sum()))
# 5) 원본 파일을 건드리지 않았는지
print("5) 원본 텍스처 크기 유지:",Image.open("models/真寻2_GG/真寻2_GG.8192/texture_00.png").size)
