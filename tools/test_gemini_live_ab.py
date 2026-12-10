import base64
import tempfile
import unittest
import wave
from pathlib import Path
from gemini_live_ab import CHUNKS_MS, PROMPTS, read_pcm, payload, setup, trials, summarize_events

class ReplayTests(unittest.TestCase):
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
