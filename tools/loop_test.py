# 한 스레드에서 tkinter(after) + glfw 렌더를 같이 돌려도 프레임/UI 응답이 유지되는지 측정
import sys, time, tkinter as tk, statistics
sys.path.insert(0,"app")
from overlay import Overlay, find_model_json
from motion_engine import MotionEngine
from pathlib import Path
root=tk.Tk(); root.withdraw()
o=Overlay(find_model_json(Path("user_model")),mode="solid"); E=MotionEngine(o.model)
bubble=tk.Toplevel(root); bubble.overrideredirect(True); bubble.attributes("-topmost",True)
lab=tk.Label(bubble,text="안녕하세요! 테스트 말풍선입니다.",font=("TkDefaultFont",14),padx=14,pady=10,bg="white"); lab.pack()
frames=[]; ui_ticks=[]; last=[time.time()]; start=time.time()
def frame():
    now=time.time(); dt=now-last[0]; last[0]=now; frames.append(dt)
    o.poll(); o.begin_frame(min(dt,0.05)); E.update(min(dt,0.05)); o.end_frame()
    ax,ay=o.head_anchor(); bw=bubble.winfo_reqwidth(); bh=bubble.winfo_reqheight()
    bubble.geometry(f"+{ax-bw//2}+{ay-bh-10}")                 # 말풍선이 머리 위를 따라다님
    if now-start<4: root.after(1,frame)
    else: root.quit()
def ui():                                                      # UI 타이머가 제때 불리는지
    ui_ticks.append(time.time())
    if time.time()-start<4: root.after(50,ui)
root.after(1,frame); root.after(50,ui); root.mainloop()
fps=len(frames)/ (frames and sum(frames)); d=[1000*x for x in frames]
gaps=[1000*(b-a) for a,b in zip(ui_ticks,ui_ticks[1:])]
print(f"렌더 {len(frames)}프레임 | 평균 {fps:.0f}fps | 프레임간격 중앙 {statistics.median(d):.1f}ms 최대 {max(d):.1f}ms")
print(f"UI 타이머(50ms 목표) 간격: 평균 {sum(gaps)/len(gaps):.0f}ms 최대 {max(gaps):.0f}ms  -> UI 응답 {'정상' if max(gaps)<200 else '지연'}")
print("말풍선 위치:",bubble.winfo_geometry(),"| 아바타 머리 앵커:",o.head_anchor())
o.close()
