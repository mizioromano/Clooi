"""Server voce di Clooi: Kokoro (open source) con le voci italiane Sara e Nicola."""
import io
import threading

import numpy as np
import soundfile as sf
from fastapi import FastAPI, Response
from kokoro_onnx import Kokoro
from pydantic import BaseModel

app = FastAPI(title="Clooi voce")
kokoro = Kokoro("kokoro-v1.0.onnx", "voices-v1.0.bin")
lock = threading.Lock()


class Req(BaseModel):
    text: str
    voice: str = "if_sara"
    speed: float = 0.9   # velocità finale del parlato
    pitch: float = 1.18  # tono: >1 più acuto (effetto robottino)
    lang: str = "it"


@app.get("/health")
def health():
    return {"ok": True}


@app.post("/tts")
def tts(r: Req):
    pitch = min(max(r.pitch, 0.7), 1.6)
    # Si genera più lento e poi si "accelera" il campionamento: tono più alto, velocità finale = speed.
    k_speed = min(max(r.speed / pitch, 0.5), 2.0)
    with lock:
        audio, sr = kokoro.create(r.text[:1500], voice=r.voice, speed=k_speed, lang=r.lang)
    # Ricampiona a 24 kHz mantenendo la durata: alcuni lettori non amano frequenze "strane".
    n_out = int(len(audio) / pitch)
    audio = np.interp(np.linspace(0, len(audio) - 1, n_out), np.arange(len(audio)), audio).astype(np.float32)
    buf = io.BytesIO()
    sf.write(buf, audio, sr, format="WAV", subtype="PCM_16")
    return Response(buf.getvalue(), media_type="audio/wav")
