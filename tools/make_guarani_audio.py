#!/usr/bin/env python3
"""Record the Guaraní phrases with a neural voice.

Android has no Guaraní text-to-speech, so the audio is generated once on a computer with Meta's
MMS model for Guaraní (facebook/mms-tts-grn, licence CC-BY-NC 4.0 — non-commercial use only) and
shipped inside the app as app/src/main/assets/audio/gn/<item id>.mp3.

Run it again after adding Guaraní lines to phrases.txt or words.txt:
    pip install torch transformers numpy && python3 tools/make_guarani_audio.py
Needs ffmpeg. Existing files are kept; pass --all to redo everything.
"""
import os, subprocess, sys, zlib
import numpy as np
import torch
from transformers import AutoTokenizer, VitsModel

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CONTENT = os.path.join(ROOT, "app/src/main/assets/content")
OUT = os.path.join(ROOT, "app/src/main/assets/audio/gn")
RATE = 16000


def item_id(kind, ru):
    """Must match ContentParser.itemId() in the app."""
    return kind + format(zlib.crc32((kind + "|" + ru).encode("utf-8")), "08x")


def guarani_items():
    for name, kind in (("phrases.txt", "p"), ("words.txt", "w")):
        with open(os.path.join(CONTENT, name), encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line[0] in "#@":
                    continue
                cells = [c.strip() for c in line.split("|")]
                if len(cells) > 4 and cells[4]:
                    yield item_id(kind, cells[0]), cells[4]


def trim(wave, threshold=0.02, pad=int(0.08 * RATE)):
    loud = np.where(np.abs(wave) > threshold * np.abs(wave).max())[0]
    if len(loud) == 0:
        return wave
    return wave[max(0, loud[0] - pad): loud[-1] + pad]


def main():
    redo = "--all" in sys.argv
    os.makedirs(OUT, exist_ok=True)
    wanted = dict(guarani_items())
    for stale in set(os.listdir(OUT)) - {i + ".mp3" for i in wanted}:
        os.remove(os.path.join(OUT, stale))
    todo = {i: t for i, t in wanted.items() if redo or not os.path.exists(os.path.join(OUT, i + ".mp3"))}
    if not todo:
        print("nothing to do,", len(wanted), "recordings are in place")
        return
    model = VitsModel.from_pretrained("facebook/mms-tts-grn")
    tokenizer = AutoTokenizer.from_pretrained("facebook/mms-tts-grn")
    model.speaking_rate = 0.85          # a little slower than natural: this is for learners
    model.noise_scale = 0.5             # steadier voice
    assert model.config.sampling_rate == RATE
    for n, (ident, text) in enumerate(sorted(todo.items()), 1):
        # The model has no g̃; plain g is the closest sound.
        spoken = text.replace("g̃", "g").replace("G̃", "G")
        torch.manual_seed(7)
        with torch.no_grad():
            wave = model(**tokenizer(spoken, return_tensors="pt")).waveform[0].numpy()
        wave = trim(wave)
        wave = wave / max(1e-6, np.abs(wave).max()) * 0.89
        pcm = (wave * 32767).astype("<i2").tobytes()
        subprocess.run(
            ["ffmpeg", "-loglevel", "error", "-y", "-f", "s16le", "-ar", str(RATE), "-ac", "1", "-i", "-",
             "-ar", "22050", "-codec:a", "libmp3lame", "-b:a", "48k", os.path.join(OUT, ident + ".mp3")],
            input=pcm, check=True)
        print(f"{n}/{len(todo)} {ident} {len(wave) / RATE:.1f}s  {text}")


if __name__ == "__main__":
    main()
