import sys,os,time; sys.path.insert(0,"app")
import extra_tools as X
tools,err=X.build_extra_tools(); T={t.name:t for t in tools}
print("총",len(tools),"개 | 실패:",err)
def kinds(r):
    if isinstance(r,list):
        out=[]
        for b in r:
            if b["type"]=="text": out.append("text")
            elif b["type"]=="image_url": out.append("image(%dKB)"%(len(b["image_url"]["url"])//1365))
            else: out.append(b["type"]+":"+b["mime_type"]+"(%dKB)"%(len(b["base64"])//1365))
        return out
    return str(r)[:200]
print("\n== media_info"); 
for f in ("vid.mp4","a.wav","img.png"): print(T["media_info"].invoke({"path":"media/"+f}).replace("\n"," | "))
print("\n== media_read 이미지");  r=T["media_read"].invoke({"path":"media/img.png"}); print(r[0]["text"]); print(kinds(r))
print("\n== media_read 오디오");  r=T["media_read"].invoke({"path":"media/a.wav"}); print(r[0]["text"]); print(kinds(r))
print("\n== media_read 영상(프레임6+소리)"); t0=time.time(); r=T["media_read"].invoke({"path":"media/vid.mp4","max_frames":6}); print(r[0]["text"] if isinstance(r,list) else r); print(kinds(r),"%.1fs"%(time.time()-t0))
print("\n== 없는 파일/잘못된 형식:",T["media_read"].invoke({"path":"x.xyz"})[:60], "|", T["media_read"].invoke({"path":"media/vid.mp4","kind":"image"})[:80])
print("\n== process_start(sleep) -> list -> info -> kill")
r=T["process_start"].invoke({"command":"sleep","arguments":"60","wait_seconds":0.5}); print(r)
pid=int(__import__("re").search(r"PID (\d+)",r).group(1))
print(T["process_list"].invoke({"name_filter":"sleep","limit":3}))
print(T["process_info"].invoke({"pid":pid}).replace("\n"," | ")[:260])
print(T["process_kill"].invoke({"pid":pid}))
print("종료 후:",T["process_list"].invoke({"name_filter":"sleep","limit":3}).split("\n")[0])
print("\n== 보호:", T["process_kill"].invoke({"pid":os.getpid()}), "|", T["process_kill"].invoke({"pid":1}))
print("\n== system_status:",T["system_status"].invoke({}).replace("\n"," | "))
print("\n== 위키:",T["wikipedia"].invoke({"query":"서울특별시"})[:140].replace("\n"," "))
print("\n== ddg:",T["duckduckgo_search"].invoke({"query":"python langchain"})[:260].replace("\n"," | "))
