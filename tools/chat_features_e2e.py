"""대화 분리·삭제·파일 업로드·멀티모달·파일 리더 도구를 가짜 LLM으로 end-to-end 검증한다."""
import os, sys, tempfile, shutil, json
sys.path.insert(0, "app")
from pathlib import Path
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessageChunk, AIMessage, ToolMessage, HumanMessage
from langchain_core.outputs import ChatGenerationChunk, ChatGeneration, ChatResult
import agent as A
from avatar_tools import scan_model
from PIL import Image

RECEIVED = []          # 모델이 실제로 받은 마지막 사용자 메시지 콘텐츠
TOOL_RESULTS = []      # 모델이 받은 도구 결과


class Fake(BaseChatModel):
    @property
    def _llm_type(self): return "fake"
    def bind_tools(self, t, **k): return self
    def _generate(self, messages, stop=None, run_manager=None, **kw):
        return ChatResult(generations=[ChatGeneration(message=AIMessage(content="[요약] 요약문"))])
    def _stream(self, messages, stop=None, run_manager=None, **kw):
        body = [m for m in messages if m.type != "system"]
        assert body[0].type == "human"
        ids = {c["id"] for m in body if isinstance(m, AIMessage) for c in (m.tool_calls or [])}
        tids = {m.tool_call_id for m in body if isinstance(m, ToolMessage)}
        assert ids == tids, f"도구 짝 불일치 {ids ^ tids}"
        last = body[-1]
        if isinstance(last, HumanMessage):
            RECEIVED.append(last.content)
            txt = last.content if isinstance(last.content, str) else " ".join(p.get("text", "") for p in last.content if isinstance(p, dict) and p.get("type") == "text")
            if "READ:" in txt:                      # 모델이 read_uploaded_file 도구를 부른다
                name = txt.split("READ:")[1].split()[0]
                yield ChatGenerationChunk(message=AIMessageChunk(content="", tool_call_chunks=[{"name": "read_uploaded_file", "args": json.dumps({"name": name}), "id": "r1", "index": 0}]))
                return
        if isinstance(last, ToolMessage):
            TOOL_RESULTS.append(last.content if isinstance(last.content, str) else str(last.content))
            yield ChatGenerationChunk(message=AIMessageChunk(content="파일을 읽었어요."))
            return
        yield ChatGenerationChunk(message=AIMessageChunk(content="[expr:happy]알겠어요. 확인했어요."))


class F:
    def __init__(self, **k): pass
    def bind_tools(self, t): return Fake()
    def invoke(self, m, **k): return Fake()._generate(m).generations[0].message
    def stream(self, *a, **k): raise RuntimeError


A.ChatGoogleGenerativeAI = F
ok = True
def chk(name, cond, info=""):
    global ok; ok &= bool(cond); print(("통과" if cond else "실패"), name, ("| " + str(info)[:110].replace("\n", " / ")) if info else "")

work = Path(tempfile.mkdtemp()); hd = work / "history"
# 샘플 파일
Image.new("RGB", (800, 600), (30, 120, 220)).save(work / "사진.png")
import docx, openpyxl
d = docx.Document(); d.add_paragraph("계약서 본문: 총액은 삼백만원입니다."); d.save(work / "계약서.docx")
wb = openpyxl.Workbook(); wb.active.append(["항목", "금액"]); wb.active.append(["식비", 12000]); wb.save(work / "가계부.xlsx")
open(work / "메모.txt", "w", encoding="utf-8").write("메모 내용입니다")

cat = scan_model(Path("models/真寻2_GG"))
ag = A.AvatarAgent("x", cat, history_dir=hd)
chk("시작: 대화 1개(새 대화)", len(ag.conversations()) == 1 and ag.conversations()[0]["title"] == "새 대화")
chk("도구에 업로드 리더 포함", all(n in ag._tool_map for n in ("read_uploaded_file", "list_uploaded_files", "calculator", "weather", "translate_text", "fetch_webpage")), len(ag._tool_map))

# 1) 대화 A: 일반 질문 -> 자동 제목
c1 = ag.current_id()
ag.stream_reply("파이썬 리스트 정렬 방법 알려줘", on_segment=lambda s: None)
chk("대화A 자동 제목", ag.conversations()[0]["title"].startswith("파이썬 리스트"), ag.conversations()[0]["title"])

# 2) 대화 B: 이미지 첨부 -> 멀티모달 블록으로 도달해야 함
assert ag.new_chat(); c2 = ag.current_id(); chk("새 대화 생성", c1 != c2 and len(ag.conversations()) == 2)
a_img = ag.add_upload(str(work / "사진.png"))
chk("업로드 복사(대화 폴더 안)", Path(a_img["path"]).exists() and str(ag.store.files_dir()) in a_img["path"])
chk("미리보기 썸네일 생성", ag.thumbnail(a_img) and Path(ag.thumbnail(a_img)).exists())
ag.stream_reply("이 사진 설명해줘", on_segment=lambda s: None, attachments=[a_img])
got = RECEIVED[-1]
chk("이미지가 멀티모달 블록으로 모델에 도달", isinstance(got, list) and any(p.get("type") == "image_url" for p in got), [p.get("type") for p in got])
chk("이미지 데이터는 JPEG base64", any(p.get("type") == "image_url" and p["image_url"]["url"].startswith("data:image/jpeg;base64,") for p in got))

# 3) 일반 파일(docx/xlsx/txt): 멀티모달이 아니라 도구로 읽는다
a_doc = ag.add_upload(str(work / "계약서.docx")); a_xls = ag.add_upload(str(work / "가계부.xlsx")); a_txt = ag.add_upload(str(work / "메모.txt"))
TOOL_RESULTS.clear()
ag.stream_reply("READ:계약서.docx 읽고 요약해줘", on_segment=lambda s: None, attachments=[a_doc])
got = RECEIVED[-1]
chk("docx는 이미지 블록 없이 리더 안내", isinstance(got, list) and not any(p.get("type") == "image_url" for p in got) and any("read_uploaded_file" in p.get("text", "") for p in got))
chk("AI가 read_uploaded_file 로 docx 내용을 받음", any("삼백만원" in r for r in TOOL_RESULTS), TOOL_RESULTS[-1:] )
TOOL_RESULTS.clear(); ag.stream_reply("READ:가계부.xlsx", on_segment=lambda s: None, attachments=[a_xls])
chk("xlsx 내용 읽힘", any("식비 | 12000" in r for r in TOOL_RESULTS), TOOL_RESULTS[-1:])

# 4) 화면용 대화 내용: 첨부 정보와 태그 숨김
view = ag.chat_messages_for_view()
chk("화면용: 사용자 글에 첨부 이름", any(m["role"] == "user" and any(a["name"] == "사진.png" for a in m["atts"]) for m in view))
chk("화면용: AI 글에 [expr:] 태그 없음", all("[expr" not in m["text"] for m in view if m["role"] == "ai"))
chk("화면용: 사용자 글은 첨부 안내 문구 없이 원문", any(m["text"] == "이 사진 설명해줘" for m in view))

# 5) 대화 전환: 내용이 섞이지 않아야 한다
n_b = len(ag.chat.messages)
assert ag.switch_chat(c1)
chk("전환: 대화A 내용만 보임", len(ag.chat_messages_for_view()) == 2 and "리스트" in ag.chat_messages_for_view()[0]["text"], len(ag.chat_messages_for_view()))
chk("전환: 대화A의 업로드 폴더는 비어 있음", not list(ag.store.files_dir().glob("*")) if ag.store.files_dir().exists() else True)
r = ag._tool_map["list_uploaded_files"].invoke({}); chk("전환: 대화A에서는 B의 파일이 안 보임", "사진.png" not in r, r)
assert ag.switch_chat(c2); r = ag._tool_map["list_uploaded_files"].invoke({}); chk("전환: 대화B에서는 B의 파일이 보임", "사진.png" in r and "계약서.docx" in r)
chk("전환: 대화B 메시지 복원", len(ag.chat.messages) == n_b)

# 6) 응답 중에는 전환·새 대화·삭제 거절
ag._busy = True
chk("응답 중 전환 거절", ag.switch_chat(c1) is False)
chk("응답 중 새 대화 거절", ag.new_chat() is False)
chk("응답 중 현재 대화 삭제 거절", ag.delete_chat(c2) is False)
ag._busy = False

# 7) 재시작: 마지막 대화 복원 + 첨부 메타 유지
ag2 = A.AvatarAgent("x", cat, history_dir=hd)
chk("재시작: 대화 2개 유지", len(ag2.conversations()) == 2)
chk("재시작: 마지막으로 보던 대화(B) 복원", ag2.current_id() == c2 and len(ag2.chat.messages) == n_b)
v2 = ag2.chat_messages_for_view()
chk("재시작: 첨부 파일 정보 유지", any(a["name"] == "사진.png" for m in v2 for a in m["atts"]))
RECEIVED.clear(); ag2.stream_reply("다시 질문", on_segment=lambda s: None)
first = RECEIVED[-1]
chk("재시작 후 모델 입력에 이전 이미지 base64 재주입 안 함", "base64" not in json.dumps(first, default=str))

# 8) 삭제
fdir = ag2.store.files_dir(c2); folder = ag2.store.folder(c2)
chk("삭제 전: 파일 폴더 존재", fdir.exists())
assert ag2.delete_chat(c2)
chk("삭제: 대화 폴더(기록+업로드+썸네일) 전부 제거", not folder.exists())
chk("삭제: 남은 대화로 이동", ag2.current_id() == c1 and len(ag2.conversations()) == 1)
chk("삭제 후 정상 대화 가능", ag2.stream_reply("삭제 후 질문", on_segment=lambda s: None) != "")
assert ag2.delete_chat(c1); chk("마지막 대화 삭제 -> 새 대화 자동 생성", len(ag2.conversations()) == 1 and ag2.conversations()[0]["title"] == "새 대화")
ag3 = A.AvatarAgent("x", cat, history_dir=hd); chk("삭제 후 재시작 정상", len(ag3.conversations()) == 1)

# 9) 독립 시험: 응답 중이라도 '현재가 아닌 다른 대화'는 지울 수 있어야 한다(진행 중 응답과 무관)
ag4 = A.AvatarAgent("x", cat, history_dir=Path(tempfile.mkdtemp()) / "history")
ag4.stream_reply("첫 대화 질문", on_segment=lambda s: None); x1 = ag4.current_id()
ag4.new_chat(); x2 = ag4.current_id(); ag4.stream_reply("둘째 대화 질문", on_segment=lambda s: None)
ag4._busy = True
before = len(ag4.conversations()); done = ag4.delete_chat(x1)
chk("응답 중에 다른 대화(x1) 삭제 성공", done is True and len(ag4.conversations()) == before - 1 and not ag4.store.folder(x1).exists())
chk("그때 현재 대화(x2)는 그대로", ag4.current_id() == x2 and ag4.store.folder(x2).exists() and len(ag4.chat.messages) == 2)
chk("응답 중 현재 대화(x2) 삭제는 거절", ag4.delete_chat(x2) is False and ag4.store.folder(x2).exists())
ag4._busy = False
print("\n전체:", "모두 통과" if ok else "실패 있음")
