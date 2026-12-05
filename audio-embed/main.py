import logging
import subprocess
from typing import List

import numpy as np
import essentia
from fastapi import FastAPI
from pydantic import BaseModel
from essentia.standard import (
    CartesianToPolar,
    FFT,
    FrameGenerator,
    HighPass,
    MonoLoader,
    OnsetDetection,
    Onsets,
    Resample,
    TensorflowPredictEffnetDiscogs,
    Windowing,
)

essentia.log.infoActive = False
essentia.log.warningActive = False

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("audio-embed")

MODEL_PATH = "/models/discogs-effnet-bs64-1.pb"
EMBEDDING_OUTPUT = "PartitionedCall:1"
MODEL_SAMPLE_RATE = 16000
MODEL_VERSION = "discogs-effnet-bs64_v1"

PATCH_SECONDS = 128 * 256 / MODEL_SAMPLE_RATE
PATCH_HOP_SECONDS = 62 * 256 / MODEL_SAMPLE_RATE

SAMPLE_RATE = 44100
FRAME_SIZE = 4096
FRAME_HOP = 2048
FRAME_SECONDS = FRAME_HOP / SAMPLE_RATE
CHUNK_FRAMES = 512

RMS_WINDOW_SECONDS = 10.0
RMS_HOP_SECONDS = 5.0
PEAK_SECONDS = 30.0
INTRO_SECONDS = 20.0
LOUD_FRAME_SHARE = 0.2
HIHAT_CUTOFF_HZ = 6000.0
ONSET_FRAME_SIZE = 512
ONSET_HOP = 256
INTRO_FLOOR_DB = 60.0

SUB_BAND = (20.0, 80.0)
MID_BAND = (300.0, 3000.0)
AIR_BAND = (6000.0, 14000.0)

app = FastAPI()
model = TensorflowPredictEffnetDiscogs(graphFilename=MODEL_PATH, output=EMBEDDING_OUTPUT)
onset_window = Windowing(type="hann")
onset_fft = FFT(size=ONSET_FRAME_SIZE)
onset_polar = CartesianToPolar()
onset_detection = OnsetDetection(method="hfc", sampleRate=SAMPLE_RATE)
onsets = Onsets(frameRate=SAMPLE_RATE / ONSET_HOP)


class EmbedRequest(BaseModel):
    paths: List[str]


class AudioFeatures(BaseModel):
    introToPeakSubDelta: float | None = None
    peakSubDominance: float | None = None
    hiHatOnsetDensity: float | None = None
    midrangeScoop: float | None = None


class EmbedResult(BaseModel):
    path: str
    vector: List[float] | None = None
    peakVector: List[float] | None = None
    peakStartMs: int | None = None
    features: AudioFeatures | None = None


class EmbedResponse(BaseModel):
    modelVersion: str
    dim: int
    results: List[EmbedResult]


@app.get("/health")
async def health():
    return {"status": "ok", "modelVersion": MODEL_VERSION}


@app.post("/embed", response_model=EmbedResponse)
async def embed(req: EmbedRequest):
    results = []
    dim = 0
    for path in req.paths:
        result = _analyse(path)
        if result.vector is not None:
            dim = len(result.vector)
        results.append(result)
    return EmbedResponse(modelVersion=MODEL_VERSION, dim=dim, results=results)


def _analyse(path: str) -> EmbedResult:
    try:
        audio = _load(path)
        patches = model(Resample(inputSampleRate=SAMPLE_RATE, outputSampleRate=MODEL_SAMPLE_RATE)(audio))
        if patches is None or len(patches) == 0:
            return EmbedResult(path=path)
        bands = _band_energies(audio)
        duration = len(audio) / SAMPLE_RATE
        peak_start, peak_end = _peak_window(bands["total"], duration)
        peak_frames = slice(int(peak_start / FRAME_SECONDS), max(int(peak_end / FRAME_SECONDS), 1))
        peak_audio = audio[int(peak_start * SAMPLE_RATE):int(peak_end * SAMPLE_RATE)]
        return EmbedResult(
            path=path,
            vector=_normalised_mean(patches),
            peakVector=_normalised_mean(_patches_in(patches, peak_start, peak_end)),
            peakStartMs=int(round(peak_start * 1000)),
            features=AudioFeatures(
                introToPeakSubDelta=_intro_to_peak_sub_delta(bands["sub"], duration),
                peakSubDominance=_peak_sub_dominance(bands["sub"], bands["total"]),
                hiHatOnsetDensity=_hihat_onset_density(peak_audio),
                midrangeScoop=_midrange_scoop(bands, peak_frames),
            ),
        )
    except Exception as exc:
        logger.error(f"Failed to analyse {path}: {exc}")
        return EmbedResult(path=path)


def _load(path: str) -> np.ndarray:
    try:
        return MonoLoader(filename=path, sampleRate=SAMPLE_RATE)()
    except RuntimeError:
        decoded = subprocess.run(
            ["ffmpeg", "-v", "error", "-i", path, "-vn", "-ac", "1", "-ar", str(SAMPLE_RATE), "-f", "f32le", "-"],
            capture_output=True,
            check=True,
        )
        return np.frombuffer(decoded.stdout, dtype=np.float32).copy()


def _band_energies(audio: np.ndarray) -> dict:
    if len(audio) < FRAME_SIZE:
        audio = np.pad(audio, (0, FRAME_SIZE - len(audio)))
    frames = np.lib.stride_tricks.sliding_window_view(audio, FRAME_SIZE)[::FRAME_HOP]
    freqs = np.fft.rfftfreq(FRAME_SIZE, 1.0 / SAMPLE_RATE)
    masks = {
        "sub": (freqs >= SUB_BAND[0]) & (freqs < SUB_BAND[1]),
        "mid": (freqs >= MID_BAND[0]) & (freqs < MID_BAND[1]),
        "air": (freqs >= AIR_BAND[0]) & (freqs < AIR_BAND[1]),
        "total": freqs >= SUB_BAND[0],
    }
    window = np.hanning(FRAME_SIZE).astype(np.float32)
    energies = {name: [] for name in masks}
    for start in range(0, len(frames), CHUNK_FRAMES):
        power = np.abs(np.fft.rfft(frames[start:start + CHUNK_FRAMES] * window, axis=1)) ** 2
        for name, mask in masks.items():
            energies[name].append(power[:, mask].sum(axis=1))
    return {name: np.concatenate(parts) for name, parts in energies.items()}


def _window_means(energy: np.ndarray, window_seconds: float, hop_seconds: float) -> np.ndarray:
    window = max(int(round(window_seconds / FRAME_SECONDS)), 1)
    hop = max(int(round(hop_seconds / FRAME_SECONDS)), 1)
    if len(energy) <= window:
        return np.array([energy.mean()])
    return np.array([energy[i:i + window].mean() for i in range(0, len(energy) - window + 1, hop)])


def _peak_window(total: np.ndarray, duration: float) -> tuple[float, float]:
    if duration <= PEAK_SECONDS:
        return 0.0, duration
    rms = np.sqrt(_window_means(total, RMS_WINDOW_SECONDS, RMS_HOP_SECONDS))
    per_peak = int((PEAK_SECONDS - RMS_WINDOW_SECONDS) / RMS_HOP_SECONDS) + 1
    scores = [rms[i:i + per_peak].mean() for i in range(max(len(rms) - per_peak + 1, 1))]
    start = min(int(np.argmax(scores)) * RMS_HOP_SECONDS, duration - PEAK_SECONDS)
    return start, start + PEAK_SECONDS


def _patches_in(patches: np.ndarray, start: float, end: float) -> np.ndarray:
    centres = np.arange(len(patches)) * PATCH_HOP_SECONDS + PATCH_SECONDS / 2
    inside = patches[(centres >= start) & (centres < end)]
    return inside if len(inside) > 0 else patches


def _normalised_mean(patches: np.ndarray) -> List[float]:
    vector = np.mean(patches, axis=0)
    norm = float(np.linalg.norm(vector))
    if norm > 0:
        vector = vector / norm
    return [float(x) for x in vector]


def _intro_to_peak_sub_delta(sub: np.ndarray, duration: float) -> float | None:
    if duration < INTRO_SECONDS + RMS_WINDOW_SECONDS:
        return None
    intro = sub[:int(INTRO_SECONDS / FRAME_SECONDS)].mean()
    loud = np.percentile(_window_means(sub, RMS_WINDOW_SECONDS, RMS_HOP_SECONDS), 90)
    if loud <= 0:
        return None
    floor = loud * 10.0 ** (-INTRO_FLOOR_DB / 10.0)
    return float(10.0 * np.log10(loud / max(intro, floor)))


def _peak_sub_dominance(sub: np.ndarray, total: np.ndarray) -> float | None:
    count = max(int(len(total) * LOUD_FRAME_SHARE), 1)
    loudest = np.argsort(total)[-count:]
    energy = total[loudest].sum()
    if energy <= 0:
        return None
    return float(sub[loudest].sum() / energy)


def _hihat_onset_density(audio: np.ndarray) -> float | None:
    if len(audio) < ONSET_FRAME_SIZE:
        return None
    filtered = HighPass(cutoffFrequency=HIHAT_CUTOFF_HZ, sampleRate=SAMPLE_RATE)(audio)
    detection = []
    for frame in FrameGenerator(filtered, frameSize=ONSET_FRAME_SIZE, hopSize=ONSET_HOP, startFromZero=True):
        magnitude, phase = onset_polar(onset_fft(onset_window(frame)))
        detection.append(onset_detection(magnitude, phase))
    times = onsets(essentia.array([detection]), [1])
    return float(len(times) * SAMPLE_RATE / len(audio))


def _midrange_scoop(bands: dict, frames: slice) -> float | None:
    mid = bands["mid"][frames].sum()
    edges = bands["sub"][frames].sum() + bands["air"][frames].sum()
    if mid <= 0 or edges <= 0:
        return None
    return float(10.0 * np.log10(edges / mid))
