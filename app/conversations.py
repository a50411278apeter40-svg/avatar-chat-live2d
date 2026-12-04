"""ChatGPT 처럼 여러 개의 대화를 나눠 저장·전환·삭제한다.

저장 구조 (exe 옆 history/ 폴더)
  history/index.json                : 대화 목록 [{id,title,created,updated,count}] 과 현재 대화 id
  history/c_<id>/                   : 대화 하나 = ChatHistory 폴더(log.jsonl, state.json, summaries.jsonl)
  history/c_<id>/files/             : 이 대화에 업로드한 파일 원본 복사본
  history/c_<id>/thumbs/            : 미리보기 썸네일
  history/c_<id>/meta.json          : 제목 등

- 예전 단일 대화(history/log.jsonl, state.json)는 첫 실행 때 '이전 대화' 로 자동 이전한다(원본은 지우지 않고 보관).
- 대화 삭제는 폴더 전체(기록+업로드 파일)를 지운다. 삭제 전 반드시 확인 창을 거친다(UI 책임).
"""
from __future__ import annotations

import json
import os
import re
import shutil
import threading
import time
import uuid
from pathlib import Path
from typing import Callable, Dict, List, Optional

from chat_history import ChatHistory


def _now() -> str:
    return time.strftime("%Y-%m-%d %H:%M:%S")


class ConversationStore:
    def __init__(self, root: Path, summarizer: Optional[Callable[[str, str], str]] = None):
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)
        self.summarizer = summarizer
        self.lock = threading.RLock()
        self.index_path = self.root / "index.json"
        self.items: List[Dict] = []
        self.current_id: str = ""
        self._load_index()
        self._migrate_legacy()
        if not self.items:
            self.new_conversation()
        if not self.get(self.current_id):
            self.current_id = self.items[0]["id"]

    # ---- 색인
    def _load_index(self):
        try:
            d = json.loads(self.index_path.read_text(encoding="utf-8"))
            self.items = [x for x in d.get("items", []) if (self.root / f"c_{x['id']}").is_dir()]
            self.current_id = d.get("current", "")
        except Exception:
            self.items, self.current_id = [], ""
            self._rebuild_index_from_folders()

    def _rebuild_index_from_folders(self):
        """index.json 이 없거나 깨졌을 때 폴더에서 목록을 복구한다."""
        for d in sorted(self.root.glob("c_*")):
            if not d.is_dir():
                continue
            cid = d.name[2:]
            title, created = "이전 대화", _now()
            try:
                m = json.loads((d / "meta.json").read_text(encoding="utf-8"))
                title, created = m.get("title", title), m.get("created", created)
            except Exception:
                pass
            self.items.append({"id": cid, "title": title, "created": created, "updated": created, "count": 0})

    def _save_index(self):
        tmp = self.index_path.with_suffix(".tmp")
        try:
            tmp.write_text(json.dumps({"current": self.current_id, "items": self.items}, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self.index_path)
        except Exception:
            pass

    def _migrate_legacy(self):
        """예전 단일 대화를 '이전 대화' 로 옮긴다(원본 파일은 그대로 둔다)."""
        mark = self.root / ".migrated"
        if self.items or mark.exists():                 # 한 번만 옮긴다(모두 지웠다고 지운 대화가 되살아나면 안 된다)
            return
        old_state, old_log = self.root / "state.json", self.root / "log.jsonl"
        if not (old_state.exists() or old_log.exists()):
            return
        cid = uuid.uuid4().hex[:10]
        d = self.root / f"c_{cid}"
        d.mkdir(parents=True, exist_ok=True)
        for fn in ("log.jsonl", "state.json", "summaries.jsonl"):
            if (self.root / fn).exists():
                shutil.copy2(self.root / fn, d / fn)
        self.items.append({"id": cid, "title": "이전 대화", "created": _now(), "updated": _now(), "count": 0})
        self.current_id = cid
        self._write_meta(cid, "이전 대화")
        try:
            mark.write_text("1", encoding="utf-8")
        except Exception:
            pass
        self._save_index()

    def _write_meta(self, cid: str, title: str):
        try:
            (self.root / f"c_{cid}" / "meta.json").write_text(
                json.dumps({"id": cid, "title": title, "created": _now()}, ensure_ascii=False), encoding="utf-8")
        except Exception:
            pass

    # ---- 조회
    def get(self, cid: str) -> Optional[Dict]:
        return next((x for x in self.items if x["id"] == cid), None)

    def folder(self, cid: Optional[str] = None) -> Path:
        return self.root / f"c_{cid or self.current_id}"

    def files_dir(self, cid: Optional[str] = None) -> Path:
        return self.folder(cid) / "files"

    def thumbs_dir(self, cid: Optional[str] = None) -> Path:
        return self.folder(cid) / "thumbs"

    def listing(self) -> List[Dict]:
        """최근 수정 순(ChatGPT 처럼 가장 최근 대화가 위)."""
        with self.lock:
            return sorted((dict(x, current=(x["id"] == self.current_id)) for x in self.items),
                          key=lambda x: (x.get("order", 0.0), x.get("updated", "")), reverse=True)

    # ---- 변경
    def new_conversation(self, title: str = "새 대화") -> str:
        with self.lock:
            # 비어 있는 새 대화가 이미 있으면 또 만들지 않고 그걸 쓴다(빈 대화가 쌓이는 것 방지)
            for x in self.items:
                if x.get("count", 0) == 0 and x["title"] == "새 대화":
                    self.current_id = x["id"]
                    self._save_index()
                    return x["id"]
            cid = uuid.uuid4().hex[:10]
            (self.root / f"c_{cid}").mkdir(parents=True, exist_ok=True)
            self.items.append({"id": cid, "title": title, "created": _now(), "updated": _now(), "count": 0, "order": time.time()})
            self._write_meta(cid, title)
            self.current_id = cid
            self._save_index()
            return cid

    def switch(self, cid: str) -> bool:
        with self.lock:
            if not self.get(cid):
                return False
            self.current_id = cid
            self._save_index()
            return True

    def rename(self, cid: str, title: str):
        title = re.sub(r"\s+", " ", title or "").strip()[:60] or "새 대화"
        with self.lock:
            it = self.get(cid)
            if it:
                it["title"] = title
                self._write_meta(cid, title)
                self._save_index()

    def touch(self, cid: str, count: int, first_user_text: str = ""):
        """대화에 메시지가 오갔을 때 갱신. 제목이 '새 대화' 면 첫 질문으로 자동 제목을 붙인다."""
        with self.lock:
            it = self.get(cid)
            if not it:
                return
            it["updated"], it["count"] = _now(), count
            it["order"] = time.time()                   # 같은 초에 갱신돼도 순서가 안정적이도록
            if it["title"] == "새 대화" and first_user_text.strip():
                it["title"] = auto_title(first_user_text)
                self._write_meta(cid, it["title"])
            self._save_index()

    def delete(self, cid: str) -> bool:
        """대화 삭제(기록과 업로드 파일 모두). 현재 대화를 지우면 다른 대화로 옮기고, 없으면 새 대화를 만든다."""
        with self.lock:
            it = self.get(cid)
            if not it:
                return False
            try:
                shutil.rmtree(self.folder(cid), ignore_errors=True)
            except Exception:
                pass
            self.items = [x for x in self.items if x["id"] != cid]
            if self.current_id == cid:
                self.current_id = ""
            if not self.items:
                self.new_conversation()
            elif not self.current_id:
                self.current_id = self.listing()[0]["id"]
            self._save_index()
            return True

    def open_history(self, cid: Optional[str] = None) -> ChatHistory:
        """대화 하나의 ChatHistory 를 연다(복원 포함)."""
        h = ChatHistory(self.folder(cid), summarizer=self.summarizer)
        h.load()
        return h

    def search(self, q: str) -> List[Dict]:
        """제목과 본문(log.jsonl)에서 검색."""
        q = (q or "").strip().lower()
        if not q:
            return self.listing()
        out = []
        for x in self.listing():
            if q in x["title"].lower():
                out.append(x)
                continue
            try:
                with open(self.folder(x["id"]) / "log.jsonl", encoding="utf-8") as f:
                    if any(q in line.lower() for line in f):
                        out.append(x)
            except Exception:
                pass
        return out


def auto_title(text: str) -> str:
    t = re.sub(r"\[[^\]]*\]", " ", text or "")
    t = re.sub(r"\s+", " ", t).strip()
    return (t[:24] + "…") if len(t) > 24 else (t or "새 대화")
