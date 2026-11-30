"""오디오 재생기 (miniaudio, ffmpeg 불필요).

핵심: '지금 스피커에서 나오는 소리의 위치'를 샘플 카운터로 정확히 안다.
오디오 장치 콜백이 실제로 내보낸 샘플 수 = 재생 위치. 여기서 장치 지연(latency)만큼 뒤로 보정해
입 모양이 소리와 어긋나지 않게 한다. (time.time() 으로 추정하면 지연만큼 입이 앞선다)

한 개의 장치를 계속 열어 두고 클립을 이어 붙여 재생하므로 문장 사이 끊김/클릭 소리가 없다.
"""
from __future__ import annotations

import threading
import time
from collections import deque
from typing import Callable, Deque, Optional

import miniaudio
import numpy as np

from tts import SAMPLE_RATE, SpokenClip


class Player:
    def __init__(self, latency_ms: int = 60):
        self._lock = threading.Lock()
        self._queue: Deque[SpokenClip] = deque()
        self._cur: Optional[SpokenClip] = None
        self._pos = 0                       # 현재 클립에서 장치가 가져간 샘플 수
        self._started_at = 0.0
        self._on_start: Optional[Callable[[SpokenClip], None]] = None
        self._on_end: Optional[Callable[[SpokenClip], None]] = None
        self.latency_s = latency_ms / 1000.0
        self.device: Optional[miniaudio.PlaybackDevice] = None
        self.available = False
        self.last_error: Optional[str] = None
        self._open(latency_ms)

    def _open(self, latency_ms: int):
        """출력 장치를 연다. Windows 실제 PC 에서는 60ms 버퍼가 거부되는 장치가 있어
        버퍼를 키우며 몇 번 더 시도한다(실패하면 소리 없이 시간 기반으로만 진행)."""
        self.last_error = None
        for buf in (latency_ms, max(latency_ms, 150), max(latency_ms, 300), max(latency_ms, 500)):
            try:
                self.device = miniaudio.PlaybackDevice(
                    output_format=miniaudio.SampleFormat.SIGNED16, nchannels=1,
                    sample_rate=SAMPLE_RATE, buffersize_msec=int(buf))
                gen = self._generator()
                next(gen)
                self.device.start(gen)
                self.available = True
                self.latency_s = buf / 1000.0
                return
            except Exception as e:
                self.last_error = f"{type(e).__name__}: {e}"
                try:
                    if self.device is not None:
                        self.device.close()
                except Exception:
                    pass
                self.device = None
        # 오디오 장치가 없는 환경(서버 등)에서는 소리 없이 '시간 기반'으로 진행
        self.available = False
        self.device = None
        self._sim_thread = threading.Thread(target=self._simulate, daemon=True)
        self._sim_thread.start()

    # ---- 오디오 콜백 (장치 스레드)
    def _generator(self):
        required = yield b""
        while True:
            n = required
            out = np.zeros(n, dtype=np.int16)
            filled = 0
            while filled < n:
                with self._lock:
                    if self._cur is None and self._queue:
                        self._cur = self._queue.popleft()
                        self._pos = 0
                        started = self._cur
                    else:
                        started = None
                    cur = self._cur
                if started is not None and self._on_start:
                    self._on_start(started)
                if cur is None:
                    break
                take = min(n - filled, len(cur.pcm) - self._pos)
                out[filled:filled + take] = cur.pcm[self._pos:self._pos + take]
                self._pos += take
                filled += take
                if self._pos >= len(cur.pcm):
                    with self._lock:
                        self._cur = None
                    if self._on_end:
                        self._on_end(cur)
            required = yield out.tobytes()

    # ---- 장치가 없을 때: 실제 시간 흐름으로 가상 재생
    def _simulate(self):
        last = time.time()
        while True:
            time.sleep(0.01)
            now = time.time()
            dt, last = now - last, now
            with self._lock:
                if self._cur is None and self._queue:
                    self._cur = self._queue.popleft()
                    self._pos = 0
                    started = self._cur
                else:
                    started = None
                cur = self._cur
            if started is not None and self._on_start:
                self._on_start(started)
            if cur is None:
                continue
            self._pos += int(dt * SAMPLE_RATE)
            if self._pos >= len(cur.pcm):
                with self._lock:
                    self._cur = None
                if self._on_end:
                    self._on_end(cur)

    # ---- 공개 API
    def set_callbacks(self, on_start=None, on_end=None):
        self._on_start, self._on_end = on_start, on_end

    def enqueue(self, clip: SpokenClip):
        with self._lock:
            self._queue.append(clip)

    def stop(self):
        with self._lock:
            self._queue.clear()
            self._cur = None
            self._pos = 0

    @property
    def busy(self) -> bool:
        with self._lock:
            return self._cur is not None or bool(self._queue)

    def lip_state(self) -> tuple[float, float, bool]:
        """(입 벌림, 입 모양, 말하는 중). 장치 지연을 보정한 '실제로 들리는 위치' 기준."""
        with self._lock:
            cur, pos = self._cur, self._pos
        if cur is None:
            return 0.0, 0.0, False
        t = pos / SAMPLE_RATE - (self.latency_s if self.available else 0.0)
        o, f = cur.track.at(t)
        return o, f, True

    def close(self):
        if self.device:
            try:
                self.device.close()
            except Exception:
                pass
