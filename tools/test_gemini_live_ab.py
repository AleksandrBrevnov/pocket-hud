import base64
import tempfile
import unittest
import wave
from pathlib import Path
from gemini_live_ab import read_pcm, payload, setup

class ReplayTests(unittest.TestCase):
    def test_setup_baseline_and_minimal(self):
        for profile in ("baseline", "minimal", "italian"):
            cfg = setup(profile)["setup"]
            self.assertEqual(cfg["model"], "models/gemini-4-live-translate")
            self.assertEqual(cfg["generationConfig"]["translationConfig"], {"targetLanguageCode": "ru", "echoTargetLanguage": False})
            self.assertEqual(cfg["generationConfig"]["responseModalities"], ["AUDIO"])
            self.assertEqual("systemInstruction" in cfg, profile != "minimal")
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
