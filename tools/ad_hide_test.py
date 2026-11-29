# 광고 파츠 숨김 전/후 렌더링 비교 (모델 하단 배너 영역의 비배경 픽셀 수)
import sys, os; sys.path.insert(0,"app")
import glfw, live2d
from OpenGL.GL import *
from motion_engine import MotionEngine, find_ad_part_ids
import numpy as np
mj="models/真寻2_GG/真寻2_GG.model3.json"
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
w=glfw.create_window(480,720,"t",None,None); glfw.make_context_current(w)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(mj); m.Resize(480,720)
ads=find_ad_part_ids(mj); print("탐지된 광고 파츠:",ads)
eng=MotionEngine(m,{})
def shot(hide):
    eng.hidden_parts=ads if hide else []
    for _ in range(6):
        glClearColor(0,0,0,0); glClear(GL_COLOR_BUFFER_BIT)
        m.Update(); eng.update(1/60); eng.hide_parts() ; m.Draw()
    glReadBuffer(GL_BACK); d=glReadPixels(0,0,480,720,GL_RGBA,GL_UNSIGNED_BYTE)
    a=np.frombuffer(d,np.uint8).reshape(720,480,4)[::-1]; return a
a=shot(False); b=shot(True)
# 하단 영역(캐릭터 아래 띠)에서 불투명 픽셀 수
def band(img): return int((img[430:700,:,3]>40).sum())
print("하단 영역 불투명 픽셀: 숨김 전",band(a),"| 숨김 후",band(b))
from PIL import Image
Image.fromarray(np.concatenate([a,b],1)).save("shots/ad_before_after.png"); print("저장: shots/ad_before_after.png")
