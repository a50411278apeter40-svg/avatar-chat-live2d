"""질문에 맞는 도구만 골라 모델에 보낸다(안드로이드 ToolSelect.java 와 같은 규칙).

작은 모델(gemma E4B)은 도구 정의가 수십 개면 어느 것을 쓸지 헷갈려 도구를 안 부르고 지어내거나 엉뚱한 것을 부른다.
그래서 '핵심 도구'는 항상 두고, 질문의 키워드가 가리키는 그룹만 더한다. 아무 그룹도 안 걸리면 핵심만 보낸다(일반 대화).

안전장치(호출하는 쪽에서 지킨다):
  - 이번 질문에서 도구가 이미 실행됐으면 전체 도구를 보낸다(연쇄 호출이 막히지 않게).
  - 필수 도구(required_tool_for)는 선택 결과에 반드시 넣는다.
  - 모델이 목록에 없는 도구를 부르면 전체로 한 번 다시 요청한다.
"""
from __future__ import annotations
import re

# 항상 보내는 핵심 도구
CORE = ("avatar_gesture", "avatar_expression", "datetime_info", "calculator")

# 그룹: (그룹 이름, 질문에 이 중 하나가 있으면, 포함할 도구들)
GROUPS = [
    ("파일", r"(파일|폴더|디렉터리|디렉토리|경로|저장해|저장\s*해|만들어\s*줘.*(?:txt|md|py|json|csv)|지워|삭제|복사|이동|옮겨|열어\s*봐|읽어\s*줘|file|folder|directory|\.txt|\.py|\.md|\.json|\.csv)",
     ("read_file", "write_file", "list_directory", "file_search", "copy_file", "move_file", "file_delete")),
    ("검색", r"(검색|찾아\s*줘|찾아\s*봐|알려\s*줘.*(?:누구|언제|어디)|누구야|누구인지|최신|뉴스|위키|논문|search|wikipedia|arxiv|google|구글|덕덕고)",
     ("google_search", "duckduckgo_search", "wikipedia", "arxiv", "fetch_webpage")),
    ("웹", r"(웹\s*페이지|웹사이트|사이트|링크|url|http|www\.|브라우저|열어|접속|들어가|클릭|페이지)",
     ("navigate_browser", "click_element", "extract_text", "extract_hyperlinks", "get_elements", "current_webpage", "previous_webpage", "fetch_webpage")),
    ("화면", r"((?<!바탕)화면|스크린|마우스|클릭|키보드|입력해|타이핑|단축키|스크롤|드래그|눌러|screen|mouse|keyboard)",
     ("screen_capture", "mouse_move", "mouse_click", "mouse_drag", "mouse_scroll", "keyboard_type", "keyboard_press", "wait_seconds")),
    ("프로세스", r"(프로세스|프로그램|실행\s*중|실행해|꺼\s*줘|종료|끄|켜\s*줘|앱\s*열|process|task|메모장|계산기\s*열)",
     ("process_list", "process_info", "process_kill", "process_start", "system_status", "terminal")),
    ("기기", r"(배터리|메모리|저장\s*공간|와이파이|wifi|네트워크|cpu|기기\s*상태|시스템|battery)",
     ("system_status",)),
    ("파이썬", r"(파이썬|python|코드|스크립트|실행\s*해\s*봐|계산\s*코드|프로그래밍|터미널|명령어|pip|repl|알고리즘)",
     ("Python_REPL", "terminal")),
    ("업로드", r"(업로드|올린|첨부|이\s*파일|이\s*사진|이\s*문서|이\s*pdf|zip|압축|docx|xlsx|pptx|hwp|pdf|이미지|사진|영상|비디오|오디오|음성\s*파일)",
     ("list_uploaded_files", "read_uploaded_file", "read_uploaded_zip_member", "media_read", "media_info")),
    ("날씨", r"(날씨|기온|비\s*올|눈\s*올|weather|temperature|미세먼지)",
     ("weather",)),
    ("번역", r"(번역|영어로|한국어로|일본어로|중국어로|translate)",
     ("translate_text",)),
    ("변환", r"(단위|변환|몇\s*(?:km|kg|cm|m|리터|도|마일|파운드)|환산|인코딩|디코딩|base64|해시|md5|sha|글자\s*수|단어\s*수|무작위|랜덤|뽑아|골라\s*줘|주사위|동전)",
     ("unit_convert", "encode_decode", "text_stats", "random_pick")),
]
_COMPILED = [(n, re.compile(rx, re.IGNORECASE), tools) for n, rx, tools in GROUPS]


def select_tool_names(question: str, all_names, forced: str | None = None, keep_groups=(), extra_names=()) -> list[str]:
    """질문에 맞는 도구 이름 목록(all_names 에 있는 것만, 원래 순서 유지).
    keep_groups: 직전 대화에서 쓰던 그룹 이름들(이어 말할 때 도구가 갑자기 사라지지 않게)."""
    names = list(all_names)
    have = set(names)
    chosen = set(t for t in CORE if t in have)
    q = question or ""
    hit = []
    for n, rx, tools in _COMPILED:
        if rx.search(q) or n in keep_groups:
            hit.append(n)
            chosen.update(t for t in tools if t in have)
    if forced and forced in have:
        chosen.add(forced)
    for n in extra_names:                  # 직전에 쓰던 도구(후속 질문일 때 호출하는 쪽이 넘긴다)
        if n in have:
            chosen.add(n)
    return [n for n in names if n in chosen]


def recent_tool_names(history_messages, limit_turns: int = 3) -> list[str]:
    """최근 limit_turns 번의 사용자 질문 안에서 모델이 부른 도구 이름들(최신 순서 유지, 중복 제거).
    '다시 해 봐'·'계속'처럼 키워드가 없는 후속 질문에서 직전에 쓰던 도구가 갑자기 사라지지 않게 할 때 쓴다.
    history_messages: LangChain 메시지 목록(AIMessage.tool_calls 를 읽는다)."""
    names: list[str] = []
    turns = 0
    for m in reversed(list(history_messages)):
        kind = type(m).__name__
        if kind == "HumanMessage":
            turns += 1
            if turns > limit_turns:
                break
            continue
        for c in (getattr(m, "tool_calls", None) or []):
            n = c.get("name") if isinstance(c, dict) else getattr(c, "name", None)
            if n and n not in names:
                names.append(n)
    return names


def is_followup(question: str) -> bool:
    """키워드 없이 앞 대화를 잇는 짧은 후속 질문인가('다시 해 봐', '계속', '그거 해', '아니 이번엔 다른 거')."""
    q = (question or "").strip()
    if not q:
        return False
    # 짧다고 후속이 아니다('안녕', '고마워', '지금 몇 시야' 는 새 질문). 앞 대화를 잇는다는 표현이 분명할 때만 후속으로 본다.
    return bool(_FOLLOWUP_RE.search(q)) and not any(rx.search(q) for _, rx, _ in _COMPILED)


_FOLLOWUP_RE = re.compile(r"(다시\s*(?:해|한\s*번|시도|열|눌|실행|해봐|해\s*봐)?|계속|이어서|또\s*해|그거|그걸|아까|방금|똑같이|한\s*번\s*더|마저|retry|again|continue)", re.IGNORECASE)


def groups_hit(question: str) -> list[str]:
    q = question or ""
    return [n for n, rx, _ in _COMPILED if rx.search(q)]
