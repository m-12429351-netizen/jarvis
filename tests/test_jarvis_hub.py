"""Tests for server/jarvis_hub.py (standard library unittest only)."""

from __future__ import annotations

import json
from pathlib import Path
import re
import sys
import threading
import unittest
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from server.jarvis_hub import (  # noqa: E402
    BLOCKED_BUTTONS,
    SILENT_ACTIONS,
    JarvisHub,
    decide_policy,
    make_server,
)

RESPONSE_KEYS = {"ok", "needs_confirm", "silent", "haptic_ms", "reply", "actions"}


class PolicyTests(unittest.TestCase):
    def test_decide_policy_l3_blocks_and_l2_runs(self):
        for word in ("发送", "Send", "SEND", "支付", "Pay", "付款", "转账", "删除", "Delete", "移除", "清空", "注销", "提交订单"):
            with self.subTest(word=word):
                self.assertEqual(decide_policy("tap_ui", word), (False, False))
        self.assertEqual(decide_policy("tap_ui", "播放"), (True, True))
        self.assertEqual(decide_policy("delegate_agent", "播放"), (True, False))
        self.assertEqual(decide_policy("open_app"), (True, True))
        self.assertEqual(decide_policy("send_message"), (True, False))

    def test_blocked_keywords_are_case_insensitive_substrings(self):
        for label in ("确认发送消息", "PLEASE DELETE NOW", "提交订单并支付"):
            with self.subTest(label=label):
                self.assertTrue(any(w in label.strip().lower() for w in BLOCKED_BUTTONS))
        # Labels outside the list are not blocked.
        self.assertEqual(decide_policy("tap_ui", "播放"), (True, True))


class HubRoutingTests(unittest.TestCase):
    def setUp(self):
        self.hub = JarvisHub()

    def assertShape(self, result):
        self.assertEqual(set(result.keys()), RESPONSE_KEYS)
        self.assertIsInstance(result["ok"], bool)
        self.assertIsInstance(result["needs_confirm"], bool)
        self.assertIsInstance(result["silent"], bool)
        self.assertIsInstance(result["haptic_ms"], int)
        self.assertIsInstance(result["reply"], str)
        self.assertIsInstance(result["actions"], list)

    def test_l1_silent_actions(self):
        cases = [
            ("帮我打开Spotify", {"action": "open_app", "target": "com.spotify.music"}),
            ("打开 Spotify", {"action": "open_app", "target": "com.spotify.music"}),
            ("暂停", {"action": "media_pause"}),
            ("先停一下", {"action": "media_pause"}),
            ("继续播放", {"action": "media_pause"}),
            ("播放", {"action": "media_pause"}),
            ("下一首", {"action": "media_next"}),
            ("切歌", {"action": "media_next"}),
            ("换一首", {"action": "media_next"}),
            ("上一首", {"action": "media_prev"}),
            ("静音", {"action": "toggle_mute"}),
            ("取消静音", {"action": "toggle_mute"}),
        ]
        for text, action in cases:
            with self.subTest(text=text):
                r = self.hub.handle(text)
                self.assertShape(r)
                self.assertTrue(r["ok"])
                self.assertFalse(r["needs_confirm"])
                self.assertTrue(r["silent"])
                self.assertEqual(r["reply"], "")
                self.assertEqual(r["haptic_ms"], 30)
                self.assertEqual(r["actions"], [action])

    def test_l1_ignores_trailing_punctuation(self):
        for text in ("打开 Spotify。", "暂停！", "下一首."):
            with self.subTest(text=text):
                r = self.hub.handle(text)
                self.assertTrue(r["silent"], text)
                self.assertEqual(r["reply"], "")

    def test_volume_is_clamped(self):
        cases = [
            ("音量调到 25%", 25),
            ("把音量调到 0", 0),
            ("音量调到150%", 100),
            ("音量调到 37", 37),
            ("把音量调到100%", 100),
        ]
        for text, expected in cases:
            with self.subTest(text=text):
                r = self.hub.handle(text)
                self.assertTrue(r["silent"])
                self.assertEqual(r["reply"], "")
                self.assertEqual(r["haptic_ms"], 30)
                self.assertEqual(r["actions"], [{"action": "set_volume", "value": expected}])

    def test_compound_sentences_do_not_hit_silent_rules(self):
        cases = [
            "打开 Spotify 顺便告诉我现在几点",
            "暂停音乐并查一下新闻",
            "把音量调到 30% 然后播放周杰伦",
            "播放音乐并打开 Spotify",
            "下一首以后告诉我歌名",
        ]
        for text in cases:
            with self.subTest(text=text):
                r = self.hub.handle(text)
                self.assertShape(r)
                self.assertFalse(r["needs_confirm"])
                self.assertFalse(r["silent"])
                self.assertEqual(r["actions"], [{"action": "delegate_agent", "query": text}])

    def test_time_query_is_spoken(self):
        for text in ("现在几点", "几点了？", "当前时间"):
            with self.subTest(text=text):
                r = self.hub.handle(text)
                self.assertShape(r)
                self.assertTrue(r["ok"])
                self.assertFalse(r["needs_confirm"])
                self.assertFalse(r["silent"])
                self.assertEqual(r["haptic_ms"], 15)
                self.assertRegex(r["reply"], r"^现在是 \d{2}:\d{2}。$")
                self.assertEqual(r["actions"], [])

    def test_l3_dangerous_buttons_need_confirmation(self):
        for button in sorted(BLOCKED_BUTTONS):
            with self.subTest(button=button):
                r = self.hub.handle("点一下", target_button=button)
                self.assertShape(r)
                self.assertTrue(r["ok"])
                self.assertTrue(r["needs_confirm"])
                self.assertFalse(r["silent"])
                self.assertEqual(r["haptic_ms"], 60)
                self.assertIn(button, r["reply"])
                self.assertEqual(r["actions"], [{"action": "confirm_tap", "target": button}])

    def test_l3_mixed_case_english_buttons(self):
        for button in ("Send", "SEND", "Pay", "Delete", "delete"):
            with self.subTest(button=button):
                r = self.hub.handle("click button", target_button=button)
                self.assertTrue(r["needs_confirm"])
                self.assertEqual(r["actions"], [{"action": "confirm_tap", "target": button}])

    def test_l2_normal_buttons_run_without_confirmation(self):
        for button in ("播放", "Play", "搜索", "下一步"):
            with self.subTest(button=button):
                r = self.hub.handle("点一下", target_button=button)
                self.assertShape(r)
                self.assertFalse(r["needs_confirm"])
                self.assertTrue(r["silent"])
                self.assertEqual(r["reply"], "")
                self.assertEqual(r["haptic_ms"], 30)
                self.assertEqual(r["actions"], [{"action": "tap_ui", "target": button}])

    def test_empty_text_is_silent(self):
        r = self.hub.handle("   ")
        self.assertShape(r)
        self.assertTrue(r["ok"])
        self.assertTrue(r["silent"])
        self.assertEqual(r["haptic_ms"], 0)
        self.assertEqual(r["reply"], "")
        self.assertEqual(r["actions"], [])

    def test_source_defaults_and_unknown_values(self):
        r = self.hub.handle("暂停", source="unknown-source", trigger="unknown-trigger")
        self.assertTrue(r["silent"])
        self.assertEqual(r["actions"], [{"action": "media_pause"}])


class HttpEndpointTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.hub = JarvisHub()
        cls.server = make_server("127.0.0.1", 0, cls.hub)
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.url = f"http://127.0.0.1:{cls.port}/command"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=5)

    def post(self, payload):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            self.url,
            data=data,
            headers={"Content-Type": "application/json; charset=utf-8"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            self.assertEqual(resp.status, 200)
            return json.loads(resp.read().decode("utf-8"))

    def test_http_silent_command_with_wake_word_trigger(self):
        body = self.post({"text": "打开 Spotify", "source": "phone", "trigger": "wake_word", "target_button": ""})
        self.assertEqual(set(body.keys()), RESPONSE_KEYS)
        self.assertTrue(body["ok"])
        self.assertFalse(body["needs_confirm"])
        self.assertTrue(body["silent"])
        self.assertEqual(body["haptic_ms"], 30)
        self.assertEqual(body["reply"], "")
        self.assertEqual(body["actions"], [{"action": "open_app", "target": "com.spotify.music"}])

    def test_http_confirmation_with_power_button_trigger(self):
        body = self.post({"text": "点发送", "source": "phone", "trigger": "power_button", "target_button": "Send"})
        self.assertTrue(body["needs_confirm"])
        self.assertFalse(body["silent"])
        self.assertEqual(body["haptic_ms"], 60)
        self.assertEqual(body["actions"], [{"action": "confirm_tap", "target": "Send"}])

    def test_http_default_trigger_when_missing(self):
        body = self.post({"text": "下一首", "source": "phone"})
        self.assertTrue(body["ok"])
        self.assertTrue(body["silent"])
        self.assertEqual(body["haptic_ms"], 30)
        self.assertEqual(body["actions"], [{"action": "media_next"}])

    def test_http_compound_goes_to_agent(self):
        body = self.post({"text": "打开 Spotify 顺便告诉我现在几点", "trigger": "cli"})
        self.assertFalse(body["silent"])
        self.assertEqual(body["actions"][0]["action"], "delegate_agent")

    def test_http_404_for_unknown_path(self):
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}/unknown",
            data=b"{}",
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            urllib.request.urlopen(req, timeout=5)
        self.assertEqual(ctx.exception.code, 404)
        self.assertEqual(ctx.exception.read().decode("utf-8"), '{"error": "not found"}')
        ctx.exception.close()


class AndroidParityTests(unittest.TestCase):
    @staticmethod
    def _kotlin_set(source: str, name: str) -> set[str]:
        match = re.search(rf"val {name}: Set<String>\s*=\s*setOf\((.*?)\)", source, re.S)
        if match is None:
            raise AssertionError(f"missing Kotlin set {name}")
        return set(re.findall(r'"([^"]+)"', match.group(1)))

    def test_kotlin_policy_matches_python_exactly(self):
        policy = (ROOT / "app/src/main/java/com/jarvis/assistant/assist/JarvisPolicy.kt").read_text(encoding="utf-8")
        self.assertEqual(self._kotlin_set(policy, "BLOCKED_BUTTONS"), BLOCKED_BUTTONS)
        self.assertEqual(self._kotlin_set(policy, "SILENT_ACTIONS"), SILENT_ACTIONS)

    def test_app_manifest_and_resources_declare_merged_shell_entries(self):
        base = ROOT / "app/src/main"
        manifest = (base / "AndroidManifest.xml").read_text(encoding="utf-8")
        for needle in (
            'android.permission.BIND_ACCESSIBILITY_SERVICE',
            'android.permission.BIND_VOICE_INTERACTION',
            'android.permission.SYSTEM_ALERT_WINDOW',
            'android.permission.VIBRATE',
            'android.permission.INTERNET',
            'android.permission.RECORD_AUDIO',
            'android.permission.FOREGROUND_SERVICE',
            'android.permission.FOREGROUND_SERVICE_MICROPHONE',
            'android:foregroundServiceType="microphone"',
            '.accessibility.JarvisAccessibilityService',
            '.service.JarvisService',
            '.assist.JarvisVoiceInteractionService',
            '.assist.JarvisVoiceInteractionSessionService',
            '.assist.JarvisRecognitionService',
            '@xml/accessibility_service_config',
            '@xml/voice_interaction_service',
        ):
            with self.subTest(needle=needle):
                self.assertIn(needle, manifest)
        accessibility = (base / "res/xml/accessibility_service_config.xml").read_text(encoding="utf-8")
        self.assertIn("android:canRetrieveWindowContent=\"true\"", accessibility)
        voice = (base / "res/xml/voice_interaction_service.xml").read_text(encoding="utf-8")
        self.assertIn("com.jarvis.assistant.assist.JarvisVoiceInteractionSessionService", voice)

    def test_both_triggers_use_the_real_local_wake_engine(self):
        assist = ROOT / "app/src/main/java/com/jarvis/assistant/assist/JarvisVoiceInteractionService.kt"
        voice = assist.read_text(encoding="utf-8")
        self.assertIn('"power_button"', voice)
        self.assertIn("JarvisService.start(host, JarvisService.ACTION_LISTEN)", voice)
        wake = (ROOT / "app/src/main/java/com/jarvis/assistant/voice/VoiceInput.kt").read_text(encoding="utf-8")
        self.assertIn("KeywordSpotter", wake)
        self.assertIn("WakeModel.KEYWORDS", wake)
        self.assertIn("@JARVIS", wake)
        self.assertNotIn("UnavailableWakeWordEngine", wake)

    def test_24h_wake_recovery_is_wired_in_manifest_and_receivers(self):
        manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        for needle in ("android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED", ".service.RestartReceiver"):
            self.assertIn(needle, manifest)
        boot = (ROOT / "app/src/main/java/com/jarvis/assistant/service/BootReceiver.kt").read_text(encoding="utf-8")
        self.assertIn("KeepAlive", boot)
        service = (ROOT / "app/src/main/java/com/jarvis/assistant/service/JarvisService.kt").read_text(encoding="utf-8")
        self.assertIn("onTaskRemoved", service)
        self.assertIn("KeepAlive.scheduleRestart", service)


if __name__ == "__main__":
    unittest.main()
