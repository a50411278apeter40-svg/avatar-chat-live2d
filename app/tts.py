"""무료·무제한 TTS (Supertonic 3 로컬 ONNX 신경망, 기본) + edge-tts 폴백 + 립싱크 타임라인 생성.

한 문장을 합성하면 SpokenClip(PCM + 단어 경계 + 립싱크 트랙)을 돌려준다.
- 단어 경계(WordBoundary)를 받을 수 있으면 오디오 분석과 융합해 음절 리듬을 맞춘다.
- 단어 경계를 못 받는 음성/상황이면 오디오 분석만으로 자동 폴백한다.
- 서버가 일시적으로 거부(NoAudioReceived 등)하면 재시도 -> 다른 음성으로 폴백한다.
"""
from __future__ import annotations

import asyncio
import os
import re
from dataclasses import dataclass, field
from typing import List, Optional, Tuple

import edge_tts
import miniaudio
import numpy as np

from lipsync import LipTrack, analyze, refine_with_words

SAMPLE_RATE = 24000

# 단어 경계를 지원하는 음성(검증됨)을 우선한다.
KO_VOICES = ["ko-KR-SunHiNeural", "ko-KR-InJoonNeural", "ko-KR-HyunsuMultilingualNeural"]
EN_VOICES = ["en-US-JennyNeural", "en-US-AriaNeural", "en-US-GuyNeural"]

_HANGUL = re.compile(r"[가-힣]")
_LATIN = re.compile(r"[A-Za-z]")


# ---------------------------------------------------------------- 사람 같은 말투: 소리 전용 글 변환
_ALLOWED_VOICE_TAGS = ("laugh", "breath", "sigh")
_VOICE_TAG_RE = re.compile(r"<\s*(/?)\s*([A-Za-z]+)\s*/?>")
_LAUGH_RE = re.compile(r"(?:(?<![가-힣A-Za-z])(?:[ㅋㅎ]{2,}|(?:하){2,}|(?:호){2,}|(?:헤){2,}|(?:히){2,}|(?:크){2,}|(?:큭){1,})(?![가-힣A-Za-z]))")
_SIGH_RE = re.compile(r"(?<![가-힣])(?:후|휴|하)(?:\.{2,}|…)")
_HESITATE_RE = re.compile(r"(?<![가-힣])(음|으음|흠|글쎄|그게|저기|어)(?:\.{2,}|…)\s*")
_EMOJI_RE = re.compile("[\U0001F000-\U0001FAFF\u2600-\u27BF\uFE0F\u200d]")


def voice_text(text: str) -> str:
    """합성기로 보낼 글만 사람답게 다듬는다(말풍선에 보이는 글은 바꾸지 않는다).

    - 웃음 표현(ㅋㅋ·ㅎㅎ·하하·호호)은 <laugh>, 한숨(후... 휴...)은 <sigh>, 망설임(음... 흠...)은 앞에 <breath> 를 붙인다.
    - 이모지·마크다운 기호(*, `, #)·모르는 꺾쇠 태그는 읽지 않도록 지운다.
    - 태그는 한 문장에 최대 1개만 둔다(많으면 부자연스럽다).
    """
    t = text or ""
    # 모델이 직접 쓴 꺾쇠 태그: 허용된 것만 남기고 나머지는 지운다
    def _keep(m: "re.Match") -> str:
        name = m.group(2).lower()                      # <LAUGH> 도 모델이 아는 <laugh> 로 맞춘다
        return f"<{name}>" if (name in _ALLOWED_VOICE_TAGS and not m.group(1)) else ""
    t = _VOICE_TAG_RE.sub(_keep, t)
    t = _EMOJI_RE.sub("", t)
    t = re.sub(r"[*`#_~]+", "", t)
    t = re.sub(r"\[[^\]]*\]", "", t)                    # 남은 대괄호 태그([expr:..] 등)는 읽지 않는다
    if not any(f"<{x}>" in t for x in _ALLOWED_VOICE_TAGS):
        t2 = _LAUGH_RE.sub(" <laugh> ", t, count=1)
        if t2 != t:
            t = _LAUGH_RE.sub(" ", t2)                       # 남은 웃음 글자(ㅋㅋㅋ 등)는 "크크크"로 읽히니 지운다
        else:
            t2 = _SIGH_RE.sub("<sigh> ", t, count=1)
            if t2 != t: t = t2
            else: t = _HESITATE_RE.sub(lambda m: "<breath> " + m.group(1) + ", ", t, count=1)
    # 같은 태그가 여러 번이면 첫 번째만
    seen = set()
    def _once(m: "re.Match") -> str:
        if m.group(0) in seen: return ""
        seen.add(m.group(0)); return m.group(0)
    t = re.sub(r"<(?:laugh|breath|sigh)>", _once, t)
    return re.sub(r"\s+", " ", t).strip()


@dataclass
class SpokenClip:
    text: str
    pcm: np.ndarray                    # int16 mono, SAMPLE_RATE
    track: LipTrack
    voice: str
    words: List[Tuple[str, float, float]] = field(default_factory=list)
    used_word_boundary: bool = False

    @property
    def duration(self) -> float:
        return len(self.pcm) / SAMPLE_RATE


def pick_voices(text: str, preferred: str) -> List[str]:
    """문장 언어에 맞는 음성 후보 목록(우선순위 순)."""
    ko = len(_HANGUL.findall(text))
    en = len(_LATIN.findall(text))
    if en > 0 and ko == 0:                       # 순수 영어: 영어 음성 우선, 한국어 음성도 영어를 읽는다
        return EN_VOICES + [preferred] + [v for v in KO_VOICES if v != preferred]
    return [preferred] + [v for v in KO_VOICES if v != preferred]


async def _fetch(text: str, voice: str, rate: str, pitch: str, boundary: str, timeout: float):
    buf = bytearray()
    words: List[Tuple[str, float, float]] = []
    com = edge_tts.Communicate(text, voice, rate=rate, pitch=pitch, boundary=boundary,
                               connect_timeout=8, receive_timeout=int(timeout))
    async for ch in com.stream():
        if ch["type"] == "audio":
            buf += ch["data"]
        elif ch["type"] == "WordBoundary":
            words.append((ch["text"], ch["offset"] / 1e7, ch["duration"] / 1e7))
    return bytes(buf), words



# ---------------------------------------------------------------- Supertonic 3 (로컬 ONNX, API 키 불필요)
class SupertonicEngine:
    """수퍼톤 Supertonic 3: 기기 안에서 도는 99M ONNX TTS. 31개 언어(한국어 포함), 네트워크·키 불필요.

    edge-tts 보다 사람에 가까운 목소리이고, 오프라인에서도 동작한다.
    단어 경계 타임스탬프는 제공하지 않으므로 립싱크는 오디오 진폭 분석(analyze)으로 만든다.
    """

    SAMPLE_RATE_OUT = 44100          # 모델 출력
    STEPS = 8                        # 디노이징 단계(기본 8). 올리면 선명하지만 느려진다(1코어 기준 16단계는 실시간의 1.3배)
    SPEED = 1.0                      # 기본 1.05 는 약간 빠른 편이라 대화 속도에 맞게 살짝 늦춘다
    def __init__(self, voice_name: str = "F1"):
        self.voice_name = voice_name
        self._tts = None
        self._style = None
        self.last_error: Optional[str] = None

    def warmup(self) -> bool:
        """모델 로드(첫 합성에 3~4초 걸리는 것을 앱 시작 시 미리 해 둔다)."""
        try:
            # exe(onefile) 안에 번들된 모델을 쓰도록 캐시 경로를 지정한다(없으면 기본 ~/.cache 로 내려받는다).
            import sys as _sys
            if getattr(_sys, "frozen", False) and hasattr(_sys, "_MEIPASS"):
                bundled = os.path.join(_sys._MEIPASS, "supertonic3")
                if os.path.isdir(bundled):
                    os.environ.setdefault("SUPERTONIC_CACHE_DIR", bundled)
            from supertonic import TTS as _ST
            self._tts = _ST(auto_download=True)
            self._style = self._tts.get_voice_style(voice_name=self.voice_name)
            return True
        except Exception as e:
            self.last_error = f"supertonic 로드 실패: {type(e).__name__}: {e}"
            return False

    @staticmethod
    def _to_pcm24k(wav) -> np.ndarray:
        """모델 출력(44.1kHz float)을 24kHz int16 모노로 변환한다."""
        a = np.asarray(wav, dtype=np.float32).reshape(-1)
        if a.size == 0:
            return np.zeros(0, dtype=np.int16)
        peak = float(np.max(np.abs(a)))
        if peak > 1.5:                      # int16 스케일로 나온 경우
            a = a / 32768.0
        elif peak > 0:
            a = a / max(1.0, peak)
        n_out = int(round(a.size * SAMPLE_RATE / SupertonicEngine.SAMPLE_RATE_OUT))
        if n_out <= 0:
            return np.zeros(0, dtype=np.int16)
        x_old = np.linspace(0.0, 1.0, a.size, endpoint=False)
        x_new = np.linspace(0.0, 1.0, n_out, endpoint=False)
        res = np.interp(x_new, x_old, a)
        return np.clip(res * 32767.0, -32768, 32767).astype(np.int16)

    def synth(self, text: str) -> Optional["SpokenClip"]:
        if self._tts is None and not self.warmup():
            return None
        self.last_error = None
        try:
            spoken = voice_text(text)                       # 소리만 사람답게 다듬는다(말풍선 글은 그대로)
            if not spoken:
                self.last_error = "supertonic: 읽을 글이 없음"
                return None
            wav, _dur = self._tts.synthesize(spoken, voice_style=self._style, total_steps=self.STEPS, speed=self.SPEED, lang="ko")
        except Exception as e:
            self.last_error = f"supertonic 합성 실패: {type(e).__name__}: {e}"
            return None
        pcm = self._to_pcm24k(wav)
        if pcm.size < SAMPLE_RATE // 10:
            self.last_error = "supertonic: 오디오가 너무 짧음"
            return None
        return SpokenClip(text=text, pcm=pcm, track=analyze(pcm, SAMPLE_RATE),
                          voice=f"supertonic:{self.voice_name}", words=[], used_word_boundary=False)


class TTS:
    def __init__(self, voice: str = KO_VOICES[0], rate: str = "+0%", pitch: str = "+0Hz",
                 engine: str = "supertonic", supertonic_voice: str = "F1"):
        self.voice, self.rate, self.pitch = voice, rate, pitch
        self._loop = asyncio.new_event_loop()
        self.last_error: Optional[str] = None
        self.engine = (engine or "supertonic").lower()
        self.supertonic = SupertonicEngine(supertonic_voice) if self.engine == "supertonic" else None

    def warmup(self) -> None:
        """무거운 엔진(로컬 신경망)을 미리 올려 첫 문장 지연을 없앤다."""
        if self.supertonic is not None:
            self.supertonic.warmup()

    def synth(self, text: str) -> Optional[SpokenClip]:
        """실패하면 None (호출 측은 말풍선만 표시하면 된다)."""
        text = text.strip()
        if not text:
            return None
        self.last_error = None
        if self.supertonic is not None:
            clip = self.supertonic.synth(text)
            if clip is not None:
                return clip
            self.last_error = self.supertonic.last_error    # 실패하면 아래 edge-tts 로 폴백
        for voice in pick_voices(text, self.voice)[:4]:
            for boundary in ("WordBoundary", "SentenceBoundary"):
                for attempt in range(2):
                    try:
                        mp3, words = self._loop.run_until_complete(
                            _fetch(text, voice, self.rate, self.pitch, boundary, 25))
                        if not mp3:
                            continue
                        return self._build(text, voice, mp3, words if boundary == "WordBoundary" else [])
                    except Exception as e:  # NoAudioReceived, 연결 오류 등
                        self.last_error = f"{voice}/{boundary}: {type(e).__name__}"
                        if boundary == "WordBoundary" and type(e).__name__ == "NoAudioReceived":
                            break           # 이 음성은 단어 경계 미지원 -> 오디오만으로 즉시 재요청
        return None

    @staticmethod
    def _build(text: str, voice: str, mp3: bytes, words) -> SpokenClip:
        dec = miniaudio.decode(mp3, output_format=miniaudio.SampleFormat.SIGNED16,
                               nchannels=1, sample_rate=SAMPLE_RATE)
        pcm = np.array(dec.samples, dtype=np.int16)
        track = analyze(pcm, SAMPLE_RATE)
        if words:
            track = refine_with_words(track, words)
        return SpokenClip(text=text, pcm=pcm, track=track, voice=voice, words=list(words),
                          used_word_boundary=bool(words))
