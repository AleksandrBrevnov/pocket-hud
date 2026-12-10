import base64
import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import patch
from gemini_live_ab import CHUNKS_MS, PROMPTS, DeviceReplay, read_pcm, payload, setup, trials, summarize_events
from gemini_ab_metrics import score_transcript, measure_events

class ReplayTests(unittest.TestCase):
    def test_scoring_preserves_repetition_and_distinguishes_numeric_display_from_errors(self):
        score = score_transcript(
            "Non sono le due, sono le tre. Costava tredici euro, anzi trenta euro. No, no.",
            "Non sono le 2:00, sono le 3:00. Costava €13, anzi 30€. No.",
        )
        self.assertGreater(score["strict_word_errors"], 1)
        self.assertEqual(score["format_normalized_word_errors"], 1)
        self.assertEqual(score["format_normalized_reference_words"], 15)

    def test_timing_ignores_empty_captions_and_zero_or_brief_pcm(self):
        import struct

        def packet(t, frames):
            pcm = struct.pack("<" + "h" * len(frames), *frames)
            inline = {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": base64.b64encode(pcm).decode()}}
            return {"t_s": t, "event": {"serverContent": {"modelTurn": {"parts": [inline]}}}}

        events = [
            {"t_s": .1, "event": {"inputTranscription": {"text": "No,"}}},
            {"t_s": .2, "event": {"outputTranscription": {"languageCode": "ru"}}},
            packet(.3, [0] * 2400),
            packet(.4, [1200] * 480 + [0] * 1920),
            {"t_s": .45, "event": {"inputTranscription": {"text": " no."}}},
            {"t_s": .6, "event": {"outputTranscription": {"text": "Нет."}}},
            packet(.7, [56] * 960 + [2000] * 1440),
            packet(.8, [2000] * 480 + [0] * 1920),
            packet(.9, [0] * 2400),
        ]
        result = measure_events(events)
        self.assertEqual(result["input_transcription"], "No, no.")
        self.assertEqual(result["first_output_caption_s"], .6)
        self.assertEqual(result["first_active_pcm_arrival_s"], .7)
        self.assertEqual(result["last_active_pcm_arrival_s"], .8)

    def test_device_stages_pcm_as_text_safe_for_windows_adb_stdin(self):
        pcm = bytes(range(256)) * 2
        replay = DeviceReplay("adb", None, pcm)
        with patch.object(replay, "command") as command, replay:
            args, kw = command.call_args_list[1]
            self.assertIn("base64 -d", args[-1])
            self.assertNotIn(b"\x1a", kw["data"])
            self.assertEqual(pcm, base64.b64decode(kw["data"], validate=True))

    def test_setup_baseline_and_minimal(self):
        for profile in ("baseline", "minimal", "accuracy", "italian"):
            cfg = setup(profile)["setup"]
            self.assertEqual(cfg["model"], "models/gemini-4-live-translate")
            self.assertEqual(cfg["generationConfig"]["translationConfig"], {"targetLanguageCode": "ru", "echoTargetLanguage": False})
            self.assertEqual(cfg["generationConfig"]["responseModalities"], ["AUDIO"])
            self.assertEqual("systemInstruction" in cfg, profile != "minimal")
            if profile != "minimal":
                self.assertEqual(cfg["systemInstruction"]["parts"][0]["text"], PROMPTS[profile])

    def test_trials_cover_matrix_and_rotate_order(self):
        cases = list(trials(PROMPTS, CHUNKS_MS, 2))
        expected = {(profile, milliseconds) for profile in PROMPTS for milliseconds in CHUNKS_MS}
        self.assertEqual(len(cases), 32)
        self.assertEqual({(p, ms) for r, p, ms in cases if r == 1}, expected)
        self.assertEqual({(p, ms) for r, p, ms in cases if r == 2}, expected)
        self.assertNotEqual(cases[0][1:], cases[16][1:])

    def test_screening_uses_one_factor_at_a_time(self):
        cases = list(trials(PROMPTS, CHUNKS_MS, 2, screening=True))
        self.assertEqual(len(cases), 14)
        expected = {("baseline", ms) for ms in CHUNKS_MS} | {(profile, 100) for profile in PROMPTS}
        self.assertEqual({(p, ms) for _, p, ms in cases}, expected)

    def test_events_track_first_audio_and_do_not_mix_transcriptions_with_pcm(self):
        inline = {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "AQACAA=="}}
        events = [
            {"t_s": .1, "event": {"inputTranscription": {"text": " Non"}}},
            {"t_s": .5, "event": {"serverContent": {"outputTranscription": {"text": "Нет"}}}},
            {"t_s": .6, "event": {"serverContent": {"modelTurn": {"parts": [inline]}}}},
            {"t_s": .7, "event": {"serverContent": {"interrupted": True, "turnComplete": True}}},
            {"t_s": .9, "event": {"modelTurn": {"parts": [inline]}}},
        ]
        with tempfile.TemporaryDirectory() as directory:
            wav = Path(directory) / "translation.wav"
            stats = summarize_events(events, wav)
            self.assertEqual(stats["output_bytes"], 8)
            self.assertEqual(stats["first_audio_s"], .6)
            self.assertEqual(stats["last_audio_s"], .9)
            self.assertEqual(stats["interruption_events"], 1)
            self.assertEqual(stats["turn_complete_events"], 1)
            self.assertEqual(stats["input_transcription_events"], 1)
            with wave.open(str(wav), "rb") as audio:
                self.assertEqual(audio.getframerate(), 24000)
                self.assertEqual(audio.readframes(4), bytes([1, 0, 2, 0]) * 2)

    def test_audio_sample_rate_is_matched_as_a_parameter(self):
        inline = {"inlineData": {"mimeType": "audio/pcm;rate=240000", "data": "AQACAA=="}}
        with tempfile.TemporaryDirectory() as directory:
            wav = Path(directory) / "translation.wav"
            with self.assertRaisesRegex(ValueError, "sample rate"):
                summarize_events([{"t_s": .6, "event": {"modelTurn": {"parts": [inline]}}}], wav)
    def test_exact_pcm_payload(self):
        pcm = bytes(range(256)) * 5
        audio = payload(pcm)["realtimeInput"]["audio"]
        self.assertEqual(audio["mimeType"], "audio/pcm;rate=16000")
        self.assertEqual(base64.b64decode(audio["data"]), pcm)
    def test_wav_validation(self):
        with tempfile.TemporaryDirectory() as directory:
            p = Path(directory) / "sample.wav"
            pcm = b"\x00\x80\xff\x7f"
            for rate in (16000, 24000):
                with wave.open(str(p), "wb") as w:
                    w.setparams((1, 2, rate, 0, "NONE", "not compressed"))
                    w.writeframes(pcm)
                if rate == 16000:
                    self.assertEqual(read_pcm(p), pcm)
                else:
                    with self.assertRaises(ValueError):
                        read_pcm(p)

if __name__ == "__main__":
    unittest.main()
