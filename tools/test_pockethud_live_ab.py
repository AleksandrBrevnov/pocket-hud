import unittest

from pockethud_live_ab import replay_comparison


class PocketHudLiveReplayTest(unittest.TestCase):
    def setUp(self):
        self.metrics = {
            # 1500 bytes of reference data end in a partial 20 ms chunk.
            "source_bytes": 1500,
            "tail_ms": 25,
            "captured_bytes": 2300,
            "offered_bytes": 2300,
            "ws_accepted_bytes": 2300,
            "overflow_bytes": 0,
            "cleared_bytes": 0,
            "not_sent_bytes": 0,
            "rejected_chunks": 0,
            "queued_chunks": 0,
        }
        self.events = [
            {"event": "input_replay_end", "pcm_sha256": "reference"},
            {"event": "capture_archive", "finalized": True, "bytes": 2300, "error": None},
        ]

    def test_partial_final_frame_and_silence_reconcile(self):
        result = replay_comparison(self.metrics, self.events, "reference")
        self.assertTrue(result["input_replay_comparable"])
        self.assertEqual(result["pcm_expected_with_tail_bytes"], 2300)

    def test_identical_source_hash_does_not_hide_lost_pcm(self):
        self.metrics.update(ws_accepted_bytes=0, cleared_bytes=2300)
        result = replay_comparison(self.metrics, self.events, "reference")
        self.assertTrue(result["device_input_matches_host_pcm"])
        self.assertFalse(result["pcm_balance_ok"])
        self.assertFalse(result["input_replay_comparable"])

    def test_incomplete_capture_archive_invalidates_comparison(self):
        self.events[1]["finalized"] = False
        result = replay_comparison(self.metrics, self.events, "reference")
        self.assertTrue(result["pcm_balance_ok"])
        self.assertFalse(result["capture_archive_ok"])
        self.assertFalse(result["input_replay_comparable"])
