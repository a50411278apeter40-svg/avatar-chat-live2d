import os, sys, time, tempfile, importlib
sys.path.insert(0, "/tmp/liv5/app")
# 로그를 임시 폴더로, 사본 폴더도 임시로 돌려 시험한다
tmp = tempfile.mkdtemp(); mir = tempfile.mkdtemp()
import crashlog
crashlog.HANG_SECONDS = 2
crashlog._pick_dir = lambda: __import__("pathlib").Path(tmp)
crashlog._phone_visible_dir = lambda: (__import__("pathlib").Path(mir) / "AvatarChat_logs") if (os.makedirs(os.path.join(mir, "AvatarChat_logs"), exist_ok=True) or True) else None
crashlog.install()
bad = []
# 1) 정상 흐름: 단계가 제때 오면 스택이 안 남는다
crashlog.step("A"); time.sleep(0.7); crashlog.step("B"); time.sleep(0.7); crashlog.disarm_watchdog(); time.sleep(3)
hs = open(os.path.join(tmp, "hang_stacks.txt"), encoding="utf-8").read()
if "Thread" in hs or "most recent call first" in hs: bad.append("정상 흐름에서 멈춤으로 오인함")
# 2) 일부러 멈춤: 시한 안에 다음 단계가 없으면 스택이 남고, 어디서 멈췄는지 보인다
crashlog.step("C: 멈춤 시험"); 
def stuck_here():
    time.sleep(3.5)
stuck_here()
hs = open(os.path.join(tmp, "hang_stacks.txt"), encoding="utf-8").read()
if "stuck_here" not in hs: bad.append("멈춘 위치(stuck_here)가 스택에 안 남음")
if "most recent call first" not in hs: bad.append("스택 덤프 형식 없음")
# 3) 사본: 몇 초 안에 폰에서 보이는 폴더에 파일이 생긴다
time.sleep(5.5)
names = os.listdir(os.path.join(mir, "AvatarChat_logs")) if os.path.exists(os.path.join(mir, "AvatarChat_logs")) else []
for need in ("trace.txt", "app.log", "hang_stacks.txt", "읽어보세요.txt"):
    if need not in names: bad.append("사본에 없음: " + need)
mt = open(os.path.join(mir, "AvatarChat_logs", "trace.txt"), encoding="utf-8").read() if "trace.txt" in names else ""
if "C: 멈춤 시험" not in mt: bad.append("사본 trace 에 마지막 단계가 없음")
print("사본 파일:", sorted(names)); print("hang_stacks 일부:\n" + "\n".join(hs.splitlines()[-8:]))
print("문제:", bad or "없음")
