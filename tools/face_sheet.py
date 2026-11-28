import glob, numpy as np, glfw
from OpenGL.GL import *
import live2d
from PIL import Image, ImageDraw, ImageFont
glfw.init(); glfw.window_hint(glfw.VISIBLE, glfw.FALSE)
W,H=900,1200
win=glfw.create_window(W,H,"t",None,None); glfw.make_context_current(win)
live2d.init(); live2d.glInit()
m=live2d.Model(); m.LoadModelJson(glob.glob("user_model/*/*.model3.json")[0]); m.Resize(W,H)
m.SetAutoBlink(False); m.SetAutoBreath(False)
def shot(setv, frames=40):
    m.ResetAllParameters()
    for _ in range(frames):
        live2d.clearBuffer(0.92,0.94,0.98,1); m.Update(1/60)
        for k,v in setv.items(): m.SetParamById(k,v)
        m.Draw()
    glFinish(); d=glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE)
    return Image.frombytes("RGBA",(W,H),d).transpose(Image.FLIP_TOP_BOTTOM).convert("RGB")
cases=[("기본",{}),("Param19=0.5",{"Param19":0.5}),("Param19=1",{"Param19":1}),("Param20=1",{"Param20":1}),("Param14=1",{"Param14":1}),("P19+P20",{"Param19":1,"Param20":1})]
# 얼굴 영역(캔버스 비율): 위에서 측정한 좌표를 900x1200 기준으로 환산
box=(int(W*0.30),int(H*0.17),int(W*0.80),int(H*0.62))
tiles=[]
for name,v in cases:
    im=shot(v).crop(box).resize((300,300)); d=ImageDraw.Draw(im); d.rectangle((0,0,300,22),fill=(0,0,0)); d.text((6,5),name,fill=(255,255,255)); tiles.append(im)
sheet=Image.new("RGB",(900,600)); 
for i,t in enumerate(tiles): sheet.paste(t,((i%3)*300,(i//3)*300))
sheet.save("shots/face_sheet.png"); print("saved",sheet.size)
live2d.dispose(); glfw.terminate()
