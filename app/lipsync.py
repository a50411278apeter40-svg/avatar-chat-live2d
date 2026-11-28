"""립싱크 분석기.

TTS 가 만든 오디오(PCM)를 재생하기 '전에' 분석해서 입 모양 타임라인을 만든다.
재생 시각(오디오 장치가 실제로 소리를 내는 위치)으로 값을 조회하므로 소리와 입이 어긋나지 않는다.

입 파라미터가 '벌림 정도' 하나뿐인 모델(ParamMouthOpenY 만 유효)에서도 자연스럽도록,
  - 10ms 프레임 RMS 포락선 (노이즈 바닥 제거, 로그 스케일로 사람 귀의 크기감에 맞춤)
  - 스펙트럼 중심(밝기): 저주파가 센 모음(ㅏ,ㅗ)은 크게, 고주파가 센 마찰음(ㅅ,ㅊ)은 작게
  - 음절 대비 강조: 포락선의 골짜기를 깊게 파서 '열림-닫힘' 리듬을 살림
  - 가장 작은 소리에서는 완전히 닫음(입이 항상 조금 벌어져 있는 느낌 제거)
을 합쳐 0~1 의 '입 벌림' 값을 만든다.
"""
from __future__ import annotations

import math
from dataclasses import dataclass
from typing import List, Optional

import numpy as np

FRAME_MS = 10


@dataclass
class LipTrack:
    open: np.ndarray        # 프레임별 입 벌림 0~1
    form: np.ndarray        # 프레임별 입 모양 -1~1 (+: 가로로 넓게 ㅣ/ㅔ, -: 둥글게 ㅗ/ㅜ)
    frame_s: float          # 프레임 길이(초)
    duration: float         # 전체 길이(초)

    def at(self, t: float) -> tuple[float, float]:
        """재생 위치 t(초)에서의 (벌림, 모양). 프레임 사이는 선형 보간."""
        if t <= 0 or len(self.open) == 0:
            return 0.0, 0.0
        x = t / self.frame_s
        i = int(x)
        if i >= len(self.open) - 1:
            return 0.0, 0.0
        f = x - i
        o = self.open[i] * (1 - f) + self.open[i + 1] * f
        r = self.form[i] * (1 - f) + self.form[i + 1] * f
        return float(o), float(r)


def _smooth(x: np.ndarray, k: int) -> np.ndarray:
    if k <= 1:
        return x
    w = np.hanning(k * 2 + 1)
    w /= w.sum()
    return np.convolve(np.pad(x, (k, k), mode="edge"), w, mode="valid")


def analyze(pcm: np.ndarray, sample_rate: int) -> LipTrack:
    """pcm: int16 또는 float32 모노."""
    x = pcm.astype(np.float32)
    if x.dtype != np.float32 or np.abs(x).max() > 1.5:
        x = x / 32768.0
    hop = int(sample_rate * FRAME_MS / 1000)
    win = hop * 2
    n = max(1, (len(x) - win) // hop)
    if n < 2:
        return LipTrack(np.zeros(2), np.zeros(2), FRAME_MS / 1000, len(x) / sample_rate)

    # 프레임 분할
    idx = np.arange(win)[None, :] + (np.arange(n) * hop)[:, None]
    frames = x[idx] * np.hanning(win)[None, :].astype(np.float32)

    rms = np.sqrt((frames ** 2).mean(axis=1) + 1e-12)
    db = 20 * np.log10(rms + 1e-9)

    # 스펙트럼 중심(밝기)
    spec = np.abs(np.fft.rfft(frames, axis=1))
    freqs = np.fft.rfftfreq(win, 1.0 / sample_rate)
    centroid = (spec * freqs[None, :]).sum(axis=1) / (spec.sum(axis=1) + 1e-9)

    # 노이즈 바닥/천장을 음성 자체의 분포에서 추정 (녹음 음량에 무관하게 동작)
    voiced = db > (db.max() - 45)
    floor = np.percentile(db[voiced], 20) if voiced.any() else db.min()
    ceil = np.percentile(db, 99)                       # 가장 큰 모음만 천장에 닿게
    level = np.clip((db - floor) / max(6.0, ceil - floor), 0, 1)

    # 음절 대비: 빠른 평균(음절 단위) 대비 순간값. 골짜기를 깊게 파서 음절마다 입이 닫히게 한다.
    fast = _smooth(level, 4)                           # 약 40ms
    slow = _smooth(level, 11)                          # 약 110ms (음절 길이 정도)
    peak = np.clip(fast - 0.55 * slow, -1, 1)          # 음절 마루는 +, 골짜기는 -
    base = np.power(level, 1.6)                        # 압축: 중간 크기 소리는 중간만 열림
    env = np.clip(0.50 * base + 0.95 * np.clip(peak, 0, None) + 0.10 * level, 0, 1)
    env = env * (level > 0.05)

    # 마찰음(밝은 소리)은 입을 덜 벌림, 저주파 모음은 크게
    bright = np.clip((centroid - 1200) / 2800, 0, 1)
    env = env * (1.0 - 0.40 * bright)

    # 아주 작은 소리는 완전히 닫는다
    env = np.where(level < 0.07, 0.0, env)

    # 공격(열림)은 빠르게, 해제(닫힘)는 빠르게: 음절 사이에서 확실히 닫히도록
    out = np.zeros_like(env)
    prev = 0.0
    a_up, a_dn = 0.70, 0.55
    for i, v in enumerate(env):
        prev = prev + (v - prev) * (a_up if v > prev else a_dn)
        out[i] = prev
    out = np.clip(out * 1.05, 0, 1)

    # 입 모양: 중심 주파수가 낮으면 둥글게(-), 높으면 넓게(+)
    form = np.clip((centroid - 1500) / 1800, -1, 1) * 2 - 1
    form = np.clip(_smooth(form, 3), -1, 1) * (out > 0.08)

    return LipTrack(out.astype(np.float32), form.astype(np.float32), FRAME_MS / 1000, len(x) / sample_rate)


# ====================================================================== 단어 경계 융합
import re as _re

_VOWEL_RUN = _re.compile(r"[aeiouyAEIOUY]+")


def count_syllables(word: str) -> int:
    """한글은 글자 수, 영어는 모음군 수(최소 1), 숫자는 자릿수 근사."""
    hangul = sum(1 for c in word if "가" <= c <= "힣")
    if hangul:
        return hangul + len(_VOWEL_RUN.findall(_re.sub(r"[가-힣]", "", word)))
    latin = len(_VOWEL_RUN.findall(word))
    if latin:
        # 끝의 묵음 e 보정
        if word.lower().endswith("e") and latin > 1 and not word.lower().endswith(("le", "ee")):
            latin -= 1
        return max(1, latin)
    digits = sum(c.isdigit() for c in word)
    return max(1, digits) if digits else (1 if word.strip(" .,!?…~-") else 0)


def refine_with_words(track: LipTrack, words: List[tuple]) -> LipTrack:
    """words: [(text, offset_s, duration_s), ...]  (edge-tts WordBoundary)

    오디오 분석 결과(track)를 바탕으로, 각 단어 구간 안에서 음절 수만큼
    '열림-닫힘' 리듬을 강제한다. 열림의 크기는 그 음절 구간의 실제 음량을 따른다.
    """
    if not words:
        return track
    fs = track.frame_s
    n = len(track.open)
    audio = track.open
    out = np.zeros(n, dtype=np.float32)
    form = track.form.copy()

    for text, off, dur in words:
        syl = count_syllables(text)
        if syl <= 0 or dur <= 0:
            continue
        a0 = off / fs
        a1 = (off + dur) / fs
        seg = (a1 - a0) / syl
        for k in range(syl):
            s0, s1 = a0 + k * seg, a0 + (k + 1) * seg
            i0, i1 = max(0, int(s0)), min(n, max(int(s0) + 2, int(s1)))
            if i1 <= i0:
                continue
            # 이 음절 구간의 실제 음량(오디오 분석)으로 열림 크기 결정
            loud = float(np.percentile(audio[i0:i1], 85)) if i1 > i0 else 0.0
            if loud <= 0.04:
                continue
            # 사람은 평범하게 말할 때 입을 중간 정도만 벌린다. 중간 영역(0.25~0.65)에 표현을 모으고
            # 가장 큰 소리(강세)에서만 천천히 최대로 올라가도록 압축한다.
            amp = 0.22 + 0.50 * (loud ** 1.35)
            # 강세: 단어의 첫 음절과 같은 단어 안에서 상대적으로 큰 음절을 조금 더 크게
            if k == 0:
                amp *= 1.12
            amp = float(np.clip(amp, 0.0, 0.92))
            # 음절 모양: 앞 22% 에서 빠르게 열고, 뒤 35% 에서 닫는다 (닫힘이 음절 경계에서 깊게)
            ii = np.arange(i0, i1)
            u = (ii + 0.5 - s0) / max(1e-6, (s1 - s0))
            shape = np.where(u < 0.22, np.sin(np.clip(u / 0.22, 0, 1) * math.pi / 2),
                             np.where(u < 0.65, 1.0, np.cos(np.clip((u - 0.65) / 0.35, 0, 1) * math.pi / 2) ** 1.5))
            # 마지막 음절은 단어 끝에서 완전히 닫는다
            seg_vals = (amp * np.clip(shape, 0, 1)).astype(np.float32)
            out[i0:i1] = np.maximum(out[i0:i1], seg_vals)

    # 단어 사이 틈과 무음은 닫힘. 오디오가 거의 무음인 구간은 확실히 닫는다
    out = np.where(audio < 0.02, out * 0.15, out)
    # 가벼운 평활(프레임 단위 계단 제거)
    out = _smooth(out, 1)
    return LipTrack(np.clip(out, 0, 1), form, fs, track.duration)
