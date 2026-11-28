import sys, time, numpy as np
sys.path.insert(0,"app")
from OpenGL.GL import *
from overlay import Overlay, find_model_json
from motion_engine import MotionEngine
mj=find_model_json(__import__("pathlib").Path("user_model")); print("모델:",mj)
o=Overlay(mj,mode=sys.argv[1] if len(sys.argv)>1 else "auto")
print("선택된 모드:",o.mode,"| 창 크기",o.size,"| 위치",o.window_rect(),"| 머리 앵커",o.head_anchor())
E=MotionEngine(o.model)
t=time.time(); n=0
while n<90:
    o.poll(); now=time.time(); dt=now-t; t=now
    o.begin_frame(max(dt,1/60)); E.update(max(dt,1/60)); o.end_frame(); n+=1
fw,fh=o.size; glFinish()
d=np.frombuffer(glReadPixels(0,0,fw,fh,GL_RGBA,GL_UNSIGNED_BYTE),dtype=np.uint8).reshape(fh,fw,4)
a=d[:,:,3]; rgb=d[:,:,:3]
key=(np.abs(rgb.astype(int)-np.array([255,0,255])).sum(axis=2)<12)
print("알파: 투명 %.0f%% 불투명 %.0f%% | 마젠타(색상키) 픽셀 %.0f%%"%((a==0).mean()*100,(a==255).mean()*100,key.mean()*100))
o.close()
