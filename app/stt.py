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
                 languages: Optional[list] = None,
                 on_status: Optional[Callable[[str], None]] = None):
        from faster_whisper import WhisperModel
        self.model = WhisperModel(str(model_dir), device="cpu", compute_type=compute_type,
                                  cpu_threads=cpu_threads or 0)
        self.on_partial, self.on_final = on_partial, on_final
        self.on_status = on_status or (lambda _m: None)
        self.silence_sec, self.min_speech_sec, self.max_speech_sec = silence_sec, min_speech_sec, max_speech_sec
        self.languages = languages or ["ko", "en"]
        self._q: "queue.Queue[np.ndarray]" = queue.Queue()
        self._running = False
        self._paused = False
        self._stream = None
        self.sample_rate = SAMPLE_RATE
        self.channels = 1
        self._thread: Optional[threading.Thread] = None
        self.level = 0.0               # UI 표시용 마이크 레벨 0~1

    # ---------------------------------------------------------------- 제어
    def start(self):
        """마이크를 연다. 장치/샘플레이트/채널 조합이 환경마다 달라(Wine·Winlator·블루투스 마이크 등)
        가능한 조합을 차례로 시도하고, 모두 실패하면 무엇이 문제인지 알려주는 예외를 던진다."""
        if self._running:
            return
        import sounddevice as sd
        self._running = True
        last = None
        for sr, ch in self._candidates(sd):
            try:
                st = sd.InputStream(samplerate=sr, channels=ch, dtype="float32",
                                    blocksize=max(128, int(sr * BLOCK / SAMPLE_RATE)),
                                    callback=self._audio_cb)
                st.start()
                self._stream = st
                self.sample_rate = sr
                self.channels = ch
                self._thread = threading.Thread(target=self._loop, daemon=True)
                self._thread.start()
                return
            except Exception as e:
                last = e
                try:
                    if self._stream:
                        self._stream.close()
                except Exception:
                    pass
                self._stream = None
        self._running = False
        raise RuntimeError(self._explain(sd, last))

    @staticmethod
    def _candidates(sd):
        """(샘플레이트, 채널) 후보. 기본 입력 장치를 먼저, 없으면 입력 가능한 장치를 직접 고른다."""
        combos = []
        try:
            devs = sd.query_devices()
        except Exception:
            devs = []
        inputs = [i for i, d in enumerate(devs) if d.get("max_input_channels", 0) > 0]
        try:
            default_in = sd.default.device[0]
        except Exception:
            default_in = None
        order = ([default_in] if default_in is not None and default_in in inputs else []) + \
                [i for i in inputs if i != default_in]
        rates = []
        for dev in (order[:3] or [None]):
            try:
                info = sd.query_devices(dev, "input") if dev is not None else sd.query_devices(None, "input")
                dsr = int(info.get("default_samplerate") or 0)
            except Exception:
                dsr = 0
            for sr in ([SAMPLE_RATE, dsr, 48000, 44100] if dsr not in (SAMPLE_RATE,) else [SAMPLE_RATE, 48000, 44100]):
                if sr and sr not in rates:
                    rates.append(sr)
        for dev in (order or [None]):
            for sr in rates:
                for ch in (1, 2):
                    combos.append((dev, sr, ch))
        # sd.InputStream 은 device 를 콜백 밖에서 지정해야 하므로 여기서는 (sr, ch) 만 돌려주고
        # device 는 sounddevice 기본값(또는 사용자가 고른 장치)을 그대로 쓴다.
        seen, out = set(), []
        for _dev, sr, ch in combos:
            if (sr, ch) not in seen:
                seen.add((sr, ch))
                out.append((sr, ch))
        return out

    @staticmethod
    def _explain(sd, err) -> str:
        try:
            devs = sd.query_devices()
            ins = [f"[{i}] {d['name']} ({d['max_input_channels']}ch)" for i, d in enumerate(devs)
                   if d.get("max_input_channels", 0) > 0]
        except Exception:
            ins = []
        if not ins:
            return ("마이크(입력 장치)를 찾지 못했습니다. 이 환경에 녹음 장치가 없거나 권한이 없습니다. "
                    "설정에서 마이크를 확인하거나 마이크 없이 글로 대화하세요.")
        return (f"마이크를 열지 못했습니다({type(err).__name__}: {err}). "
                f"입력 장치 후보: {', '.join(ins[:4])}. 다른 프로그램이 마이크를 쓰고 있으면 닫고 다시 시도하세요.")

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
        sr = getattr(self, "sample_rate", SAMPLE_RATE)
        if sr != SAMPLE_RATE and x.size > 1:      # 마이크가 16k 를 지원하지 않으면 여기서 16k 로 맞춘다
            n = int(round(x.size * SAMPLE_RATE / sr))
            if n > 1:
                x = np.interp(np.linspace(0.0, 1.0, n, endpoint=False),
                              np.linspace(0.0, 1.0, x.size, endpoint=False), x).astype(np.float32)
        # 입력이 지나치게 작은 장치(자동 게인 없는 마이크)는 말이 있어도 임계값을 못 넘는다.
        # 최근 최대 음량을 기준으로 부드럽게 증폭해 준다(과증폭은 6배까지만).
        peak = float(np.max(np.abs(x))) if x.size else 0.0
        self._peak = max(peak, getattr(self, "_peak", 0.0) * 0.995)
        if 0 < self._peak < 0.06:
            x = (x * min(6.0, 0.06 / self._peak)).astype(np.float32)
        self._q.put(x)

    @staticmethod
    def _is_speech(block: np.ndarray, noise: float) -> bool:
        """적응형 에너지 기준(1차). 정밀한 음성/비음성 판단은 Whisper 의 Silero VAD(vad_filter)가 한 번 더 한다.
        마이크 게인이 낮은 PC(작게 들리는 마이크)에서도 잡히도록 하한을 낮게 둔다."""
        rms = float(np.sqrt((block ** 2).mean()))
        return rms > max(0.0035, noise * 1.8)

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
                    self.on_status("🎤 듣는 중…")        # 소리가 실제로 들어오고 있다는 표시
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
                            self.on_status("받아쓰는 중…")
                            self._finish(audio)
                        else:
                            self.on_status("너무 짧았어요")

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
        except Exception as e:
            # 예전에는 조용히 넘겨서 '마이크는 켜졌는데 아무 반응 없음' 증상의 원인을 알 수 없었다.
            self.on_status(f"인식 오류: {type(e).__name__}: {str(e)[:80]}")

    def _finish(self, audio: np.ndarray):
        try:
            text, lang, conf = self._transcribe(audio, beam=3)
        except Exception as e:
            self.on_status(f"인식 오류: {type(e).__name__}: {str(e)[:80]}")
            return
        if not text.strip():
            self.on_status("무슨 말인지 못 들었어요(조용했거나 너무 짧았어요)")
            return
        if _is_hallucination(text):
            self.on_status("다시 한 번 말해 주세요")
            return
        if conf < 0.15:                      # 작은 모델/짧은 발화도 살리도록 기준을 낮춘다
            self.on_status(f"인식이 흐릿해요({conf:.2f}): {text[:30]}")
            return
        self.on_status("")
        self.on_final(text, lang)


def model_present(model_dir: Path) -> bool:
    return (model_dir / "model.bin").exists() and (model_dir / "config.json").exists()
