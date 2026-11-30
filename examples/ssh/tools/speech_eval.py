#!/usr/bin/env python3
"""Vox's speech pipeline measured on public recordings: the words (WER) and who spoke (DER and more), as Listen does it.

The app's own steps are ported here line for line, so a change to them (or another model, or a setting) is measured
on the same audio before it ships:
  - hearing (Listen.hear): 100 ms blocks, the room's floor followed, a boosted copy (+6 dB, plus up to +18 dB in a
    quiet room) for two Silero detectors (0.45 and the quiet-voice second chance at 0.25, a phrase ends at 0.6 s of
    quiet), each phrase cut with 0.25 s before and 0.1 s after; a quiet phrase kept when the first detector heard
    under 30% of it;
  - words (VoiceEngine): Parakeet through sherpa-onnx, greedy, 4 threads; a line kept when Listen.usable() says so;
  - who (Speakers.Identifier): a voiceprint of the first 10 s, the people (an enrolled voice) and voice groups with
    the app's bars; speaker changes cut inside lines (Turns, sherpa-onnx's pyannote diarization on 30 s chunks); the
    voice groups of a finished conversation that sound alike merged (Listen.regroup).

  speech_eval.py fetch    --dir D [--models a,b] [--data asr|speakers|all]
  speech_eval.py asr      --dir D --model NAME [--sets clean,other,ami,soft] [--n 120] [--modes direct,listen]
  speech_eval.py speakers --dir D --voiceprint campp|resnet293 [--asr-model NAME] [--meetings 4] [--minutes 15]
  speech_eval.py report   --dir D              (markdown of every result in D/results)
  speech_eval.py selftest                      (the pure parts: WER, DER, the identifier; no data, no models)

Data (CC-BY-4.0; pinned by commit and SHA-256): LibriSpeech test-clean and test-other (openslr/librispeech_asr), AMI's
far-field microphone with words (edinburghcstr/ami, sdm) and with who spoke when (diarizers-community/ami, sdm).
Needs numpy, pyarrow, soundfile, scipy and sherpa-onnx (pip). WER here uses one simple normalizer for every model
(lower case, no punctuation, numbers as words, no fillers): compare models with it, not with leaderboards.
"""
import argparse
import hashlib
import io
import json
import math
import os
import re
import sys
import tarfile
import time
import urllib.request

HF = "https://huggingface.co"
GH = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

# name: (url, size, sha256)
DATA = {
    "librispeech-clean": (HF + "/datasets/openslr/librispeech_asr/resolve/71cacbfb7e2354c4226d01e70d77d5fca3d04ba1/clean/test/0000.parquet",
                          350452636, "7113aa4c3cf963fb54697145719a7725f984c8836d1c494a554cbb9f1a017df0"),
    "librispeech-other": (HF + "/datasets/openslr/librispeech_asr/resolve/71cacbfb7e2354c4226d01e70d77d5fca3d04ba1/other/test/0000.parquet",
                          332873172, "38e0c86a8104585c577badd707ca4331e20fa2c645f46180af0b7bcdecff9249"),
    "ami-words": (HF + "/datasets/edinburghcstr/ami/resolve/refs%2Fconvert%2Fparquet/sdm/test/0000.parquet",
                  257024744, "90eaf6b410dff4ab03a90af0ed6377c7e0947df55d08645382d4f5e36fd8a864"),
    "ami-speakers": (HF + "/datasets/diarizers-community/ami/resolve/8cdaae2eaf968f3b000b6eb1204ab9b8db006ed0/sdm/test-00000-of-00003.parquet",
                     328468433, "36f277c695a47e4f28b8f73060df611d89fa32deb0a095aca79330eb5d58249c"),
}

PV2 = HF + "/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/1ab9323565ddb038682214b292f588070a538ce2"
# name: files {file: (url, size, sha256)} or an archive (url, size, sha256) unpacked in place
MODELS = {
    # The files the app downloads today (Voice.kt), byte for byte.
    "parakeet-v2-app": {"files": {
        "encoder.int8.onnx": (PV2 + "/encoder.int8.onnx", 652184296, "a32b12d17bbbc309d0686fbbcc2987b5e9b8333a7da83fa6b089f0a2acd651ab"),
        "decoder.int8.onnx": (PV2 + "/decoder.int8.onnx", 7257753, "b6bb64963457237b900e496ee9994b59294526439fbcc1fecf705b31a15c6b4e"),
        "joiner.int8.onnx": (PV2 + "/joiner.int8.onnx", 1739080, "7946164367946e7f9f29a122407c3252b680dbae9a51343eb2488d057c3c43d2"),
        "tokens.txt": (PV2 + "/tokens.txt", 9384, "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d")}},
    # Candidates (sherpa-onnx's own int8 exports).
    "parakeet-unified": {"archive": (GH + "/asr-models/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming.tar.bz2",
                                     501350460, "99f63605b3a85a54c250c0869670a687b7d6598a47bf2421515e1f839a76e150")},
    "parakeet-ultra": {"archive": (GH + "/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8.tar.bz2",
                                   487134290, "d216b71d7f628b3f2f2a20ee7ead39ff0b075984959eb4bf6ddf8dc8da737c09")},
    "parakeet-v3": {"archive": (GH + "/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2",
                                487211443, "1495e91b59d7fc53ddca91f3431758ec99f8fa253fdb0e1e851be0f72b14b0f9")},
    "parakeet-v2-2611": {"archive": (GH + "/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8.tar.bz2",
                                     482440461, "6fc4426b54aa549a0019b8a75b8dea59164e71790a37ac56a045ad57f915f714")},
    "silero": {"files": {"silero_vad.onnx": (GH + "/asr-models/silero_vad.onnx", 643854,
                                             "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6")}},
    "campp": {"files": {"model.onnx": (GH + "/speaker-recongition-models/wespeaker_en_voxceleb_CAM%2B%2B_LM.onnx", 29281639,
                                       "231fe146b6ee64ffc39042e9953a1640fa3bd28c043ff3fcf0ea619e3aacb7ae")}},
    "resnet293": {"files": {"model.onnx": (GH + "/speaker-recongition-models/wespeaker_en_voxceleb_resnet293_LM.onnx", 114336527,
                                           "f65dbc820e534eef64ae12d1e289e20244d60e60f7f00d7b092092b1c458be2e")}},
    "pyannote-seg": {"files": {"model.onnx": (HF + "/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/9403a6902bb58e3d5ae8c7e77c3422de279db2e0/model.onnx",
                                              5992913, "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079")}},
}
ASR_MODELS = ["parakeet-v2-app", "parakeet-unified", "parakeet-ultra", "parakeet-v3", "parakeet-v2-2611"]
RATE = 16000


# ------------------------------------------------ fetching (pinned)

def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def download(url, path, size, digest):
    if os.path.exists(path) and os.path.getsize(path) == size:
        return path
    os.makedirs(os.path.dirname(path), exist_ok=True)
    part = path + ".part"
    have = os.path.getsize(part) if os.path.exists(part) else 0
    if have >= size:
        os.remove(part)
        have = 0
    req = urllib.request.Request(url, headers={"User-Agent": "vox-speech-eval", **({"Range": "bytes=%d-" % have} if have else {})})
    with urllib.request.urlopen(req, timeout=120) as r, open(part, "ab" if have and r.status == 206 else "wb") as out:
        while True:
            b = r.read(1 << 20)
            if not b:
                break
            out.write(b)
    got = sha256(part)
    if os.path.getsize(part) != size or got != digest:
        os.remove(part)
        raise SystemExit("%s: size or SHA-256 differs (got %s): the host changed it?" % (url, got))
    os.replace(part, path)
    return path


def fetch_model(d, name):
    m = MODELS[name]
    target = os.path.join(d, "models", name)
    if os.path.exists(os.path.join(target, ".complete")):
        return target
    os.makedirs(target, exist_ok=True)
    for f, (url, size, digest) in m.get("files", {}).items():
        download(url, os.path.join(target, f), size, digest)
    if "archive" in m:
        url, size, digest = m["archive"]
        arc = download(url, os.path.join(d, "cache", os.path.basename(url)), size, digest)
        with tarfile.open(arc, "r:bz2") as t:
            for member in t.getmembers():
                base = os.path.basename(member.name)
                if member.isfile() and (base.endswith(".onnx") or base == "tokens.txt"):
                    with t.extractfile(member) as src, open(os.path.join(target, base), "wb") as dst:
                        dst.write(src.read())
        os.remove(arc)
    open(os.path.join(target, ".complete"), "w").close()
    return target


def fetch_data(d, name):
    url, size, digest = DATA[name]
    return download(url, os.path.join(d, "data", name + ".parquet"), size, digest)


# ------------------------------------------------ text and WER

FILLERS = {"um", "uh", "hmm", "mm", "mhm", "ah", "oh", "er", "erm", "huh", "hm", "uhm", "mm-hmm", "uh-huh", "mmhmm"}
ONES = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split()
TENS = "_ _ twenty thirty forty fifty sixty seventy eighty ninety".split()


def number_words(n):
    if n < 20:
        return ONES[n]
    if n < 100:
        return TENS[n // 10] + ("" if n % 10 == 0 else " " + ONES[n % 10])
    if n < 1000:
        return ONES[n // 100] + " hundred" + ("" if n % 100 == 0 else " " + number_words(n % 100))
    if n < 1_000_000:
        return number_words(n // 1000) + " thousand" + ("" if n % 1000 == 0 else " " + number_words(n % 1000))
    return " ".join(ONES[int(c)] for c in str(n))


def say_number(tok):
    n = int(tok)
    if 1100 <= n <= 2099 and len(tok) == 4 and n % 100 != 0 and not (2000 <= n <= 2009):  # a year, as people say it
        return number_words(n // 100) + " " + (("oh " + ONES[n % 100]) if n % 100 < 10 else number_words(n % 100))
    return number_words(n)


def normalize(s):
    s = s.lower().replace("’", "'")
    s = re.sub(r"(\d),(\d)", r"\1\2", s)
    s = re.sub(r"(\d+)%", r"\1 percent", s)
    s = re.sub(r"[^a-z0-9' ]+", " ", s)
    words = []
    for w in s.split():
        w = w.strip("'")
        if not w or w in FILLERS:
            continue
        if w.isdigit():
            words += say_number(w).split()
        else:
            words.append(w)
    return words


def edit_distance(a, b):
    prev = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        cur = [i] + [0] * len(b)
        for j, y in enumerate(b, 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (x != y))
        prev = cur
    return prev[len(b)]


def wer(pairs):
    errs = sum(edit_distance(normalize(r), normalize(h)) for r, h in pairs)
    words = sum(len(normalize(r)) for r, _ in pairs)
    return 100.0 * errs / max(1, words), words


# ------------------------------------------------ Listen's hearing (Listen.kt), ported

def threshold(sensitivity=6):
    return min(0.7, max(0.2, 0.75 - 0.05 * min(10, max(1, sensitivity))))


def db(rms):
    return -100.0 if rms <= 1e-9 else max(-100.0, 20 * math.log10(rms))


def follow(floor, level):
    return floor + (level - floor) * 0.3 if level < floor else floor + min(0.02, (level - floor) * 0.01)


def auto_gain(floor):
    return min(18.0, max(0.0, -58.0 - floor))


def boosted(x, gain):
    import numpy as np
    y = x * gain
    a = np.abs(y)
    return np.where(a <= 0.8, y, np.copysign(0.8 + 0.2 * np.tanh((a - 0.8) / 0.2), y)).astype(np.float32)


def vad(model, thr, pause_ms=600, min_speech=0.25):
    import sherpa_onnx
    c = sherpa_onnx.VadModelConfig()
    c.silero_vad.model = model
    c.silero_vad.threshold = thr
    c.silero_vad.min_silence_duration = min(2000, max(200, pause_ms)) / 1000.0
    c.silero_vad.min_speech_duration = min_speech
    c.silero_vad.window_size = 512
    c.silero_vad.max_speech_duration = 20.0
    c.sample_rate = RATE
    return sherpa_onnx.VoiceActivityDetector(c, buffer_size_in_seconds=60)


def hear(audio, silero, boost=6.0, auto=True, second_chance=True, sensitivity=6, pause_ms=600, floor0=-70.0):
    """Listen.hear on a recording: the phrases it would queue, as (from, to, quiet) in samples, already padded
    (0.25 s before, 0.1 s after) the way emit() cuts them, plus (start, end) of the detector's own segment.
    floor0: the room's quiet level Listen has learned by then (it keeps following it while it runs)."""
    import numpy as np
    t = threshold(sensitivity)
    main = vad(silero, t, pause_ms)
    second = vad(silero, max(0.15, t - 0.2), pause_ms, 0.3) if second_chance else None
    floor = floor0
    out, mains, quiets = [], [], []
    total, fill = 0, 0
    window = np.zeros(512, dtype=np.float32)

    def emit(a, b, quiet):
        lo, hi = max(a - 4000, 0, total - RATE * 40 + 1), min(b + 1600, total)
        if hi - lo >= 4800:
            out.append((lo, hi, quiet, a, b))

    for at in range(0, len(audio) - 1599, 1600):
        block = audio[at:at + 1600]
        total += len(block)
        level = db(float(np.sqrt(np.mean(block.astype(np.float64) ** 2))))
        floor = min(-20.0, max(-100.0, follow(floor, level)))
        g = 10 ** ((boost + (auto_gain(floor) if auto else 0.0)) / 20)
        b = boosted(block, g)
        i = 0
        while i < len(b):
            take = min(512 - fill, len(b) - i)
            window[fill:fill + take] = b[i:i + take]
            fill += take
            i += take
            if fill == 512:
                main.accept_waveform(window.copy())
                if second:
                    second.accept_waveform(window.copy())
                fill = 0
        while not main.empty():
            s = main.front
            a = s.start
            mains.append((a, a + len(s.samples)))
            emit(a, a + len(s.samples), False)
            main.pop()
        if second:
            while not second.empty():
                s = second.front
                quiets.append((s.start, s.start + len(s.samples)))
                second.pop()
        keep = []
        for p in quiets:
            if total - p[1] < 24000:
                keep.append(p)
                continue
            covered = sum(max(0, min(q[1], p[1]) - max(q[0], p[0])) for q in mains)
            if covered < (p[1] - p[0]) * 0.3:
                emit(p[0], p[1], True)
        quiets = keep
        mains = [q for q in mains if total - q[1] <= RATE * 60]
    out.sort()
    return out


FILLER_WORDS = {"um", "uh", "hmm", "mm", "mhm", "ah", "oh", "er", "erm", "huh"}


def usable(text, quiet):
    t = text.strip()
    if len(t) < 2:
        return False
    words = [w for w in re.split(r"[^\w']+", t.lower()) if w and not w.startswith("_")]
    if not words:
        return False
    return len(words) >= 2 and any(w not in FILLER_WORDS for w in words) if quiet else True


# ------------------------------------------------ the recognizer (VoiceEngine)

class Asr:
    def __init__(self, d, name, threads=4):
        import sherpa_onnx
        m = fetch_model(d, name)
        f = lambda pre: next(os.path.join(m, x) for x in sorted(os.listdir(m)) if x.startswith(pre) and x.endswith(".onnx"))
        self.r = sherpa_onnx.OfflineRecognizer.from_transducer(encoder=f("encoder"), decoder=f("decoder"), joiner=f("joiner"),
                                                               tokens=os.path.join(m, "tokens.txt"), num_threads=threads,
                                                               sample_rate=RATE, feature_dim=80, decoding_method="greedy_search",
                                                               model_type="nemo_transducer")
        self.seconds = 0.0
        self.spent = 0.0

    def timed(self, samples):
        """VoiceEngine.timed: the text and its words with start times (s), from tokens starting with a space or ▁."""
        t0 = time.perf_counter()
        s = self.r.create_stream()
        s.accept_waveform(RATE, samples)
        self.r.decode_stream(s)
        res = s.result
        self.spent += time.perf_counter() - t0
        self.seconds += len(samples) / RATE
        words, w, at = [], "", 0.0
        toks, times = list(res.tokens), list(res.timestamps)
        if len(toks) == len(times):
            for tok, ts in zip(toks, times):
                if tok.startswith(" ") or tok.startswith("▁"):  # close(): a word ends (kept when it has text)
                    if w.strip():
                        words.append((w.strip(), at))
                    w = ""
                if not w:
                    at = ts
                w += tok.replace("▁", " ")
            if w.strip():
                words.append((w.strip(), at))
        return res.text.strip(), words


# ------------------------------------------------ voiceprints and the identifier (Speakers.kt), ported

def unit(v):
    import numpy as np
    n = float(np.linalg.norm(v))
    return v / n if n > 0 else v


def cos(a, b):
    import numpy as np
    return float(np.dot(a, b)) if len(a) == len(b) else -1.0


def mean(vs):
    import numpy as np
    return unit(np.sum(np.stack(vs), axis=0)) if vs else None


class Prints:
    def __init__(self, d, name, threads=2):
        import sherpa_onnx
        m = fetch_model(d, name)
        self.path = os.path.join(m, "model.onnx")
        self.ex = sherpa_onnx.SpeakerEmbeddingExtractor(sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=self.path, num_threads=threads))

    def print(self, samples):
        import numpy as np
        s = self.ex.create_stream()
        s.accept_waveform(sample_rate=RATE, waveform=samples)
        s.input_finished()
        if not self.ex.is_ready(s):
            return None
        return unit(np.array(self.ex.compute(s), dtype=np.float32))


class Bars:
    def __init__(self):
        self.person, self.margin, self.group, self.min_seconds = 0.50, 0.04, 0.55, 1.0
        self.max_groups, self.group_weight, self.veto_floor = 30, 50, 0.55


def keep_clean(prints):
    if len(prints) < 3:
        return prints
    m = mean(prints)
    sims = [cos(p, m) for p in prints]
    avg = sum(sims) / len(sims)
    sd = math.sqrt(sum((s - avg) ** 2 for s in sims) / len(sims))
    return [p for p, s in zip(prints, sims) if s >= max(0.3, avg - 2 * sd)]


def patterns(samples, min_group=3, k_max=5):
    if len(samples) < min_group * 2:
        return []
    for k in range(min(k_max, len(samples) // min_group), 1, -1):
        centers = [samples[0]]
        while len(centers) < k:
            centers.append(max(samples, key=lambda s: -max(cos(c, s) for c in centers)))
        assign = [0] * len(samples)
        for _ in range(20):
            assign = [max(range(len(centers)), key=lambda j: cos(centers[j], s)) for s in samples]
            for j in range(len(centers)):
                g = [s for s, a in zip(samples, assign) if a == j]
                if g:
                    centers[j] = mean(g)
        if all(assign.count(j) >= min_group for j in range(k)):
            return centers
    return []


class Person:
    def __init__(self, pid, samples):
        self.id, self.soft = pid, False
        self.centroid = mean(samples)
        self.patterns = patterns(samples)
        self.negatives = []


class Voice:
    def __init__(self, vid, v):
        self.id, self.centroid, self.count, self.updated = vid, v, 1, 0


class Identifier:
    """Speakers.Identifier, with the variants under test (variant "base" is the app's own)."""

    def __init__(self, people, bars, variant="base"):
        self.people, self.voices, self.bars, self.variant = people, [], bars, variant
        self.n = 0
        self.clock = 0
        self.last = None  # (voice, end time) of the last line given a voice (ctx)

    def score(self, p, v):
        s = cos(v, p.centroid) if p.centroid is not None else -1.0
        for pt in p.patterns:
            s = max(s, cos(v, pt))
        return s

    def identify(self, v, seconds, start=0.0, end=0.0):
        self.clock += 1
        ranked = sorted(((p, self.score(p, v)) for p in self.people), key=lambda x: -x[1])
        if ranked:
            best, s = ranked[0]
            bar = self.bars.person - (0.05 if best.soft else 0.0)
            enough = seconds >= self.bars.min_seconds - (0.3 if best.soft else 0.0)
            second = ranked[1][1] if len(ranked) > 1 else -1.0
            vetoed = any(cos(v, n) >= self.bars.veto_floor and cos(v, n) > s for n in best.negatives)
            if enough and s >= bar and s - second >= self.bars.margin and not vetoed:
                return ("person", best.id)
        if seconds < self.bars.min_seconds:
            return None
        return self.group(v, seconds, start, end)

    def group(self, v, seconds, start, end):
        best = max(self.voices, key=lambda g: cos(v, g.centroid), default=None)
        s = cos(v, best.centroid) if best else -1.0
        if best and s >= self.bars.group:
            self.absorb(best, v)
            return self.mark(best, end)
        if "ctx" in self.variant and self.last and seconds < 2.5 and start - self.last[1] <= 2.0:
            g = self.last[0]
            if cos(v, g.centroid) >= self.bars.group - 0.10:  # a short line right after: the same voice, unless clearly not
                return self.mark(g, end)
        if "short" in self.variant and seconds < 2.0:  # too short to start a voice of its own
            return self.mark(best, end) if best and s >= self.bars.group - 0.08 else None
        if len(self.voices) >= self.bars.max_groups:
            self.voices.remove(min(self.voices, key=lambda g: g.updated))
        self.n += 1
        g = Voice("Voice %d" % self.n, v)
        g.updated = self.clock
        self.voices.append(g)
        return self.mark(g, end)

    def mark(self, g, end):
        self.last = (g, end)
        return ("voice", g.id)

    def absorb(self, g, v):
        w = min(max(g.count, 1), self.bars.group_weight)
        g.centroid = unit(g.centroid * w + v)
        g.count += 1
        g.updated = self.clock


def regroup(lines, bar):
    """Listen.regroup: a finished conversation's voice groups whose lines' mean prints are at the group bar merge
    into the one heard first."""
    groups = {}
    for ln in lines:
        if ln.get("who") and ln["who"][0] == "voice" and ln.get("print") is not None:
            groups.setdefault(ln["who"][1], []).append(ln["print"])
    order = [g for g in dict.fromkeys(ln["who"][1] for ln in lines if ln.get("who") and ln["who"][0] == "voice") if g in groups]
    means = [(g, mean(groups[g])) for g in order]
    into = {}
    i = 0
    while i < len(means):
        j = i + 1
        while j < len(means):
            if cos(means[i][1], means[j][1]) >= bar:
                into[means[j][0]] = means[i][0]
                means.pop(j)
            else:
                j += 1
        i += 1
    for ln in lines:
        if ln.get("who") and ln["who"][0] == "voice":
            g = ln["who"][1]
            while g in into:
                g = into[g]
            ln["who"] = ("voice", g)


def recluster(lines, bar):
    """A candidate: every voiced line of the conversation clustered again at its end (average linkage on cosine, cut
    at the group bar; Lance-Williams updates), people kept; fixes early mistakes the online groups froze in."""
    import numpy as np
    idx = [i for i, ln in enumerate(lines) if ln.get("who") and ln["who"][0] == "voice" and ln.get("print") is not None]
    if len(idx) < 2:
        return
    x = np.stack([lines[i]["print"] for i in idx]).astype(np.float64)
    s = x @ x.T
    n = len(idx)
    np.fill_diagonal(s, -np.inf)
    size = np.ones(n)
    members = {i: [i] for i in range(n)}
    while len(members) > 1:
        k = int(np.argmax(s))
        a, b = divmod(k, n)
        if s[a, b] < bar:
            break
        row = (size[a] * s[a] + size[b] * s[b]) / (size[a] + size[b])
        s[a], s[:, a] = row, row
        s[a, a] = -np.inf
        s[b], s[:, b] = -np.inf, -np.inf
        size[a] += size[b]
        members[a] += members.pop(b)
    for c, (_, group) in enumerate(sorted(members.items(), key=lambda kv: min(kv[1]))):
        for i in group:
            lines[idx[i]]["who"] = ("voice", "R%d" % (c + 1))


def enroll(prints, clips):
    """Speakers.enroll: clips cut into 2-6 s pieces (the last piece up to 8 s), a print each, the odd ones out dropped."""
    out = []
    for clip in clips:
        at = 0
        while at < len(clip):
            end = len(clip) if len(clip) - at < RATE * 8 else at + RATE * 5
            if end - at >= RATE * 2:
                p = prints.print(clip[at:end])
                if p is not None:
                    out.append(p)
            at = end
    return keep_clean(out)


# ------------------------------------------------ speaker changes inside lines (Turns.kt), ported

class Turns:
    def __init__(self, d, voiceprint):
        import sherpa_onnx
        seg = sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(model=os.path.join(fetch_model(d, "pyannote-seg"), "model.onnx"))
        try:
            seg.window_shift_ratio = 0.5  # the app's (Turns.kt); older Python APIs have no such field
        except AttributeError:
            pass
        self.sd = sherpa_onnx.OfflineSpeakerDiarization(sherpa_onnx.OfflineSpeakerDiarizationConfig(
            segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(pyannote=seg, num_threads=2),
            embedding=sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=os.path.join(fetch_model(d, "campp"), "model.onnx"), num_threads=2),
            clustering=sherpa_onnx.FastClusteringConfig(num_clusters=-1, threshold=0.5),
            min_duration_on=0.24, min_duration_off=0.24))

    def split(self, chunk, named):
        import numpy as np
        if not any(len(p["samples"]) >= 48000 for p in chunk):
            return {}
        audio = np.concatenate([p["samples"] for p in chunk]).astype(np.float32)
        offsets, at = [], 0
        for p in chunk:
            offsets.append(at)
            at += len(p["samples"])
        segs = sorted(([s.start, s.end, s.speaker] for s in self.sd.process(audio).sort_by_start_time()), key=lambda t: t[0])
        if len({s[2] for s in segs}) < 2:
            return {}
        out = {}
        for i, p in enumerate(chunk):
            if len(p["samples"]) < 48000:
                continue
            fr = offsets[i] / RATE
            to = fr + len(p["samples"]) / RATE
            parts = within(segs, fr, to)
            if len(parts) < 2:
                continue
            seen = {}
            parts = absorb(parts, lambda t: seen.setdefault((t[0], t[1]), named(slice_(p["samples"], t))))
            parts = join_same(parts)
            if len(parts) < 2 or any(t[1] - t[0] < 1.5 for t in parts):
                continue
            cut = []
            for t in parts:
                a, b = int(t[0] * 1000), int(t[1] * 1000)
                w = [x for x in p["words"] if a <= x[1] < b]
                cut.append(dict(start=p["start"] + a / 1000, end=p["start"] + b / 1000, words=w, samples=slice_(p["samples"], t)))
            if any(len(c["words"]) < 2 for c in cut):
                continue
            out[p["id"]] = cut
        return out


def slice_(s, t):
    a = min(max(int(t[0] * RATE), 0), len(s))
    b = min(max(int(t[1] * RATE), a), len(s))
    return s[a:b]


def within(segs, fr, to):
    out = [[max(t[0], fr) - fr, min(t[1], to) - fr, t[2]] for t in segs if min(t[1], to) > max(t[0], fr)]
    if not out:
        return out
    out[0][0] = 0.0
    for k in range(1, len(out)):
        out[k - 1][1] = out[k][0]
    out[-1][1] = to - fr
    while len(out) > 1 and out[0][1] - out[0][0] < 1.5:
        out[1][0] = 0.0
        out.pop(0)
    while len(out) > 1 and out[-1][1] - out[-1][0] < 1.5:
        out[-2][1] = out[-1][1]
        out.pop()
    return out


def absorb(parts, named):
    lst = [list(p) for p in parts]
    while len(lst) > 1:
        i = next((k for k, t in enumerate(lst) if t[1] - t[0] < 1.5 or not named(t)), -1)
        if i < 0:
            break
        left = lst[i - 1] if i > 0 else None
        right = lst[i + 1] if i + 1 < len(lst) else None
        if right is None or (left is not None and left[1] - left[0] >= right[1] - right[0]):
            left[1] = lst[i][1]
        else:
            right[0] = lst[i][0]
        lst.pop(i)
    return lst


def join_same(parts):
    out = []
    for t in parts:
        if out and out[-1][2] == t[2]:
            out[-1][1] = t[1]
        else:
            out.append(list(t))
    return out


# ------------------------------------------------ scoring who spoke

def der(ref, hyp, length, collar=0.25, step=0.01):
    """Frame-based DER (missed + false alarm + confusion over reference speech), the hypothesis' labels mapped to the
    reference's one to one for the most overlap; frames within `collar` of a reference boundary not scored. ref:
    (start, end, speaker) in seconds, overlaps allowed; hyp: (start, end, label or None) where None is speech with no
    voice given. Also the share of reference speech under each kind of error."""
    import numpy as np
    n = int(length / step) + 1
    spk = sorted({r[2] for r in ref})
    ri = {s: i for i, s in enumerate(spk)}
    R = np.zeros((len(spk), n), dtype=bool)
    score = np.ones(n, dtype=bool)
    for a, b, s in ref:
        R[ri[s], int(a / step):int(b / step)] = True
        for x in (a, b):
            score[max(0, int((x - collar) / step)):int((x + collar) / step)] = False
    labels = sorted({h[2] for h in hyp if h[2] is not None})
    hi = {s: i for i, s in enumerate(labels)}
    H = np.full(n, -1, dtype=int)  # -1 silence, -2 speech with no voice, else label index
    for a, b, s in sorted(hyp):
        seg = H[int(a / step):int(b / step)]
        seg[seg == -1] = -2 if s is None else hi[s]
    over = np.zeros((len(labels), len(spk)))
    for li in range(len(labels)):
        m = (H == li) & score
        over[li] = R[:, m].sum(axis=1)
    mapping = assign(over) if labels and spk else {}
    nref = R[:, score].sum(axis=0)
    hs = H[score]
    speech = hs != -1
    missed = np.maximum(0, nref - speech.astype(int)).sum()
    fa = np.maximum(0, speech.astype(int) - nref).sum()
    correct = np.zeros(len(hs), dtype=int)
    Rs = R[:, score]
    for li, ci in mapping.items():
        correct += ((hs == li) & Rs[ci]).astype(int)
    conf = (np.minimum(nref, speech.astype(int)) - correct).sum()
    unvoiced = ((hs == -2) & (nref > 0)).sum()
    total = max(1, nref.sum())
    return dict(der=100.0 * (missed + fa + conf) / total, missed=100.0 * missed / total, false_alarm=100.0 * fa / total,
                confusion=100.0 * conf / total, unvoiced=100.0 * unvoiced / total, groups=len(labels), speakers=len(spk))


def assign(over):
    """Rows (labels) to columns (speakers) one to one for the most total overlap: scipy's Hungarian method, or exactly
    by trying every way when it is small (scipy missing)."""
    try:
        from scipy.optimize import linear_sum_assignment
        rows, cols = linear_sum_assignment(-over)
        return {int(r): int(c) for r, c in zip(rows, cols)}
    except ImportError:
        import itertools
        r, c = over.shape
        if min(r, c) > 7:
            raise
        best, way = -1.0, {}
        if r <= c:
            for cols in itertools.permutations(range(c), r):
                v = sum(over[i, cols[i]] for i in range(r))
                if v > best:
                    best, way = v, {i: cols[i] for i in range(r)}
        else:
            for rows in itertools.permutations(range(r), c):
                v = sum(over[rows[j], j] for j in range(c))
                if v > best:
                    best, way = v, {rows[j]: j for j in range(c)}
        return way


def dominant(ref, a, b):
    """The reference speaker over most of [a, b] and their share of it (overlaps count for each)."""
    have = {}
    for s0, s1, s in ref:
        o = min(b, s1) - max(a, s0)
        if o > 0:
            have[s] = have.get(s, 0) + o
    if not have:
        return None, 0.0
    s = max(have, key=have.get)
    return s, have[s] / max(1e-6, b - a)


# ------------------------------------------------ the commands

def read_rows(path, cols):
    import pyarrow.parquet as pq
    t = pq.read_table(path)
    have = t.column_names
    missing = [c for c in cols if c not in have]
    if missing:
        raise SystemExit("%s: no column %s (it has %s)" % (path, missing, have))
    return t.select(cols).to_pylist()


def audio_of(cell):
    import numpy as np
    import soundfile as sf
    data, sr = sf.read(io.BytesIO(cell["bytes"]), dtype="float32", always_2d=True)
    x = data.mean(axis=1)
    if sr != RATE:
        from scipy.signal import resample_poly
        g = math.gcd(sr, RATE)
        x = resample_poly(x, RATE // g, sr // g).astype(np.float32)
    return x


def pink(n, rng, dbfs):
    """n samples of 1/f noise at dbfs (a room through a microphone)."""
    import numpy as np
    spec = np.fft.rfft(rng.standard_normal(n))
    f = np.arange(len(spec), dtype=np.float64)
    f[0] = 1.0
    y = np.fft.irfft(spec / np.sqrt(f), n=n)
    return (y * 10 ** (dbfs / 20) / max(1e-9, np.sqrt(np.mean(y ** 2)))).astype(np.float32)


def room_floor(x, seconds=60):
    """The quiet level Listen would have learned of a recording: its 10th-percentile 0.1 s level (dBFS)."""
    import numpy as np
    n = min(len(x), int(seconds * RATE)) // 1600 * 1600
    if n == 0:
        return -70.0
    levels = [db(float(np.sqrt(np.mean(b.astype(np.float64) ** 2)))) for b in x[:n].reshape(-1, 1600)]
    return float(min(-20.0, max(-100.0, np.percentile(levels, 10))))


def soft_far(x, seed):
    """A soft voice across a room: speech at -42 dBFS, a short room reverb (RT60 0.35 s) and a quiet room's noise
    (-62 dBFS pink); deterministic."""
    import numpy as np
    rng = np.random.default_rng(seed)
    n = int(0.35 * RATE)
    rir = rng.standard_normal(n) * np.exp(-6.9 * np.arange(n) / n)
    rir[0] = 1.0
    y = np.convolve(x, rir / np.sqrt(np.sum(rir ** 2)))[:len(x)]
    y *= 10 ** (-42 / 20) / max(1e-9, np.sqrt(np.mean(y ** 2)))
    return (y + pink(len(y), rng, -62)).astype(np.float32)


def asr_sets(d, sets, n):
    rows = {}
    if "clean" in sets or "soft" in sets:
        r = read_rows(fetch_data(d, "librispeech-clean"), ["audio", "text"])
        k = max(1, len(r) // n)
        rows["clean"] = r[::k][:n]
        if "soft" in sets:
            rows["soft"] = rows["clean"]
        if "clean" not in sets:
            del rows["clean"]
    if "other" in sets:
        r = read_rows(fetch_data(d, "librispeech-other"), ["audio", "text"])
        rows["other"] = r[::max(1, len(r) // n)][:n]
    if "ami" in sets:
        r = [x for x in read_rows(fetch_data(d, "ami-words"), ["audio", "text", "begin_time", "end_time"])
             if x["text"] and x["end_time"] - x["begin_time"] >= 1.0]
        rows["ami"] = r[::max(1, len(r) // n)][:n]
    return rows


def cmd_asr(a):
    import numpy as np
    silero = os.path.join(fetch_model(a.dir, "silero"), "silero_vad.onnx")
    asr = Asr(a.dir, a.model, a.threads)
    sets = a.sets.split(",")
    result = dict(model=a.model, sherpa=sherpa_version(), n=a.n, sets={})
    for name, rows in asr_sets(a.dir, sets, a.n).items():
        direct, listen, lost = [], [], 0
        for i, row in enumerate(rows):
            x = audio_of(row["audio"])
            if name == "soft":
                x = soft_far(x, i)
            if "direct" in a.modes:
                direct.append((row["text"], asr.timed(x)[0]))
            if "listen" in a.modes:
                # As Listen would get it: the room (a quiet one, -66 dBFS; the soft voice's, -62) 2 s before and
                # 3 s after (its quiet-phrase check waits 1.5 s), under the speech too, with the room's level
                # learned already (Listen follows it all along).
                level = -62.0 if name == "soft" else -66.0
                rng = np.random.default_rng(20_000 + i)
                body = x if name == "soft" else x + pink(len(x), rng, level)
                stream = np.concatenate([pink(2 * RATE, rng, level), body, pink(3 * RATE, rng, level)]).astype(np.float32)
                said = []
                for lo, hi, quiet, _, _ in hear(stream, silero, floor0=level):
                    t = asr.timed(stream[lo:hi])[0]
                    if usable(t, quiet):
                        said.append(t)
                if not said:
                    lost += 1
                listen.append((row["text"], " ".join(said)))
        entry = dict(utterances=len(rows))
        if direct:
            entry["direct_wer"], entry["words"] = wer(direct)
        if listen:
            entry["listen_wer"], _ = wer(listen)
            entry["listen_lost"] = lost
        entry["examples"] = [dict(ref=r, hyp=h) for r, h in (direct or listen)[:3]]
        result["sets"][name] = entry
        print(a.model, name, {k: v for k, v in entry.items() if k != "examples"}, flush=True)
    result["rtf"] = asr.spent / max(1e-9, asr.seconds)
    save(a.dir, "asr-%s" % a.model, result)


def cmd_speakers(a):
    import numpy as np
    silero = os.path.join(fetch_model(a.dir, "silero"), "silero_vad.onnx")
    prints = Prints(a.dir, a.voiceprint)
    asr = Asr(a.dir, a.asr_model, a.threads) if a.asr_model else None
    turns = Turns(a.dir, a.voiceprint) if asr else None
    variants = a.variants.split(",")
    rows = read_rows(fetch_data(a.dir, "ami-speakers"), ["audio", "timestamps_start", "timestamps_end", "speakers"])[:a.meetings]
    result = dict(voiceprint=a.voiceprint, asr=a.asr_model, sherpa=sherpa_version(), minutes=a.minutes, meetings=[])
    for m, row in enumerate(rows):
        x = audio_of(row["audio"])[:int(a.minutes * 60 * RATE)]
        length = len(x) / RATE
        ref = [(s, min(e, length), k) for s, e, k in zip(row["timestamps_start"], row["timestamps_end"], row["speakers"]) if s < length]
        t0 = time.perf_counter()
        phrases = hear(x, silero, floor0=room_floor(x))
        lines = []
        for k, (lo, hi, quiet, a0, b0) in enumerate(phrases):
            s = x[lo:hi]
            text, words = asr.timed(s) if asr else ("", [])
            if asr and not usable(text, quiet):
                continue
            pr = prints.print(s[:160000])
            lines.append(dict(id=k, start=lo / RATE, end=hi / RATE, vad=(a0 / RATE, b0 / RATE), quiet=quiet, samples=s,
                              words=[(w, int(at * 1000)) for w, at in words], print=pr))
        spent = time.perf_counter() - t0
        meeting = dict(index=m, minutes=round(length / 60, 1), lines=len(lines), speakers=len({r[2] for r in ref}), seconds=round(spent, 1), variants={})
        # The person scenario: the one who talks most enrolled from their clean turns in the first half.
        talk = {}
        for s0, s1, k in ref:
            talk[k] = talk.get(k, 0) + (s1 - s0)
        me = max(talk, key=talk.get)
        clean = [(s0, s1) for s0, s1, k in ref if k == me and s1 - s0 >= 2.0 and s1 < length / 2 and
                 not any(k2 != me and min(s1, e2) > max(s0, b2) for b2, e2, k2 in ref)]
        clips, got = [], 0.0
        for s0, s1 in clean:
            if got >= 60:
                break
            clips.append(x[int(s0 * RATE):int(s1 * RATE)])
            got += s1 - s0
        me_prints = enroll(prints, clips)
        for variant in variants:
            people = [Person("me", me_prints)] if "me" in variant and len(me_prints) >= 3 else []
            ident = Identifier(people, Bars(), variant)
            vs = [dict(ln) for ln in lines]
            if "me" in variant:
                vs = [ln for ln in vs if ln["start"] >= length / 2]  # the enrollment's half is not scored
            for ln in vs:
                secs = len(ln["samples"]) / RATE
                ln["who"] = ident.identify(ln["print"], secs, ln["start"], ln["end"]) if ln["print"] is not None else None
            if "turns" in variant and turns:
                vs = apply_turns(vs, turns, prints, ident)
            regroup(vs, ident.bars.group)
            if "recluster" in variant:
                recluster(vs, ident.bars.group)
            hyp = [(ln["vad"][0], ln["vad"][1], ln["who"][1] if ln.get("who") else None) for ln in vs]
            scored = [r for r in ref if not ("me" in variant and r[1] < length / 2)]
            v = der(scored, hyp, length)
            # Lines: each one's voice against the speaker heard over most of it (80% or more of it).
            words = {}
            for ln in vs:
                s, share = dominant(scored, ln["vad"][0], ln["vad"][1])
                if s is not None and share >= 0.8 and ln.get("who"):
                    words.setdefault(ln["who"][1], []).append(s)
            pure = sum(max(lst.count(s) for s in set(lst)) for lst in words.values())
            v["purity"] = 100.0 * pure / max(1, sum(len(lst) for lst in words.values()))
            if people:
                dom = [dominant(scored, ln["vad"][0], ln["vad"][1]) for ln in vs]
                named = [d for ln, d in zip(vs, dom) if ln.get("who") == ("person", "me")]
                mine = [ln for ln, (s0, sh) in zip(vs, dom) if s0 == me and sh >= 0.8]
                v["me_precision"] = 100.0 * sum(1 for d in named if d[0] == me) / max(1, len(named))
                v["me_recall"] = 100.0 * sum(1 for ln in mine if ln.get("who") == ("person", "me")) / max(1, len(mine))
                v["me_lines"] = len(mine)
                v["me_named"] = len(named)
            meeting["variants"][variant] = {k: round(val, 2) if isinstance(val, float) else val for k, val in v.items()}
            print(a.voiceprint, "meeting", m, variant, meeting["variants"][variant], flush=True)
        result["meetings"].append(meeting)
    save(a.dir, "speakers-%s%s" % (a.voiceprint, "-asr" if asr else ""), result)


def apply_turns(lines, turns, prints, ident):
    """Listen.closeChunk: chunks of up to 30 s of speech (or until a 3 s pause), each line cut where the speaker
    changed, each part named from its own audio."""
    out, chunk, end = [], [], None

    def close():
        if not chunk:
            return
        cuts = turns.split(chunk, lambda s: len(s) >= RATE and prints.print(s) is not None)
        for ln in chunk:
            if ln["id"] in cuts:
                for part in cuts[ln["id"]]:
                    pr = prints.print(part["samples"])
                    who = ident.identify(pr, len(part["samples"]) / RATE, part["start"], part["end"]) if pr is not None else None
                    vad = (max(ln["vad"][0], part["start"]), min(ln["vad"][1], part["end"]))
                    out.append(dict(ln, start=part["start"], end=part["end"], vad=vad, samples=part["samples"], print=pr, who=who))
            else:
                out.append(ln)
        chunk.clear()

    for ln in lines:
        if end is not None and (ln["start"] - end >= 3.0):
            close()
        chunk.append(ln)
        end = ln["end"]
        if sum(len(c["samples"]) for c in chunk) >= RATE * 30:
            close()
            end = None
    close()
    return out


def sherpa_version():
    try:
        import sherpa_onnx
        return getattr(sherpa_onnx, "__version__", "?")
    except Exception:
        return "?"


def save(d, name, result):
    os.makedirs(os.path.join(d, "results"), exist_ok=True)
    path = os.path.join(d, "results", name + ".json")
    with open(path, "w") as f:
        json.dump(result, f, indent=1, default=float)
    print("saved", path)


def cmd_report(a):
    rd = os.path.join(a.dir, "results")
    if not os.path.isdir(rd):
        print("no results in", rd)
        return
    asr = [json.load(open(os.path.join(rd, f))) for f in sorted(os.listdir(rd)) if f.startswith("asr-")]
    spk = [json.load(open(os.path.join(rd, f))) for f in sorted(os.listdir(rd)) if f.startswith("speakers-")]
    out = ["# Vox speech pipeline: measured", ""]
    if asr:
        sets = sorted({s for r in asr for s in r["sets"]})
        out += ["## Words (WER %, lower is better; one normalizer for all; 'listen' = through Listen's hearing)", "",
                "| model | " + " | ".join("%s direct | %s listen" % (s, s) for s in sets) + " | speed (RTF) |",
                "|---|" + "---|---|" * len(sets) + "---|"]
        for r in asr:
            cells = []
            for s in sets:
                e = r["sets"].get(s, {})
                cells += ["%.2f" % e["direct_wer"] if "direct_wer" in e else "", "%.2f" % e["listen_wer"] if "listen_wer" in e else ""]
            out.append("| %s | %s | %.3f |" % (r["model"], " | ".join(cells), r.get("rtf", 0)))
        out.append("")
    for r in spk:
        out += ["## Who spoke: %s%s (AMI far-field, first %s min of %d meetings; mean over meetings)" % (
            r["voiceprint"], " + words and speaker-change cuts" if r.get("asr") else "", r["minutes"], len(r["meetings"])), "",
                "| variant | DER | missed | false alarm | confusion | no voice | purity | groups / speakers | me precision | me recall |",
                "|---|---|---|---|---|---|---|---|---|---|"]
        names = list(r["meetings"][0]["variants"]) if r["meetings"] else []
        for v in names:
            ms = [m["variants"][v] for m in r["meetings"] if v in m["variants"]]
            avg = lambda k: sum(x.get(k, 0) for x in ms) / max(1, len(ms))
            out.append("| %s | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f / %.1f | %s | %s |" % (
                v, avg("der"), avg("missed"), avg("false_alarm"), avg("confusion"), avg("unvoiced"), avg("purity"),
                avg("groups"), avg("speakers"), "%.1f" % avg("me_precision") if "me" in v else "", "%.1f" % avg("me_recall") if "me" in v else ""))
        out.append("")
    text = "\n".join(out)
    print(text)
    with open(os.path.join(a.dir, "report.md"), "w") as f:
        f.write(text + "\n")


def cmd_fetch(a):
    for m in (a.models.split(",") if a.models else []):
        print("model", m, fetch_model(a.dir, m), flush=True)
    for name in DATA:
        if a.data == "all" or (a.data == "asr" and name != "ami-speakers") or (a.data == "speakers" and name == "ami-speakers"):
            print("data", name, fetch_data(a.dir, name), flush=True)


def cmd_selftest(_):
    import numpy as np
    assert normalize("In 1990, Dr. Smith's 3 cats -- um -- ran 25%!") == \
        "in nineteen ninety dr smith's three cats ran twenty five percent".split(), normalize("In 1990, Dr. Smith's 3 cats")
    assert edit_distance("a b c".split(), "a x c d".split()) == 2
    assert abs(wer([("the cat sat", "the cat sat"), ("a b", "a")])[0] - 20.0) < 1e-9
    assert usable("ok", False) and not usable("um uh", True) and usable("well then", True) and not usable("a", False)
    # DER: two speakers, the hypothesis right but with the names swapped (mapping fixes it), then one confused half.
    ref = [(0.0, 10.0, "A"), (10.0, 20.0, "B")]
    assert der(ref, [(0.0, 10.0, "x"), (10.0, 20.0, "y")], 20.0, collar=0)["der"] < 0.2
    r = der(ref, [(0.0, 20.0, "x")], 20.0, collar=0)
    assert abs(r["confusion"] - 50.0) < 0.2 and r["missed"] < 0.2, r
    assert abs(der(ref, [(0.0, 10.0, None)], 20.0, collar=0)["missed"] - 50.0) < 0.2
    # The identifier: two well separated voices make two groups; a third close to the first joins it.
    rng = np.random.default_rng(1)
    a_, b_ = unit(rng.standard_normal(192)), unit(rng.standard_normal(192))
    near = lambda v, e: unit(v + e * unit(rng.standard_normal(192)))
    ident = Identifier([], Bars())
    got = [ident.identify(near(v, 0.5), 3.0) for v in (a_, b_, a_, b_, a_)]
    assert got[0] == got[2] == got[4] and got[1] == got[3] and got[0] != got[1], got
    assert ident.identify(near(a_, 0.5), 0.5) is None  # too short for a voice
    # A person enrolled: their prints name them; another voice does not get their name.
    me = Person("me", [near(a_, 0.4) for _ in range(8)])
    ident = Identifier([me], Bars())
    assert ident.identify(near(a_, 0.5), 3.0) == ("person", "me")
    assert ident.identify(near(b_, 0.5), 3.0)[0] == "voice"
    # Regroup: two groups of one voice merge; recluster finds the two voices again.
    lines = [dict(who=("voice", "V1"), print=near(a_, 0.3)), dict(who=("voice", "V2"), print=near(a_, 0.3)),
             dict(who=("voice", "V3"), print=near(b_, 0.3))]
    regroup(lines, 0.55)
    assert lines[0]["who"] == lines[1]["who"] != lines[2]["who"], lines
    recluster(lines, 0.55)
    assert lines[0]["who"] == lines[1]["who"] != lines[2]["who"]
    # Turns' rules: slivers at the edges go to their neighbours.
    assert within([[0, 1.0, 0], [1.0, 6.0, 1], [6.0, 6.5, 0]], 0.0, 6.5) == [[0.0, 6.5, 1]]
    assert join_same([[0, 2, 1], [2, 4, 1], [4, 6, 2]]) == [[0, 4, 1], [4, 6, 2]]
    assert say_number("2008") == "two thousand eight" and say_number("1066") == "one thousand sixty six"
    assert say_number("1905") == "nineteen oh five"
    print("selftest: ok")


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    f = sub.add_parser("fetch")
    f.add_argument("--dir", required=True)
    f.add_argument("--models", default="")
    f.add_argument("--data", default="all", choices=["all", "asr", "speakers", "none"])
    s = sub.add_parser("asr")
    s.add_argument("--dir", required=True)
    s.add_argument("--model", required=True, choices=ASR_MODELS)
    s.add_argument("--sets", default="clean,other,ami,soft")
    s.add_argument("--modes", default="direct,listen")
    s.add_argument("--n", type=int, default=120)
    s.add_argument("--threads", type=int, default=4)
    k = sub.add_parser("speakers")
    k.add_argument("--dir", required=True)
    k.add_argument("--voiceprint", default="campp", choices=["campp", "resnet293"])
    k.add_argument("--asr-model", default="", choices=[""] + ASR_MODELS)
    k.add_argument("--meetings", type=int, default=4)
    k.add_argument("--minutes", type=float, default=15)
    k.add_argument("--variants", default="base,ctx,short,ctx+short,recluster,me,me+ctx,turns")
    k.add_argument("--threads", type=int, default=4)
    r = sub.add_parser("report")
    r.add_argument("--dir", required=True)
    sub.add_parser("selftest")
    a = ap.parse_args()
    {"fetch": cmd_fetch, "asr": cmd_asr, "speakers": cmd_speakers, "report": cmd_report, "selftest": cmd_selftest}[a.cmd](a)


if __name__ == "__main__":
    main()
