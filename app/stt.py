"""무료·무제한 STT: faster-whisper (오프라인). API 키·인터넷 불필요, 사용량 제한 없음.

- 한국어/영어를 자동 감지하며 한 문장 안에서 섞여도(코드 스위칭) 인식한다.
- 마이크 -> 에너지+Silero VAD 로 발화 구간 검출 -> 끝나면 Whisper 로 한 번에 인식.
- AI 가 말하는 동안에는 마이크를 일시정지해 자기 목소리를 다시 듣지 않는다.
- 환각(무음에 "감사합니다" 같은 문장이 나오는 현상)을 막기 위해 무음/저신뢰 결과는 버린다.
"""
from __future__ import annotations

import queue
import threading
import time
from pathlib import Path
from typing import Callable, Optional

import numpy as np

SAMPLE_RATE = 16000
BLOCK = 512                        # 32ms @16k
# 흔한 Whisper 환각 문구 (무음/잡음에서 자주 나옴)
HALLUCINATIONS = {
    "감사합니다", "시청해주셔서 감사합니다", "시청해 주셔서 감사합니다", "구독과 좋아요 부탁드립니다",
    "thank you", "thanks for watching", "thank you for watching", "you", "bye", "bye.", ".",
    "자막 제공 배달의민족", "mbc 뉴스", "字幕",
}


def _is_hallucination(text: str) -> bool:
    t = text.strip().lower().strip(" .!?~,")
    return (not t) or t in {h.strip(" .!?~,").lower() for h in HALLUCINATIONS}


class STT:
    def __init__(self, model_dir: Path,
                 on_partial: Callable[[str], None],
                 on_final: Callable[[str, str], None],        # (text, language)
                 compute_type: str = "int8", cpu_threads: int = 0,
                 silence_sec: float = 0.8, min_speech_sec: float = 0.35, max_speech_sec: float = 25.0,
                 languages: Optional[list] = None):
        from faster_whisper import WhisperModel
        self.model = WhisperModel(str(model_dir), device="cpu", compute_type=compute_type,
                                  cpu_threads=cpu_threads or 0)
        self.on_partial, self.on_final = on_partial, on_final
        self.silence_sec, self.min_speech_sec, self.max_speech_sec = silence_sec, min_speech_sec, max_speech_sec
        self.languages = languages or ["ko", "en"]
        self._q: "queue.Queue[np.ndarray]" = queue.Queue()
        self._running = False
        self._paused = False
        self._stream = None
        self._thread: Optional[threading.Thread] = None
        self.level = 0.0               # UI 표시용 마이크 레벨 0~1

    # ---------------------------------------------------------------- 제어
    def start(self):
        if self._running:
            return
        import sounddevice as sd
        self._running = True
        self._stream = sd.InputStream(samplerate=SAMPLE_RATE, channels=1, dtype="float32", blocksize=BLOCK,
                                      callback=self._audio_cb)
        self._stream.start()
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def stop(self):
        self._running = False
        if self._stream:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception:
                pass
            self._stream = None

    def pause(self):
        self._paused = True
        with self._q.mutex:
            self._q.queue.clear()

    def resume(self):
        self._paused = False

    @property
    def listening(self) -> bool:
        return self._running and not self._paused

    # ---------------------------------------------------------------- 내부
    def _audio_cb(self, indata, frames, t, status):
        if self._paused:
            self.level = 0.0
            return
        x = indata[:, 0].copy()
        self.level = float(min(1.0, np.sqrt((x ** 2).mean()) * 12))
        self._q.put(x)

    @staticmethod
    def _is_speech(block: np.ndarray, noise: float) -> bool:
        """적응형 에너지 기준(1차). 정밀한 음성/비음성 판단은 Whisper 의 Silero VAD(vad_filter)가 한 번 더 한다."""
        rms = float(np.sqrt((block ** 2).mean()))
        return rms > max(0.012, noise * 2.6)

    def _loop(self):
        """발화 구간 검출. 시간은 '받은 오디오 샘플 수'로 센다(벽시계 X).
        CPU 가 바쁘거나 느린 환경에서 블록이 몰려 와도 침묵/발화 길이 판정이 정확하다."""
        blk_s = BLOCK / SAMPLE_RATE
        noise = 0.004                   # 배경 소음 추정(느리게 적응)
        speech: list = []
        pre: list = []                  # 발화 시작 직전 소리(앞부분 잘림 방지)
        in_speech = False
        clock = 0.0                     # 오디오 시간(초)
        last_voice = speech_start = last_partial = 0.0
        while self._running:
            try:
                blk = self._q.get(timeout=0.2)
            except queue.Empty:
                continue
            clock += blk_s
            rms = float(np.sqrt((blk ** 2).mean()))
            voiced = self._is_speech(blk, noise)
            if not voiced and not in_speech:
                noise = 0.97 * noise + 0.03 * rms
            if voiced:
                if not in_speech:
                    in_speech, speech_start = True, clock
                    speech = list(pre)
                last_voice = clock
                speech.append(blk)
                if clock - last_partial > 1.6 and clock - speech_start > 1.2:   # 말하는 도중 중간 결과
                    last_partial = clock
                    self._partial(np.concatenate(speech))
            else:
                pre.append(blk)
                if len(pre) > 8:        # 약 0.25초
                    pre.pop(0)
                if in_speech:
                    speech.append(blk)
                    if clock - last_voice > self.silence_sec or clock - speech_start > self.max_speech_sec:
                        audio = np.concatenate(speech)
                        in_speech, speech = False, []
                        self.on_partial("")
                        if len(audio) / SAMPLE_RATE >= self.min_speech_sec:
                            self._finish(audio)

    def _transcribe(self, audio: np.ndarray, beam: int):
        segs, info = self.model.transcribe(
            audio, language=None, beam_size=beam, vad_filter=True,
            vad_parameters={"min_silence_duration_ms": 300, "speech_pad_ms": 200},
            condition_on_previous_text=False, no_speech_threshold=0.55,
            temperature=0.0, compression_ratio_threshold=2.2)
        # 한국어/영어 외 언어로 잘못 감지되면 후보 언어 중 확률이 높은 쪽으로 재인식
        lang = info.language
        if lang not in self.languages:
            segs, info = self.model.transcribe(
                audio, language=self.languages[0], beam_size=beam, vad_filter=True,
                condition_on_previous_text=False, temperature=0.0)
            lang = self.languages[0]
        segs = list(segs)
        text = " ".join(s.text.strip() for s in segs).strip()
        conf = float(np.mean([np.exp(s.avg_logprob) for s in segs])) if segs else 0.0
        return text, lang, conf

    def _partial(self, audio: np.ndarray):
        try:
            text, _, _ = self._transcribe(audio[-SAMPLE_RATE * 12:], beam=1)
            if text and not _is_hallucination(text):
                self.on_partial(text)
        except Exception:
            pass

    def _finish(self, audio: np.ndarray):
        try:
            text, lang, conf = self._transcribe(audio, beam=3)
        except Exception:
            return
        if _is_hallucination(text) or conf < 0.30:
            return
        self.on_final(text, lang)


def model_present(model_dir: Path) -> bool:
    return (model_dir / "model.bin").exists() and (model_dir / "config.json").exists()
