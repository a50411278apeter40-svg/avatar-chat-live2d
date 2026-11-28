"""무료·무제한 TTS (edge-tts, API 키 불필요) + 립싱크 타임라인 생성.

한 문장을 합성하면 SpokenClip(PCM + 단어 경계 + 립싱크 트랙)을 돌려준다.
- 단어 경계(WordBoundary)를 받을 수 있으면 오디오 분석과 융합해 음절 리듬을 맞춘다.
- 단어 경계를 못 받는 음성/상황이면 오디오 분석만으로 자동 폴백한다.
- 서버가 일시적으로 거부(NoAudioReceived 등)하면 재시도 -> 다른 음성으로 폴백한다.
"""
from __future__ import annotations

import asyncio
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


class TTS:
    def __init__(self, voice: str = KO_VOICES[0], rate: str = "+0%", pitch: str = "+0Hz"):
        self.voice, self.rate, self.pitch = voice, rate, pitch
        self._loop = asyncio.new_event_loop()
        self.last_error: Optional[str] = None

    def synth(self, text: str) -> Optional[SpokenClip]:
        """실패하면 None (호출 측은 말풍선만 표시하면 된다)."""
        text = text.strip()
        if not text:
            return None
        self.last_error = None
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
