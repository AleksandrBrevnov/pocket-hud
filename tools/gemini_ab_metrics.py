#!/usr/bin/env python3
"""Measure raw Gemini replay events against a human-checked WAV/phrase manifest."""

import argparse
from array import array
import collections
import json
from pathlib import Path
import re
import statistics
import sys
import unicodedata
from gemini_live_ab import pcm16_parts

SAMPLES_PER_WINDOW = 480  # 20 ms at 24 kHz
VOICE_RMS_THRESHOLD = 328  # approximately -40 dBFS
MIN_VOICE_WINDOWS = 3  # Ignore isolated bursts shorter than 60 ms
TOKEN = re.compile(r"\d+:\d{2}|[^\W_]+", re.UNICODE)


def number_words():
    units = ("", "uno", "due", "tre", "quattro", "cinque", "sei", "sette", "otto", "nove")
    teens = ("dieci", "undici", "dodici", "tredici", "quattordici", "quindici", "sedici",
             "diciassette", "diciotto", "diciannove")
    decades = ("venti", "trenta", "quaranta", "cinquanta", "sessanta", "settanta", "ottanta", "novanta")
    words = {"zero": "0"}
    words.update({word: str(number) for number, word in enumerate(units[1:], 1)})
    words.update({word: str(number) for number, word in enumerate(teens, 10)})
    for tens, decade in enumerate(decades, 2):
        for ones, suffix in enumerate(units):
            stem = decade[:-1] if ones in (1, 8) else decade
            words[stem + suffix] = str(tens * 10 + ones)
            if ones == 3:
                words[stem + "tré"] = words[stem + suffix]
    return words


ITALIAN_NUMBERS = number_words()


def tokenize(text, reconcile_formats=False):
    text = unicodedata.normalize("NFKC", text).casefold()
    if not reconcile_formats:
        return TOKEN.findall(text)
    text = re.sub(r"€\s*(\d+)|(\d+)\s*€", lambda m: (m[1] or m[2]) + " euro", text)
    tokens = []
    for token in TOKEN.findall(text):
        hours, separator, minutes = token.partition(":")
        if separator:
            tokens.append(str(int(hours)))
            if int(minutes):
                tokens.extend(("e", str(int(minutes))))
        else:
            tokens.append(ITALIAN_NUMBERS.get(token, token))
    return tokens


def word_errors(reference, hypothesis):
    row = list(range(len(hypothesis) + 1))
    for index, expected in enumerate(reference, 1):
        next_row = [index]
        for j, observed in enumerate(hypothesis, 1):
            next_row.append(min(row[j] + 1, next_row[-1] + 1, row[j - 1] + (expected != observed)))
        row = next_row
    return row[-1]


def score_transcript(reference, hypothesis):
    result = {}
    for prefix, reconcile in (("strict", False), ("format_normalized", True)):
        expected = tokenize(reference, reconcile)
        observed = tokenize(hypothesis, reconcile)
        edits = word_errors(expected, observed)
        result[prefix + "_word_errors"] = edits
        result[prefix + "_reference_words"] = len(expected)
        result[prefix + "_wer"] = edits / len(expected) if expected else None
    return result


class PcmActivity:
    def __init__(self):
        self.pending = array("h")
        self.starts = []
        self.ends = []
        self.window_run = 0
        self.window_run_start = None

    def add(self, data, arrival):
        pcm = array("h")
        pcm.frombytes(data)
        if sys.byteorder != "little":
            pcm.byteswap()
        self.pending.extend(pcm)
        stop = len(self.pending) // SAMPLES_PER_WINDOW * SAMPLES_PER_WINDOW
        for offset in range(0, stop, SAMPLES_PER_WINDOW):
            window = self.pending[offset:offset + SAMPLES_PER_WINDOW]
            power = sum(sample * sample for sample in window)
            if power < SAMPLES_PER_WINDOW * VOICE_RMS_THRESHOLD ** 2:
                self.window_run = 0
                continue
            if self.window_run == 0:
                self.window_run_start = arrival
            self.window_run += 1
            if self.window_run == MIN_VOICE_WINDOWS:
                self.starts.append(self.window_run_start)
                self.ends.append(arrival)
            elif self.window_run > MIN_VOICE_WINDOWS:
                self.ends[-1] = arrival
        del self.pending[:stop]


def measure_events(records):
    transcripts = {"input": [], "output": []}
    activity = PcmActivity()
    for record in records:
        t = record["t_s"]
        event = record["event"]
        content = event.get("serverContent") or event
        input_caption = content.get("inputTranscription") or content.get("inputAudioTranscription")
        for side, caption in (("input", input_caption), ("output", content.get("outputTranscription"))):
            text = (caption or {}).get("text", "")
            if text.strip():
                transcripts[side].append((t, text))
        for data in pcm16_parts(content):
            activity.add(data, t)
    summary = {}
    for side, captions in transcripts.items():
        summary[f"{side}_transcription"] = "".join(text for _, text in captions).strip()
        summary[f"{side}_caption_events_with_text"] = len(captions)
        summary[f"first_{side}_caption_s"] = captions[0][0] if captions else None
        summary[f"last_{side}_caption_s"] = captions[-1][0] if captions else None
    summary["first_active_pcm_arrival_s"] = activity.starts[0] if activity.starts else None
    summary["last_active_pcm_arrival_s"] = activity.ends[-1] if activity.ends else None
    return summary


def difference(value, reference_time):
    return value - reference_time if value is not None else None


def analyze_run(stats_file, manifest):
    stats = json.loads(stats_file.read_text(encoding="utf-8"))
    row = {"trial": stats_file.parent.name, **stats}
    event_path = stats_file.with_name("events.jsonl")
    if stats.get("input_sha256") != manifest["pcm_sha256"]:
        raise ValueError(f"{row['trial']} PCM digest does not match the reference")
    if not event_path.is_file():
        return row
    with event_path.open(encoding="utf-8") as events:
        row.update(measure_events(map(json.loads, events)))

    phrases = manifest["phrases"]
    if row["input_caption_events_with_text"] or row["status"] in {"observation_complete", "no_output"}:
        reference = " ".join(phrase["italian"] for phrase in phrases)
        row.update(score_transcript(reference, row["input_transcription"]))
    row["first_active_pcm_lag_from_first_phrase_s"] = difference(
        row["first_active_pcm_arrival_s"], phrases[0]["start_s"],
    )
    row["last_active_pcm_lag_from_last_phrase_end_s"] = difference(
        row["last_active_pcm_arrival_s"], phrases[-1]["end_s"],
    )
    row["first_output_caption_lag_from_first_phrase_s"] = difference(
        row["first_output_caption_s"], phrases[0]["start_s"],
    )
    row["last_output_caption_lag_from_last_phrase_end_s"] = difference(
        row["last_output_caption_s"], phrases[-1]["end_s"],
    )
    row["source_pcm_not_enqueued_ms"] = (row["input_bytes"] - row["sent_bytes"]) / 32
    return row


def summarize(rows):
    grouped = collections.defaultdict(list)
    for row in rows:
        grouped[row["profile"], row["chunk_ms"]].append(row)
    summary = []
    for (profile, chunk_ms), group in sorted(grouped.items()):
        observed = [row for row in group if row["status"] in {"observation_complete", "no_output"}]
        result = {
            "profile": profile,
            "chunk_ms": chunk_ms,
            "trials": len(group),
            "observation_windows_completed": len(observed),
            "trials_with_active_pcm": sum(row.get("first_active_pcm_arrival_s") is not None for row in observed),
            "interruptions": sum(row.get("interruption_events", 0) for row in group),
            "no_output": sum(row["status"] == "no_output" for row in group),
        }
        for field in ("strict_wer", "format_normalized_wer", "first_active_pcm_lag_from_first_phrase_s",
                      "last_active_pcm_lag_from_last_phrase_end_s", "source_pcm_not_enqueued_ms"):
            values = [row[field] for row in observed if row.get(field) is not None]
            result[field] = (
                {"median": statistics.median(values), "min": min(values), "max": max(values)}
                if values else None
            )
        summary.append(result)
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path, help="JSON with pcm_sha256 and timed phrases")
    parser.add_argument("results", type=Path, help="Replay output directory")
    parser.add_argument("--out", type=Path, required=True, help="Write detailed JSON report")
    args = parser.parse_args()
    manifest = json.loads(args.reference.read_text(encoding="utf-8"))
    if not manifest.get("phrases"):
        parser.error("reference has no phrases")
    rows = [analyze_run(path, manifest) for path in sorted(args.results.glob("*/metrics.json"))]
    if not rows:
        parser.error("no replay results found")
    summary = summarize(rows)
    report = {
        "reference_pcm_sha256": manifest["pcm_sha256"],
        "note": "Time metrics are arrival proxies, not playback or verified phrase boundaries. "
                "A completed observation window does not guarantee delivery of all translation.",
        "activity_rule": {"window_ms": 20, "min_consecutive_windows": MIN_VOICE_WINDOWS,
                          "rms_threshold_pcm16": VOICE_RMS_THRESHOLD},
        "summary": summary,
        "trials": rows,
    }
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
