#!/usr/bin/env python3
"""Jarvis local tool hub.

One process that connects a local or cloud LLM to real tools on the computer:

  * a graded command executor (AUTO / LOGGED / CONFIRM) with no shell, a locked
    working directory, timeouts, a circuit breaker, a step limit and a JSONL
    audit log;
  * Spotify search by URI (``spotify:search:...``) with Chinese homophone alias
    correction and optional automatic Enter;
  * cross-platform media controls (play/pause, previous, next, volume, mute);
  * a tool-calling loop for Ollama's native ``/api/chat`` and any
    OpenAI-compatible ``/chat/completions`` endpoint, with a confirmation
    callback that a voice front end can answer out loud.

Only the Python standard library is used. Run ``python3 jarvis_hub.py --help``.
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import platform
import shlex
import shutil
import subprocess
import sys
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from enum import Enum
from pathlib import Path
from typing import Any, Callable, Iterable, Sequence

# ---------------------------------------------------------------------------
# Errors
# ---------------------------------------------------------------------------


class HubError(Exception):
    """A problem that should be explained to the user (or to the model), not crash the loop."""


class StepLimitExceeded(HubError):
    pass


class CircuitOpen(HubError):
    pass


class CommandNotAllowed(HubError):
    pass


class OutOfSandbox(HubError):
    pass


# ---------------------------------------------------------------------------
# Policy and audit log
# ---------------------------------------------------------------------------


class Policy(str, Enum):
    AUTO = "auto"      # run at once; the call is still written to the audit log
    LOGGED = "logged"  # run and record stdout/stderr in the audit log
    CONFIRM = "confirm"  # ask the confirmation callback first

    @classmethod
    def parse(cls, value: "Policy | str | None", default: "Policy" = None) -> "Policy":
        if isinstance(value, cls):
            return value
        if value is None:
            return default or cls.LOGGED
        try:
            return cls(str(value).strip().lower())
        except ValueError as exc:
            raise HubError(f"Unknown policy {value!r}. Use auto, logged or confirm.") from exc


class AuditLog:
    """Thread-safe JSONL append-only log. Every executed or refused action is written here."""

    def __init__(self, path: "str | os.PathLike[str] | None"):
        self.path = Path(path).expanduser().resolve() if path else None
        self._lock = threading.Lock()
        if self.path:
            self.path.parent.mkdir(parents=True, exist_ok=True)

    def write(self, event: str, **fields: Any) -> dict[str, Any]:
        entry = {"ts": datetime.now(timezone.utc).isoformat(timespec="milliseconds"), "event": event, **fields}
        if self.path:
            line = json.dumps(entry, ensure_ascii=False, default=str)
            with self._lock:
                with self.path.open("a", encoding="utf-8") as fh:
                    fh.write(line + "\n")
        return entry


# ---------------------------------------------------------------------------
# Graded command executor
# ---------------------------------------------------------------------------


# Commands that can destroy data, change the system or stop the machine. They always need confirmation, even when
# the model asks for AUTO.
DANGEROUS_COMMANDS = {
    "sudo", "su", "doas", "shutdown", "reboot", "poweroff", "halt", "init", "systemctl",
    "mkfs", "fdisk", "parted", "diskpart", "format", "dd", "reg", "bcdedit", "schtasks",
    "killall", "pkill", "taskkill", "rm", "rmdir", "del", "erase", "rd", "chmod", "chown", "icacls",
}
FORBIDDEN_COMMANDS = {"sudo", "su", "doas", "shutdown", "reboot", "poweroff", "halt", "mkfs", "diskpart", "format"}
DANGEROUS_PATTERNS = (
    "rm -rf", "rm -fr", "rm -r /", "del /f", "del /s", "del /q", "rmdir /s", "format c:",
    "dd if=", ":(){", "shutdown", "reboot", "reg delete", "reg add", "takeown", "cipher /w",
)


@dataclass
class CommandResult:
    argv: list[str]
    cwd: str
    policy: str
    ok: bool
    exit_code: int | None = None
    stdout: str = ""
    stderr: str = ""
    timed_out: bool = False
    approved: bool = True
    duration_ms: int = 0
    error: str | None = None

    def as_dict(self) -> dict[str, Any]:
        return {
            "ok": self.ok,
            "exit_code": self.exit_code,
            "stdout": self.stdout,
            "stderr": self.stderr,
            "timed_out": self.timed_out,
            "approved": self.approved,
            "cwd": self.cwd,
            "duration_ms": self.duration_ms,
            "error": self.error,
        }


class CommandExecutor:
    """Runs commands without a shell, inside one root directory, with step and failure limits.

    * No ``shell=True`` anywhere. A string command is split with ``shlex``.
    * ``cwd`` must resolve inside ``root`` (the locked working directory).
    * Every call has a timeout and counts as one step; the step counter is reset per task.
    * After ``failure_threshold`` consecutive failures the circuit opens for ``cooldown_seconds``.
    * Every attempt (including refused and unconfirmed ones) goes to the JSONL audit log.
    """

    def __init__(
        self,
        root: "str | os.PathLike[str]",
        audit: AuditLog | None = None,
        max_steps: int = 30,
        failure_threshold: int = 3,
        cooldown_seconds: float = 60.0,
        default_timeout: float = 30.0,
        max_output_chars: int = 8000,
        allowed_commands: Iterable[str] | None = None,
    ):
        self.root = Path(root).expanduser().resolve()
        self.audit = audit or AuditLog(None)
        self.max_steps = max_steps
        self.failure_threshold = max(1, failure_threshold)
        self.cooldown_seconds = cooldown_seconds
        self.default_timeout = default_timeout
        self.max_output_chars = max_output_chars
        self.allowed_commands = {c.lower() for c in allowed_commands} if allowed_commands else None
        self._steps = 0
        self._failures = 0
        self._open_until = 0.0
        self._lock = threading.Lock()

    # -- task / circuit state -------------------------------------------------
    def begin_task(self) -> None:
        """Reset the per-task step counter (called once per user request)."""
        with self._lock:
            self._steps = 0

    @property
    def steps_used(self) -> int:
        return self._steps

    @property
    def circuit_open(self) -> bool:
        return time.monotonic() < self._open_until

    def reset_circuit(self) -> None:
        with self._lock:
            self._failures = 0
            self._open_until = 0.0

    # -- helpers --------------------------------------------------------------
    def _within_root(self, cwd: "str | os.PathLike[str] | None") -> Path:
        target = (self.root if cwd in (None, "") else Path(cwd))
        if not target.is_absolute():
            target = self.root / target
        resolved = target.expanduser().resolve()
        try:
            resolved.relative_to(self.root)
        except ValueError as exc:
            raise OutOfSandbox(f"Working directory {resolved} is outside the allowed root {self.root}.") from exc
        if not resolved.is_dir():
            raise HubError(f"Working directory does not exist: {resolved}")
        return resolved

    @staticmethod
    def _split(argv: "str | Sequence[str]") -> list[str]:
        if isinstance(argv, str):
            parts = shlex.split(argv, posix=(os.name != "nt"))
        else:
            parts = [str(a) for a in argv]
        if not parts:
            raise HubError("No command given.")
        return parts

    @staticmethod
    def _display(argv: Sequence[str]) -> str:
        return " ".join(argv)

    def _needs_confirm(self, argv: Sequence[str]) -> bool:
        exe = Path(argv[0]).name.lower()
        if exe.endswith(".exe"):
            exe = exe[:-4]
        joined = self._display(argv).lower()
        if exe in DANGEROUS_COMMANDS:
            return True
        return any(p in joined for p in DANGEROUS_PATTERNS)

    def _check_allowed(self, argv: Sequence[str]) -> None:
        exe = Path(argv[0]).name.lower()
        if exe.endswith(".exe"):
            exe = exe[:-4]
        if exe in FORBIDDEN_COMMANDS:
            raise CommandNotAllowed(f"Command {exe!r} is never allowed through this hub.")
        if self.allowed_commands is not None and exe not in self.allowed_commands:
            raise CommandNotAllowed(f"Command {exe!r} is not in the allow list.")

    # -- main entry -----------------------------------------------------------
    def run(
        self,
        argv: "str | Sequence[str]",
        policy: "Policy | str | None" = Policy.LOGGED,
        cwd: "str | os.PathLike[str] | None" = None,
        timeout: float | None = None,
        confirm: Callable[[str], bool] | None = None,
        stdin_text: str | None = None,
        reason: str = "",
    ) -> CommandResult:
        parts = self._split(argv)
        display = self._display(parts)
        workdir = self._within_root(cwd)
        effective = Policy.parse(policy, Policy.LOGGED)
        self._check_allowed(parts)
        if self._needs_confirm(parts):
            effective = Policy.CONFIRM

        with self._lock:
            if self._steps >= self.max_steps:
                self.audit.write("command", policy=effective.value, argv=parts, cwd=str(workdir), ok=False,
                                 error="step limit reached", reason=reason)
                raise StepLimitExceeded(f"Step limit of {self.max_steps} commands reached for this task.")
            now = time.monotonic()
            if now < self._open_until:
                left = int(self._open_until - now) + 1
                self.audit.write("command", policy=effective.value, argv=parts, cwd=str(workdir), ok=False,
                                 error="circuit open", reason=reason)
                raise CircuitOpen(
                    f"Command circuit is open after {self.failure_threshold} failures in a row. Try again in {left} s."
                )
            self._steps += 1

        approved = True
        if effective is Policy.CONFIRM:
            question = f"Run this command in {workdir}?\n  {display}"
            if reason:
                question += f"\nReason: {reason}"
            approved = bool(confirm and confirm(question))
            self.audit.write("confirm", policy=effective.value, argv=parts, cwd=str(workdir), approved=approved,
                             reason=reason)
            if not approved:
                self.audit.write("command", policy=effective.value, argv=parts, cwd=str(workdir), ok=False,
                                 approved=False, error="not confirmed", reason=reason)
                return CommandResult(argv=parts, cwd=str(workdir), policy=effective.value, ok=False,
                                     approved=False, error="The user did not confirm this command.")

        limit = float(timeout if timeout is not None else self.default_timeout)
        limit = max(0.1, min(limit, 600.0))
        started = time.monotonic()
        result = CommandResult(argv=parts, cwd=str(workdir), policy=effective.value, ok=False)
        try:
            proc = subprocess.run(
                parts,
                cwd=str(workdir),
                input=stdin_text,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=limit,
                shell=False,
                check=False,
            )
            result.exit_code = proc.returncode
            result.stdout = self._clip(proc.stdout)
            result.stderr = self._clip(proc.stderr)
            result.timed_out = False
            result.ok = proc.returncode == 0
            if not result.ok:
                result.error = f"exit code {proc.returncode}"
        except FileNotFoundError as exc:
            result.error = f"command not found: {parts[0]}"
            result.stderr = str(exc)
        except subprocess.TimeoutExpired as exc:
            result.timed_out = True
            result.error = f"timed out after {limit:g} s"
            result.stdout = self._clip(_as_text(exc.stdout))
            result.stderr = self._clip(_as_text(exc.stderr))
        except Exception as exc:  # permission denied, bad executable, ...
            result.error = f"{type(exc).__name__}: {exc}"
        result.duration_ms = int((time.monotonic() - started) * 1000)

        with self._lock:
            if result.ok:
                self._failures = 0
                self._open_until = 0.0
            else:
                self._failures += 1
                if self._failures >= self.failure_threshold:
                    self._open_until = time.monotonic() + self.cooldown_seconds

        self.audit.write(
            "command",
            policy=effective.value,
            argv=parts,
            cwd=str(workdir),
            ok=result.ok,
            approved=True,
            exit_code=result.exit_code,
            timed_out=result.timed_out,
            duration_ms=result.duration_ms,
            error=result.error,
            reason=reason,
            stdout=result.stdout if effective is not Policy.AUTO else "",
            stderr=result.stderr if effective is not Policy.AUTO else "",
        )
        return result

    def _clip(self, text: str) -> str:
        if len(text) <= self.max_output_chars:
            return text
        return text[: self.max_output_chars] + f"\n... [truncated, {len(text)} characters total]"


def _as_text(value: Any) -> str:
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", errors="replace")
    return str(value)


# ---------------------------------------------------------------------------
# Spotify search with Chinese homophone correction
# ---------------------------------------------------------------------------


# Speech recognition often writes a Chinese name or song with the wrong character for the same sound.
# Each key is what was heard; the value is the canonical text to search for.
SPOTIFY_ALIASES: dict[str, str] = {
    "周杰轮": "周杰伦", "周杰偷": "周杰伦", "周结论": "周杰伦",
    "七里乡": "七里香", "起里香": "七里香", "七里湘": "七里香",
    "青花词": "青花瓷", "清花瓷": "青花瓷", "青花磁": "青花瓷",
    "告白气求": "告白气球", "告白汽球": "告白气球",
    "孤勇折": "孤勇者", "孤永者": "孤勇者",
    "邓紫其": "邓紫棋", "邓子棋": "邓紫棋",
    "陈奕讯": "陈奕迅", "陈亦迅": "陈奕迅",
    "林俊节": "林俊杰", "林俊截": "林俊杰",
    "稻香": "稻香", "半岛铁盒": "半岛铁盒", "夜曲": "夜曲",
    "以父之名": "以父之名", "听妈妈的话": "听妈妈的话",
    "演员": "演员", "薛之谦": "薛之谦", "薛之千": "薛之谦",
    "光年之外": "光年之外", "邓紫棋光年之外": "光年之外 邓紫棋",
}


def normalize_spotify_query(text: str) -> str:
    """Fix Chinese homophone aliases, full-width characters and extra spaces in a Spotify search."""
    if not text or not text.strip():
        raise HubError("No song or artist was given for Spotify.")
    # NFKC turns full-width Latin letters, digits and punctuation into their ASCII forms.
    q = unicodedata.normalize("NFKC", text).strip()
    for wrong, right in SPOTIFY_ALIASES.items():
        if wrong in q and wrong != right:
            q = q.replace(wrong, right)
    q = " ".join(q.split())
    if not q:
        raise HubError("No song or artist was given for Spotify.")
    return q


def spotify_search_uri(query: str) -> str:
    return "spotify:search:" + urllib.parse.quote(query, safe="")


def open_uri(uri: str) -> tuple[bool, str]:
    """Open a URI with the system handler, without a shell."""
    system = platform.system()
    try:
        if system == "Windows":
            os.startfile(uri)  # type: ignore[attr-defined]
            return True, "Opened with the Windows default handler."
        if system == "Darwin":
            exe = shutil.which("open")
            if not exe:
                return False, "The 'open' command was not found."
            proc = subprocess.run([exe, uri], capture_output=True, text=True, timeout=15, shell=False, check=False)
            return (proc.returncode == 0), (proc.stderr.strip() or proc.stdout.strip() or "Opened.")
        exe = shutil.which("xdg-open")
        if not exe:
            return False, "xdg-open was not found. Open the Spotify URI manually: " + uri
        proc = subprocess.run([exe, uri], capture_output=True, text=True, timeout=15, shell=False, check=False)
        return (proc.returncode == 0), (proc.stderr.strip() or proc.stdout.strip() or "Opened.")
    except Exception as exc:
        return False, f"Could not open {uri}: {type(exc).__name__}: {exc}"


def press_enter() -> tuple[bool, str]:
    """Press the Enter key on the focused window. Needs accessibility permission on macOS and xdotool on Linux."""
    system = platform.system()
    try:
        if system == "Windows":
            user32 = ctypes.windll.user32  # type: ignore[attr-defined]
            user32.keybd_event(0x0D, 0, 0, 0)
            user32.keybd_event(0x0D, 0, 2, 0)
            return True, "Pressed Enter."
        if system == "Darwin":
            exe = shutil.which("osascript")
            if not exe:
                return False, "osascript was not found."
            proc = subprocess.run([exe, "-e", 'tell application "System Events" to key code 36'],
                                  capture_output=True, text=True, timeout=10, shell=False, check=False)
            if proc.returncode != 0:
                return False, "Could not press Enter (grant Accessibility permission to the terminal): " + proc.stderr.strip()
            return True, "Pressed Enter."
        for tool in ("xdotool", "ydotool"):
            exe = shutil.which(tool)
            if not exe:
                continue
            args = [exe, "key", "Return"] if tool == "xdotool" else [exe, "key", "28:1", "28:0"]
            proc = subprocess.run(args, capture_output=True, text=True, timeout=10, shell=False, check=False)
            if proc.returncode == 0:
                return True, "Pressed Enter."
            return False, f"{tool} failed: {proc.stderr.strip()}"
        return False, "xdotool is not installed, so Enter cannot be pressed automatically."
    except Exception as exc:
        return False, f"Could not press Enter: {type(exc).__name__}: {exc}"


# ---------------------------------------------------------------------------
# Cross-platform media controls
# ---------------------------------------------------------------------------


class MediaController:
    """Play/pause, previous, next, volume up/down and mute on Windows, macOS and Linux."""

    ACTIONS = ("play_pause", "next", "previous", "volume_up", "volume_down", "mute")

    # Windows virtual-key codes
    _WIN_VK = {
        "play_pause": 0xB3, "next": 0xB0, "previous": 0xB1,
        "volume_up": 0xAF, "volume_down": 0xAE, "mute": 0xAD,
    }

    def __init__(self, executor: CommandExecutor | None = None):
        self.executor = executor
        self.system = platform.system()

    def _run(self, argv: list[str]) -> tuple[bool, str]:
        if not shutil.which(argv[0]):
            return False, f"{argv[0]} is not installed."
        if self.executor is not None:
            try:
                res = self.executor.run(argv, policy=Policy.LOGGED, timeout=10, reason="media control")
            except HubError as exc:
                return False, str(exc)
            return res.ok, (res.stderr.strip() or res.stdout.strip() or f"{argv[0]} {' '.join(argv[1:])}")
        try:
            proc = subprocess.run(argv, capture_output=True, text=True, timeout=10, shell=False, check=False)
            return proc.returncode == 0, (proc.stderr.strip() or proc.stdout.strip() or "Done.")
        except Exception as exc:
            return False, f"{type(exc).__name__}: {exc}"

    # -- Windows --------------------------------------------------------------
    def _windows(self, action: str) -> tuple[bool, str]:
        vk = self._WIN_VK[action]
        try:
            user32 = ctypes.windll.user32  # type: ignore[attr-defined]
            user32.keybd_event(vk, 0, 0, 0)
            user32.keybd_event(vk, 0, 2, 0)
            return True, f"Windows media key sent: {action}."
        except Exception as exc:
            return False, f"Windows media key failed: {type(exc).__name__}: {exc}"

    # -- macOS ----------------------------------------------------------------
    def _macos(self, action: str) -> tuple[bool, str]:
        if action in ("play_pause", "next", "previous"):
            code = {"play_pause": 16, "next": 17, "previous": 18}[action]
            return self._run(["osascript", "-e", f'tell application "System Events" to key code {code}'])
        if action == "volume_up":
            return self._run(["osascript", "-e", "set volume output volume ((output volume of (get volume settings)) + 6)"])
        if action == "volume_down":
            return self._run(["osascript", "-e", "set volume output volume ((output volume of (get volume settings)) - 6)"])
        script = 'set cur to output muted of (get volume settings)\nset volume output muted (not cur)'
        return self._run(["osascript", "-e", script])

    # -- Linux ----------------------------------------------------------------
    def _linux(self, action: str) -> tuple[bool, str]:
        if action in ("play_pause", "next", "previous"):
            if shutil.which("playerctl"):
                cmd = {"play_pause": "play-pause", "next": "next", "previous": "previous"}[action]
                return self._run(["playerctl", cmd])
            if shutil.which("xdotool"):
                key = {"play_pause": "XF86AudioPlay", "next": "XF86AudioNext", "previous": "XF86AudioPrev"}[action]
                return self._run(["xdotool", "key", key])
            return False, "Install playerctl (MPRIS) or xdotool to control media on Linux."
        if shutil.which("wpctl"):
            sink = "@DEFAULT_AUDIO_SINK@"
            if action == "volume_up":
                return self._run(["wpctl", "set-volume", sink, "5%+"])
            if action == "volume_down":
                return self._run(["wpctl", "set-volume", sink, "5%-"])
            return self._run(["wpctl", "set-mute", sink, "toggle"])
        if shutil.which("pactl"):
            if action == "volume_up":
                return self._run(["pactl", "set-sink-volume", "@DEFAULT_SINK@", "+5%"])
            if action == "volume_down":
                return self._run(["pactl", "set-sink-volume", "@DEFAULT_SINK@", "-5%"])
            return self._run(["pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle"])
        if shutil.which("amixer"):
            if action == "volume_up":
                return self._run(["amixer", "-D", "pulse", "sset", "Master", "5%+"])
            if action == "volume_down":
                return self._run(["amixer", "-D", "pulse", "sset", "Master", "5%-"])
            return self._run(["amixer", "-D", "pulse", "sset", "Master", "toggle"])
        return False, "Install wpctl (PipeWire), pactl (PulseAudio) or amixer (ALSA) to change the volume on Linux."

    def control(self, action: str) -> tuple[bool, str]:
        action = (action or "").strip().lower().replace("-", "_")
        aliases = {"play": "play_pause", "pause": "play_pause", "toggle": "play_pause",
                   "prev": "previous", "back": "previous", "mute_toggle": "mute",
                   "vol_up": "volume_up", "vol_down": "volume_down"}
        action = aliases.get(action, action)
        if action not in self.ACTIONS:
            return False, f"Unknown media action {action!r}. Use one of: {', '.join(self.ACTIONS)}."
        if self.system == "Windows":
            return self._windows(action)
        if self.system == "Darwin":
            return self._macos(action)
        if self.system == "Linux":
            return self._linux(action)
        return False, f"Media control is not implemented on {self.system}."


# ---------------------------------------------------------------------------
# LLM clients (Ollama native /api/chat and OpenAI-compatible /chat/completions)
# ---------------------------------------------------------------------------


@dataclass
class ToolCall:
    id: str
    name: str
    arguments: dict[str, Any] = field(default_factory=dict)
    raw_arguments: str = ""


@dataclass
class LlmReply:
    content: str
    tool_calls: list[ToolCall] = field(default_factory=list)


def _tool_schema() -> list[dict[str, Any]]:
    def fn(name: str, description: str, properties: dict[str, Any], required: list[str]) -> dict[str, Any]:
        return {"type": "function", "function": {"name": name, "description": description,
                                                 "parameters": {"type": "object", "properties": properties,
                                                                "required": required}}}

    return [
        fn("run_command", "Run a command on this computer without a shell. The working directory is locked to the "
           "hub root. Dangerous commands always need the user's confirmation.",
           {"command": {"type": "string", "description": "Command and arguments, for example 'ls -la'."},
            "policy": {"type": "string", "enum": ["auto", "logged", "confirm"],
                       "description": "auto runs at once; logged also records the output; confirm asks the user first."},
            "cwd": {"type": "string", "description": "Working directory inside the hub root (optional)."},
            "timeout_seconds": {"type": "number", "description": "Timeout in seconds (max 600)."},
            "reason": {"type": "string", "description": "Why the command is needed, shown in the confirmation."}},
           ["command"]),
        fn("spotify_play", "Open a Spotify search for a song or artist (spotify:search: URI). Chinese names are "
           "corrected for common speech-recognition homophones. Optionally press Enter afterwards.",
           {"query": {"type": "string", "description": "Song or artist to search for."},
            "auto_enter": {"type": "boolean", "description": "Press Enter after the search page opens."},
            "delay_seconds": {"type": "number", "description": "Seconds to wait before pressing Enter (default 1.5)."}},
           ["query"]),
        fn("media_control", "Control the computer's music and volume locally: play/pause, next, previous, volume_up, "
           "volume_down, mute.",
           {"action": {"type": "string", "enum": list(MediaController.ACTIONS)}}, ["action"]),
    ]


class BaseLlmClient:
    def chat(self, messages: list[dict[str, Any]], tools: list[dict[str, Any]], timeout: float = 120.0) -> LlmReply:
        raise NotImplementedError

    @staticmethod
    def _http_json(url: str, body: dict[str, Any], headers: dict[str, str], timeout: float) -> dict[str, Any]:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json", **headers}, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            detail = ""
            try:
                detail = exc.read().decode("utf-8", errors="replace")[:1000]
            except Exception:
                pass
            raise HubError(f"LLM server returned HTTP {exc.code}: {detail or exc.reason}") from exc
        except urllib.error.URLError as exc:
            raise HubError(f"Could not reach the LLM server at {url}: {exc.reason}") from exc
        except TimeoutError as exc:
            raise HubError(f"The LLM server at {url} did not answer within {timeout:g} s.") from exc
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise HubError(f"The LLM server returned invalid JSON: {raw[:300]}") from exc
        if not isinstance(parsed, dict):
            raise HubError("The LLM server returned an unexpected response.")
        return parsed


class OllamaClient(BaseLlmClient):
    """Native Ollama /api/chat with tool calling."""

    def __init__(self, model: str = "qwen3:8b", base_url: str | None = None, timeout: float = 180.0):
        self.model = model
        self.base_url = (base_url or os.environ.get("OLLAMA_HOST") or "http://localhost:11434").rstrip("/")
        if not self.base_url.startswith(("http://", "https://")):
            self.base_url = "http://" + self.base_url
        self.timeout = timeout

    @staticmethod
    def _messages(messages: list[dict[str, Any]]) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        for m in messages:
            role = m.get("role")
            if role == "assistant" and m.get("tool_calls"):
                calls = []
                for tc in m["tool_calls"]:
                    fn = tc.get("function", {})
                    args = fn.get("arguments", {})
                    if isinstance(args, str):
                        try:
                            args = json.loads(args) if args else {}
                        except json.JSONDecodeError:
                            args = {}
                    calls.append({"function": {"name": fn.get("name", ""), "arguments": args or {}}})
                msg: dict[str, Any] = {"role": "assistant", "content": m.get("content") or "", "tool_calls": calls}
                out.append(msg)
            elif role == "tool":
                out.append({"role": "tool", "tool_name": m.get("name") or m.get("tool_call_id") or "",
                            "content": m.get("content", "")})
            else:
                out.append({"role": role, "content": m.get("content", "")})
        return out

    def chat(self, messages: list[dict[str, Any]], tools: list[dict[str, Any]], timeout: float = 120.0) -> LlmReply:
        body = {"model": self.model, "messages": self._messages(messages), "tools": tools, "stream": False,
                "options": {"temperature": 0.2}}
        data = self._http_json(f"{self.base_url}/api/chat", body, {}, timeout or self.timeout)
        message = data.get("message") or {}
        calls: list[ToolCall] = []
        for raw in message.get("tool_calls") or []:
            fn = raw.get("function") or {}
            name = fn.get("name") or ""
            args = fn.get("arguments", {})
            if isinstance(args, str):
                try:
                    args = json.loads(args) if args else {}
                except json.JSONDecodeError:
                    args = {"_raw": args}
            if not isinstance(args, dict):
                args = {"value": args}
            calls.append(ToolCall(id=raw.get("id") or f"call_{uuid.uuid4().hex[:8]}", name=name,
                                  arguments=args, raw_arguments=json.dumps(args, ensure_ascii=False)))
        return LlmReply(content=(message.get("content") or "").strip(), tool_calls=calls)


class OpenAICompatClient(BaseLlmClient):
    """Any OpenAI-compatible /chat/completions endpoint (OpenAI, LM Studio, vLLM, Groq, ...)."""

    def __init__(self, model: str = "gpt-4o-mini", base_url: str = "https://api.openai.com/v1",
                 api_key: str | None = None, timeout: float = 120.0):
        self.model = model
        base = base_url.rstrip("/")
        if not base.endswith("/v1") and "/v1" not in base and "openai" in base:
            base += "/v1"
        self.base_url = base
        self.api_key = api_key if api_key is not None else os.environ.get("OPENAI_API_KEY", "")
        self.timeout = timeout

    def chat(self, messages: list[dict[str, Any]], tools: list[dict[str, Any]], timeout: float = 120.0) -> LlmReply:
        if not self.api_key:
            raise HubError("No API key set. Set OPENAI_API_KEY or pass --api-key.")
        body = {"model": self.model, "messages": messages, "tools": tools, "tool_choice": "auto"}
        headers = {"Authorization": f"Bearer {self.api_key}"}
        data = self._http_json(f"{self.base_url}/chat/completions", body, headers, timeout or self.timeout)
        choices = data.get("choices") or []
        if not choices:
            raise HubError("The LLM server returned no choices.")
        message = choices[0].get("message") or {}
        content = message.get("content") or ""
        if isinstance(content, list):
            content = "".join(part.get("text", "") if isinstance(part, dict) else str(part) for part in content)
        calls: list[ToolCall] = []
        for raw in message.get("tool_calls") or []:
            fn = raw.get("function") or {}
            name = fn.get("name") or ""
            raw_args = fn.get("arguments", "")
            args: Any = raw_args
            if isinstance(raw_args, str):
                try:
                    args = json.loads(raw_args) if raw_args.strip() else {}
                except json.JSONDecodeError:
                    args = {"_raw": raw_args}
            if not isinstance(args, dict):
                args = {"value": args}
            calls.append(ToolCall(id=raw.get("id") or f"call_{uuid.uuid4().hex[:8]}", name=name,
                                  arguments=args, raw_arguments=str(raw_args)))
        return LlmReply(content=str(content).strip(), tool_calls=calls)


# ---------------------------------------------------------------------------
# Tool-calling hub
# ---------------------------------------------------------------------------


DEFAULT_SYSTEM_PROMPT = (
    "You are Jarvis, a local computer assistant. Use the tools to act on the computer; do not claim an action was "
    "done when no tool ran. run_command starts no shell: give a program and its arguments. Prefer policy 'logged' "
    "for ordinary commands and 'confirm' for anything that changes many files or system settings. For music, use "
    "spotify_play, and for playback keys and volume use media_control. Reply in the user's language, briefly."
)


class JarvisHub:
    """Connects an LLM client to the command executor, Spotify helper and media controller.

    ``confirm_callback(question) -> bool`` is the spoken second confirmation: a voice front end speaks ``question``,
    listens for yes/no and returns the answer. Without a callback every CONFIRM action is refused.
    """

    MAX_TOOL_ROUNDS = 12

    def __init__(
        self,
        client: BaseLlmClient,
        executor: CommandExecutor,
        media: MediaController | None = None,
        confirm_callback: Callable[[str], bool] | None = None,
        on_speak: Callable[[str], None] | None = None,
        system_prompt: str = DEFAULT_SYSTEM_PROMPT,
    ):
        self.client = client
        self.executor = executor
        self.media = media or MediaController(executor)
        self.confirm_callback = confirm_callback
        self.on_speak = on_speak
        self.system_prompt = system_prompt

    # -- tool executors -------------------------------------------------------
    def _run_command(self, args: dict[str, Any]) -> dict[str, Any]:
        command = args.get("command")
        if not command:
            return {"ok": False, "error": "Missing 'command'."}
        try:
            result = self.executor.run(
                command,
                policy=Policy.parse(args.get("policy"), Policy.LOGGED),
                cwd=args.get("cwd"),
                timeout=args.get("timeout_seconds"),
                confirm=self.confirm_callback,
                reason=str(args.get("reason") or ""),
            )
            return result.as_dict()
        except HubError as exc:
            return {"ok": False, "error": str(exc)}

    def _spotify_play(self, args: dict[str, Any]) -> dict[str, Any]:
        try:
            raw = str(args.get("query") or "")
            query = normalize_spotify_query(raw)
            uri = spotify_search_uri(query)
            auto_enter = bool(args.get("auto_enter", False))
            delay = float(args.get("delay_seconds", 1.5) or 1.5)
            delay = max(0.0, min(delay, 10.0))
            ok, message = open_uri(uri)
            entry: dict[str, Any] = {"ok": ok, "query": query, "uri": uri, "message": message,
                                     "corrected": query != unicodedata.normalize("NFKC", raw).strip()}
            if ok and auto_enter:
                time.sleep(delay)
                pressed, press_message = press_enter()
                entry["auto_enter"] = pressed
                entry["auto_enter_message"] = press_message
            elif not auto_enter:
                entry["auto_enter"] = False
            else:
                entry["auto_enter"] = False
            self.executor.audit.write("tool", tool="spotify_play", args={"query": raw, "auto_enter": auto_enter},
                                      query=query, uri=uri, ok=ok, message=message)
            return entry
        except HubError as exc:
            return {"ok": False, "error": str(exc)}
        except Exception as exc:
            return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}

    def _media_control(self, args: dict[str, Any]) -> dict[str, Any]:
        action = str(args.get("action") or "")
        ok, message = self.media.control(action)
        self.executor.audit.write("tool", tool="media_control", args={"action": action}, ok=ok, message=message)
        return {"ok": ok, "action": action, "message": message}

    def dispatch(self, call: ToolCall) -> dict[str, Any]:
        if call.name == "run_command":
            return self._run_command(call.arguments)
        if call.name == "spotify_play":
            return self._spotify_play(call.arguments)
        if call.name == "media_control":
            return self._media_control(call.arguments)
        return {"ok": False, "error": f"Unknown tool: {call.name}"}

    # -- per-task step reset --------------------------------------------------
    def _begin_task(self) -> None:
        self.executor.begin_task()

    # -- main loop ------------------------------------------------------------
    def handle(self, user_text: str, history: list[dict[str, Any]] | None = None) -> str:
        """Run one user request to completion. Returns the assistant's final text."""
        self._begin_task()
        messages: list[dict[str, Any]] = [{"role": "system", "content": self.system_prompt}]
        if history:
            messages.extend(history)
        messages.append({"role": "user", "content": user_text})
        tools = _tool_schema()

        for _round in range(self.MAX_TOOL_ROUNDS):
            reply = self.client.chat(messages, tools)
            if not reply.tool_calls:
                answer = reply.content or "I have no answer for that."
                if self.on_speak:
                    self.on_speak(answer)
                return answer
            messages.append({
                "role": "assistant",
                "content": reply.content,
                "tool_calls": [
                    {"id": tc.id, "type": "function",
                     "function": {"name": tc.name, "arguments": json.dumps(tc.arguments, ensure_ascii=False)}}
                    for tc in reply.tool_calls
                ],
            })
            for call in reply.tool_calls:
                outcome = self.dispatch(call)
                messages.append({
                    "role": "tool",
                    "tool_call_id": call.id,
                    "name": call.name,
                    "content": json.dumps(outcome, ensure_ascii=False),
                })
        answer = "I stopped because the task needed too many tool steps."
        if self.on_speak:
            self.on_speak(answer)
        return answer


# ---------------------------------------------------------------------------
# Command line interface
# ---------------------------------------------------------------------------


def _default_confirm(question: str) -> bool:
    if not sys.stdin.isatty():
        print(f"[confirm] refused (no interactive terminal): {question}", file=sys.stderr)
        return False
    print(f"\n{question}")
    try:
        return input("Allow? [y/N] ").strip().lower() in ("y", "yes", "是", "好")
    except (EOFError, KeyboardInterrupt):
        return False


def build_hub(
    root: str | os.PathLike[str] = ".",
    log: "str | os.PathLike[str] | None" = "jarvis_hub_audit.jsonl",
    max_steps: int = 30,
    failure_threshold: int = 3,
    cooldown_seconds: float = 60.0,
    model: str = "qwen3:8b",
    provider: str = "ollama",
    base_url: str | None = None,
    api_key: str | None = None,
    confirm_callback: Callable[[str], bool] | None = None,
    on_speak: Callable[[str], None] | None = None,
) -> JarvisHub:
    audit = AuditLog(log)
    executor = CommandExecutor(root=root, audit=audit, max_steps=max_steps,
                               failure_threshold=failure_threshold, cooldown_seconds=cooldown_seconds)
    if provider == "openai":
        client: BaseLlmClient = OpenAICompatClient(model=model, base_url=base_url or "https://api.openai.com/v1",
                                                   api_key=api_key)
    else:
        client = OllamaClient(model=model, base_url=base_url)
    return JarvisHub(client=client, executor=executor, media=MediaController(executor),
                     confirm_callback=confirm_callback, on_speak=on_speak)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Jarvis local tool hub: LLM + safe commands + Spotify + media keys")
    parser.add_argument("--provider", choices=["ollama", "openai"], default=os.environ.get("JARVIS_HUB_PROVIDER", "ollama"))
    parser.add_argument("--model", default=os.environ.get("JARVIS_HUB_MODEL", "qwen3:8b"))
    parser.add_argument("--base-url", default=os.environ.get("JARVIS_HUB_BASE_URL"))
    parser.add_argument("--api-key", default=None, help="OpenAI-style key (prefer the OPENAI_API_KEY environment variable)")
    parser.add_argument("--root", default=".", help="Locked working directory for commands")
    parser.add_argument("--log", default=os.environ.get("JARVIS_HUB_LOG", "jarvis_hub_audit.jsonl"))
    parser.add_argument("--max-steps", type=int, default=30)
    parser.add_argument("--failure-threshold", type=int, default=3)
    parser.add_argument("--cooldown", type=float, default=60.0)
    parser.add_argument("--once", help="Handle one request and exit")
    args = parser.parse_args(argv)

    hub = build_hub(root=args.root, log=args.log, max_steps=args.max_steps,
                    failure_threshold=args.failure_threshold, cooldown_seconds=args.cooldown,
                    model=args.model, provider=args.provider, base_url=args.base_url, api_key=args.api_key,
                    confirm_callback=_default_confirm, on_speak=lambda text: print(f"Jarvis: {text}"))
    if args.once:
        try:
            hub.handle(args.once)
        except HubError as exc:
            print(f"Error: {exc}", file=sys.stderr)
            return 1
        return 0

    print("Jarvis hub ready. Type a request, or 'exit' to quit.")
    while True:
        try:
            line = input("You: ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            return 0
        if not line:
            continue
        if line.lower() in ("exit", "quit", "退出"):
            return 0
        try:
            hub.handle(line)
        except HubError as exc:
            print(f"Error: {exc}", file=sys.stderr)


if __name__ == "__main__":
    raise SystemExit(main())
