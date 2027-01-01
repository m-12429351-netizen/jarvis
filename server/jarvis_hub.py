#!/usr/bin/env python3
"""Jarvis Hub: local HTTP command service for the phone and desktop voice triggers.

Only the Python standard library is used. Run it directly:

    python3 server/jarvis_hub.py

Environment variables:
    JARVIS_HOST  Bind address (default: 0.0.0.0)
    JARVIS_PORT  Bind port (default: 8765)

Endpoint: POST /command
Input:    {"text": str, "source": "phone" | "desktop", "trigger": "wake_word" | "power_button" | "cli", "target_button": str}
Output:   {"ok": bool, "needs_confirm": bool, "silent": bool, "haptic_ms": int, "reply": str, "actions": list[dict]}

Product rules (keep in sync with android-oppo/src/main/java/com/local/jarvis/JarvisPolicy.kt):
  * L1 silent direct actions: whole-sentence anchored, success is silent with a 30 ms vibration.
  * L2 auto execution inside apps: no confirmation dialogs.
  * L3 confirmation line: irreversible button labels always stop before the tap.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
import subprocess
import sys
import urllib.parse
from typing import Any, Callable

# Same list as JarvisPolicy.BLOCKED_BUTTONS in the Android shell. Lower-case comparison.
BLOCKED_BUTTONS = {
    "发送", "send", "支付", "pay", "付款", "转账",
    "删除", "delete", "移除", "清空", "注销", "提交订单",
}

# Same list as JarvisPolicy.SILENT_ACTIONS in the Android shell.
SILENT_ACTIONS = {
    "open_app", "media_next", "media_prev", "media_pause",
    "set_volume", "toggle_mute", "toggle_wifi", "toggle_bluetooth", "tap_ui",
}

# A pure time question. A compound sentence that also asks the time goes to the agent.
TIME_QUERY = re.compile(r"^(?:请问\s*)?(?:现在\s*几点(?:了)?|几点了|当前时间(?:是)?(?:多少)?)$")

TRIGGERS = {"wake_word", "power_button", "cli", "phone"}
SOURCES = {"phone", "desktop"}


def decide_policy(action: str, target_text: str = "") -> tuple[bool, bool]:
    """Return (auto_run, silent) for an action and its target label.

    A blocked button label (L3) is never run automatically and is never silent.
    Actions in SILENT_ACTIONS run directly and silently; other actions run directly
    but may be spoken (L2 / information queries).
    """
    cleaned = (target_text or "").strip().lower()
    if any(word in cleaned for word in BLOCKED_BUTTONS):
        return False, False
    if action in SILENT_ACTIONS:
        return True, True
    return True, False


class LocalController:
    """Cross-platform base executor used when the hub runs on a computer."""

    def open_spotify(self, query: str = "") -> bool:
        uri = f"spotify:search:{urllib.parse.quote(query)}" if query else "spotify:"
        try:
            if sys.platform.startswith("win"):
                os.startfile(uri)  # type: ignore[attr-defined]
            elif sys.platform == "darwin":
                subprocess.Popen(["open", uri])
            else:
                subprocess.Popen(["xdg-open", uri])
            return True
        except Exception:
            return False

    def media_key(self, kind: str) -> bool:
        try:
            if sys.platform.startswith("win"):
                vk_map = {"pause": 0xB3, "next": 0xB0, "prev": 0xB1, "mute": 0xAD}
                vk = vk_map[kind]
                ps = (
                    "$w = New-Object -ComObject WScript.Shell; "
                    f"$w.SendKeys([char]{vk})"
                )
                subprocess.run(["powershell", "-NoProfile", "-Command", ps], check=True)
                return True
            if sys.platform == "darwin":
                cmd_map = {
                    "pause": 'tell application "Spotify" to playpause',
                    "next": 'tell application "Spotify" to next track',
                    "prev": 'tell application "Spotify" to previous track',
                    "mute": "set volume output muted not (output muted of (get volume settings))",
                }
                subprocess.run(["osascript", "-e", cmd_map[kind]], check=True)
                return True
            ctl_map = {
                "pause": ["playerctl", "play-pause"],
                "next": ["playerctl", "next"],
                "prev": ["playerctl", "previous"],
                "mute": ["pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle"],
            }
            subprocess.run(ctl_map[kind], check=True)
            return True
        except Exception:
            return False

    def set_volume(self, level: int) -> bool:
        level = max(0, min(100, int(level)))
        try:
            if sys.platform == "darwin":
                subprocess.run(["osascript", "-e", f"set volume output volume {level}"], check=True)
                return True
            if sys.platform.startswith("linux"):
                subprocess.run(["pactl", "set-sink-volume", "@DEFAULT_SINK@", f"{level}%"], check=True)
                return True
            return True  # Windows and OPPO phone execute through their own clients
        except Exception:
            return False


@dataclass(frozen=True)
class SilentRule:
    pattern: re.Pattern[str]
    action_name: str
    build_payload: Callable[[re.Match[str]], dict[str, Any]]
    run_local: Callable[[LocalController, re.Match[str]], bool]


def build_silent_rules() -> list[SilentRule]:
    """Whole-sentence anchored L1 rules. A compound sentence never matches."""
    return [
        SilentRule(
            re.compile(r"^(?:帮我\s*)?(?:打开|启动)\s*spotify$", re.I),
            "open_app",
            lambda _: {"action": "open_app", "target": "com.spotify.music"},
            lambda ctl, _: ctl.open_spotify(),
        ),
        SilentRule(
            re.compile(r"^(?:暂停|先停一下|继续播放|播放)$"),
            "media_pause",
            lambda _: {"action": "media_pause"},
            lambda ctl, _: ctl.media_key("pause"),
        ),
        SilentRule(
            re.compile(r"^(?:下一首|切歌|换一首)$"),
            "media_next",
            lambda _: {"action": "media_next"},
            lambda ctl, _: ctl.media_key("next"),
        ),
        SilentRule(
            re.compile(r"^上一首$"),
            "media_prev",
            lambda _: {"action": "media_prev"},
            lambda ctl, _: ctl.media_key("prev"),
        ),
        SilentRule(
            re.compile(r"^(?:静音|取消静音)$"),
            "toggle_mute",
            lambda _: {"action": "toggle_mute"},
            lambda ctl, _: ctl.media_key("mute"),
        ),
        SilentRule(
            re.compile(r"^(?:把\s*)?音量\s*调到\s*(\d{1,3})\s*%?$"),
            "set_volume",
            lambda m: {"action": "set_volume", "value": max(0, min(100, int(m.group(1))))},
            lambda ctl, m: ctl.set_volume(int(m.group(1))),
        ),
    ]


class JarvisHub:
    def __init__(self) -> None:
        self.controller = LocalController()
        self.rules = build_silent_rules()

    def handle(
        self,
        text: str,
        source: str = "phone",
        trigger: str = "phone",
        target_button: str = "",
    ) -> dict[str, Any]:
        cleaned = (text or "").strip().rstrip("。！？.!?")
        button = (target_button or "").strip()
        source = source if source in SOURCES else "phone"
        trigger = trigger if trigger in TRIGGERS else "phone"

        if not cleaned:
            return {"ok": True, "needs_confirm": False, "silent": True, "haptic_ms": 0, "reply": "", "actions": []}

        # 1. L3 dangerous button interception: stop before the tap, ask for explicit confirmation.
        if button:
            auto_run, silent = decide_policy("tap_ui", button)
            if not auto_run:
                return {
                    "ok": True,
                    "needs_confirm": True,
                    "silent": False,
                    "haptic_ms": 60,
                    "reply": f"即将点击「{button}」，确认执行吗？",
                    "actions": [{"action": "confirm_tap", "target": button}],
                }
            return {
                "ok": True,
                "needs_confirm": False,
                "silent": silent,
                "haptic_ms": 30,
                "reply": "",
                "actions": [{"action": "tap_ui", "target": button}],
            }

        # 2. L1 whole-sentence silent direct actions.
        for rule in self.rules:
            match = rule.pattern.match(cleaned)
            if not match:
                continue
            payload = rule.build_payload(match)
            ok = True if source == "phone" else rule.run_local(self.controller, match)
            if ok:
                return {
                    "ok": True,
                    "needs_confirm": False,
                    "silent": True,
                    "haptic_ms": 30,
                    "reply": "",
                    "actions": [payload],
                }
            return {
                "ok": False,
                "needs_confirm": False,
                "silent": False,
                "haptic_ms": 60,
                "reply": "刚才没执行成功，请检查对应应用状态。",
                "actions": [],
            }

        # 3. Information queries that must be spoken. Only a whole-sentence time question matches.
        if TIME_QUERY.match(cleaned):
            now_str = datetime.now().strftime("%H:%M")
            return {
                "ok": True,
                "needs_confirm": False,
                "silent": False,
                "haptic_ms": 15,
                "reply": f"现在是 {now_str}。",
                "actions": [],
            }

        # 4. Everything else goes to the local agent / planner.
        return {
            "ok": True,
            "needs_confirm": False,
            "silent": False,
            "haptic_ms": 15,
            "reply": f"已收到复合指令：{cleaned}",
            "actions": [{"action": "delegate_agent", "query": cleaned}],
        }


def make_handler(hub: JarvisHub) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        server_version = "JarvisHub/1.0"

        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_POST(self) -> None:  # noqa: N802 (stdlib naming)
            if self.path.split("?", 1)[0] != "/command":
                self._send_json(404, {"error": "not found"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0") or 0)
                raw = self.rfile.read(length).decode("utf-8") if length else "{}"
                body = json.loads(raw)
                if not isinstance(body, dict):
                    raise ValueError("body must be a JSON object")
            except Exception as exc:
                self._send_json(400, {"error": f"bad request: {exc}"})
                return
            result = hub.handle(
                text=str(body.get("text", "")),
                source=str(body.get("source") or "phone"),
                trigger=str(body.get("trigger") or "phone"),
                target_button=str(body.get("target_button") or ""),
            )
            self._send_json(200, result)

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

    return Handler


def make_server(host: str = "0.0.0.0", port: int = 8765, hub: JarvisHub | None = None) -> ThreadingHTTPServer:
    return ThreadingHTTPServer((host, port), make_handler(hub or JarvisHub()))


def main() -> None:
    host = os.environ.get("JARVIS_HOST", "0.0.0.0")
    port = int(os.environ.get("JARVIS_PORT", "8765"))
    server = make_server(host, port)
    print(f"Jarvis Hub listening on http://{host}:{port}/command", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
