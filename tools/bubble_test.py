import sys, time, tkinter as tk, subprocess
sys.path.insert(0,"app")
from pathlib import Path
from overlay import Overlay, find_model_json
from motion_engine import MotionEngine
from bubble import Bubble
root=tk.Tk(); root.withdraw()
o=Overlay(find_model_json(Path("user_model")),mode="solid"); E=MotionEngine(o.model); b=Bubble(root)
print("투명 모서리 지원:",b.transparent_ok,"| 사용 폰트:",b.font.actual("family"))
texts=["안녕하세요! 만나서 반가워요.","오늘은 날씨가 정말 좋아서 산책을 하고 싶은 기분이에요. 같이 나가 볼까요? Thank you very much!"]
t0=time.time(); last=[t0]; idx=[0]; shot=[False]
b.show(texts[0],2.0)
def frame():
    now=time.time(); dt=min(0.05,now-last[0]); last[0]=now
    o.poll(); o.begin_frame(dt); E.update(dt); o.end_frame()
    b.set_anchor(*o.head_anchor())
    el=now-t0
    if el>2.6 and idx[0]==0: idx[0]=1; b.show(texts[1],4.0)
    if el>4.2 and not shot[0]:
        shot[0]=True; root.update()
        from PIL import ImageGrab; ImageGrab.grab(xdisplay=None).save("/tmp/bubble_shot.png")
    if el<6.0: root.after(2,frame)
    else: root.quit()
root.after(1,frame); root.mainloop()
print("말풍선 창:",b.win.winfo_geometry(),"| 글자 표시 진행:",b.shown,"/",len(b.text),"| 아바타 앵커:",o.head_anchor())
o.close()
