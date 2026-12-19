#!/usr/bin/env python3
"""Run the real local Worker and a local-HTTP Debug APK on a disposable emulator."""

import argparse
from contextlib import contextmanager, ExitStack
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import select
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
REPORT = ROOT / "mail-kmp/composeApp/build/android-mailbox/metrics.json"
PACKAGE = "com.cloudmail.app"
ACTIVITY = PACKAGE + "/.MainActivity"
PORT = os.environ.get("CLOUD_MAIL_FIXTURE_PORT", "8789")
SERVER = "http://127.0.0.1:" + PORT
SIZES = (100, 1000, 10000)
IDLE_TIMEOUT = 180


class Failure(Exception):
    """Only static messages are safe to include in diagnostics."""


def require(condition, message):
    if not condition:
        raise Failure(message)


def command(*args, stdin=None, allow_missing=False):
    # Never echo subprocess arguments, UI dumps, shell output or logcat on failure.
    result = subprocess.run(args, input=stdin, capture_output=True, text=True, timeout=60)
    if allow_missing and result.returncode == 1:
        return ""
    require(result.returncode == 0, "Command failed: " + Path(args[0]).name)
    return result.stdout.strip()


def check_apk(apk):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    require(sdk, "Set ANDROID_HOME to an SDK with build-tools 35.0.0")
    manifest = command(Path(sdk) / "build-tools/35.0.0/aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
    require(f'package="{PACKAGE}"' in manifest, "Unexpected APK package")
    for flag in ("debuggable", "usesCleartextTraffic"):
        require(re.search(rf"android:{flag}\([^\n]*\)0xffffffff", manifest),
                "Expected the separate local-HTTP Debug APK")


@contextmanager
def worker(size):
    env = dict(os.environ, CLOUD_MAIL_FIXTURE_MESSAGES=str(size), CLOUD_MAIL_FIXTURE_PORT=PORT)
    with subprocess.Popen(["node", ROOT / "mail-worker/test/http-fixture.mjs"], env=env,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True) as process:
        try:
            # An open port alone could belong to a different service or a half-seeded D1.
            ready, _, _ = select.select([process.stdout], [], [], 90)
            require(ready and process.stdout.readline().strip() ==
                    f"Cloud Mail synthetic Worker ready at {SERVER}",
                    "Fixture did not become ready. Check Worker dependencies and the loopback port")
            yield
            require(process.poll() is None, "Fixture stopped unexpectedly")
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()


def bounds(node):
    return tuple(map(int, re.findall(r"\d+", node.get("bounds"))))


def field(root, label):
    for node in root.iter("node"):
        if node.get("class") == "android.widget.EditText" and node.find(f".//node[@text='{label}']") is not None:
            return node
    return None


def inbox_count(root):
    for node in root.iter("node"):
        count = re.fullmatch(r"(\d+) messages", node.get("text", ""))
        if count:
            return int(count.group(1))
    return 0


def rows(root):
    # Compose exposes the row description on a child of the clickable Surface.
    result = {}
    for node in root.iter("node"):
        match = re.search(r"\bMailbox (\d{5})\b", node.get("content-desc", ""))
        if match:
            result[int(match.group(1))] = node
    return result


def number(text, pattern):
    match = re.search(pattern, text)
    require(match, "Missing numeric Android measurement")
    return int(match.group(1))


class Scenario:
    def __init__(self, serial, size):
        self.serial = serial
        self.size = size
        self.report = {"messages": size, "passed": False, "events": []}
        self.pid = None
        self.saved = 0

    def adb(self, *args, **kwargs):
        return command("adb", "-s", self.serial, *map(str, args), **kwargs)

    def shell(self, *args, **kwargs):
        return self.adb("shell", *args, **kwargs)

    def mark(self, stage, **values):
        elapsed = round((time.monotonic() - self.start) * 1000)
        self.report["events"].append({"stage": stage, "elapsed_ms": elapsed, **values})
        progress = f" ({values['saved_updates']} updates saved)" if "saved_updates" in values else ""
        print(f"{self.size} messages | {elapsed} ms | {stage}{progress}", flush=True)

    def foreground(self):
        require(self.shell("pidof", PACKAGE, allow_missing=True) == self.pid, "App process changed")
        activities = self.shell("dumpsys", "activity", "activities")
        require(any("topResumedActivity=" in line and ACTIVITY in line for line in activities.splitlines()),
                "App is not the foreground activity")

    def sample(self, stage, **values):
        self.foreground()
        memory = self.shell("dumpsys", "meminfo", PACKAGE)
        frames = self.shell("dumpsys", "gfxinfo", PACKAGE)
        self.mark(stage, **values,
                  pss_kib=number(memory, r"TOTAL PSS:\s+(\d+)"),
                  rss_kib=number(memory, r"TOTAL RSS:\s+(\d+)"),
                  frames=number(frames, r"Total frames rendered: (\d+)"),
                  janky_frames=number(frames, r"Janky frames: (\d+)"),
                  p95_ms=number(frames, r"95th percentile: (\d+)ms"))

    def wait_for(self, stage, predicate):
        # A normal 429 can pause the client for up to a minute. Renew this
        # liveness watchdog only when the UI shows additional committed mail.
        deadline = time.monotonic() + IDLE_TIMEOUT
        while time.monotonic() < deadline:
            require(self.shell("pidof", PACKAGE, allow_missing=True) == self.pid, "App process changed")
            dump = self.adb("exec-out", "uiautomator", "dump", "/dev/tty")
            xml, end, _ = dump.partition("</hierarchy>")
            if not end:  # UIAutomator can report a busy window while Compose is updating.
                continue
            root = ET.fromstring(xml + end)
            if root.find(f".//node[@package='{PACKAGE}']") is None:
                continue
            require(root.find(".//node[@text='Retry']") is None, "Mailbox reported an error")
            saved = re.search(r"Syncing mail · (\d+) updates saved", xml)
            if saved and int(saved.group(1)) > self.saved:
                progress = int(saved.group(1))
                if progress // 1000 > self.saved // 1000:
                    self.sample("sync_progress", saved_updates=progress)
                self.saved = progress
                deadline = time.monotonic() + IDLE_TIMEOUT
            if predicate(root):
                return root
        raise Failure("Timed out waiting for " + stage)

    def tap(self, node):
        left, top, right, bottom = bounds(node)
        self.shell("input", "tap", (left + right) // 2, (top + bottom) // 2)

    def launch(self):
        launch = self.shell("am", "start", "-W", "-n", ACTIVITY)
        require("Status: ok" in launch and "LaunchState: COLD" in launch, "Cold launch failed")
        pid = self.shell("pidof", PACKAGE, allow_missing=True)
        require(pid.isdigit() and pid != self.pid, "Expected a fresh app process")
        self.pid = pid
        self.mark("cold_launch", android_total_ms=number(launch, r"TotalTime: (\d+)"))

    def sign_in(self):
        for label, value in (("Server URL", SERVER), ("Account", "user1@example.com"),
                             ("Password", "fixture-password")):
            root = self.wait_for("sign-in form", lambda tree: field(tree, label) is not None)
            control = field(root, label)
            require(not control.get("text"), "Expected an empty sign-in form")
            self.tap(control)
            self.wait_for("field focus", lambda tree: (edit := field(tree, label)) is not None and
                          edit.get("focused") == "true")
            # Keep the synthetic inputs out of the host process command line.
            self.shell("-T", "sh", stdin="input text " + shlex.quote(value) + "\n")
            if "mInputShown=true" in self.shell("dumpsys", "input_method"):
                self.shell("input", "keyevent", "KEYCODE_BACK")

        root = self.wait_for("sign-in button", lambda tree: tree.find(".//node[@text='Sign in']") is not None)
        server = field(root, "Server URL")
        require(server is not None and server.get("text") == SERVER, "Expected loopback origin")
        self.foreground()
        self.shell("dumpsys", "gfxinfo", PACKAGE, "reset")
        self.mark("login_submitted")
        self.tap(root.find(".//node[@text='Sign in']"))

    def inbox(self, complete):
        def loaded(root):
            if root.find(".//node[@text='Inbox']") is None or not rows(root):
                return False
            if not complete:
                return inbox_count(root) > 5
            return (inbox_count(root) == self.size and
                    not any(node.get("text", "").startswith("Syncing mail") for node in root.iter("node")))

        return self.wait_for("full inbox" if complete else "second page", loaded)

    def open_body(self, root):
        # Each tenth entry also has HTML. Choose a complete plain-text row,
        # then require its unique marker beyond the 512-character summary.
        visible = rows(root)
        candidates = [n for n in visible if n > 5 and n % 10]
        require(candidates, "Missing plain-text row")
        selected = max(candidates, key=lambda n: bounds(visible[n])[3] - bounds(visible[n])[1])
        self.mark("open_requested", synthetic_message=selected)
        self.tap(visible[selected])

        def opened(tree):
            if tree.find(".//node[@text='Received message']") is None:
                return False
            for node in tree.iter("node"):
                subject = re.fullmatch(r"Mailbox (\d{5})", node.get("text", ""))
                if subject and int(subject.group(1)) != selected:
                    self.mark("wrong_message", synthetic_message=int(subject.group(1)))
                    raise Failure("Opened another message during mailbox updates")
            return (tree.find(f".//node[@text='Mailbox {selected:05d}']") is not None and
                    any(node.get("text", "").endswith(f"End of message {selected:05d}")
                        for node in tree.iter("node")))

        self.wait_for("message body", opened)
        self.sample("full_body", synthetic_message=selected)
        self.shell("input", "keyevent", "KEYCODE_BACK")

    def scroll(self, root):
        before = rows(root)
        view = next((node for node in root.iter("node") if node.get("scrollable") == "true" and rows(node)), None)
        require(view is not None, "Missing scrollable mailbox")
        left, top, right, bottom = bounds(view)
        x = (left + right) // 2
        inset = (bottom - top) // 5
        # LazyColumn can keep the first page anchored when newer mail arrives
        # above it. Scroll toward newer rows there, or older rows near the top.
        newer = max(before) <= self.size // 2
        start, end = (top + inset, bottom - inset) if newer else (bottom - inset, top + inset)
        self.mark("scroll_requested")
        self.shell("input", "swipe", x, start, x, end, 400)

        def advanced(tree):
            after = rows(tree)
            return bool(after) and (max(after) > max(before) if newer else min(after) < min(before))

        root = self.wait_for("new rows after scroll", advanced)
        self.sample("scrolled")
        return root

    def exercise(self):
        self.start = time.monotonic()
        self.report["started_utc"] = datetime.now(timezone.utc).isoformat()
        self.launch()
        self.sign_in()
        root = self.inbox(complete=False)
        self.sample("beyond_first_page", inbox_count=inbox_count(root))
        if max(rows(root)) <= 5:
            root = self.scroll(root)
        self.open_body(root)
        root = self.inbox(complete=True)
        self.sample("full_inbox", inbox_count=inbox_count(root))
        # Isolate scrolling from login, including any time spent in Retry-After.
        self.shell("dumpsys", "gfxinfo", PACKAGE, "reset")
        self.open_body(self.scroll(root))
        self.inbox(complete=True)
        self.foreground()
        self.shell("am", "force-stop", PACKAGE)
        require(not self.shell("pidof", PACKAGE, allow_missing=True), "Process survived force-stop")
        self.mark("restart_requested")
        self.launch()
        root = self.inbox(complete=True)
        require(self.size in rows(root), "Newest message missing after restart")
        self.sample("restored", inbox_count=inbox_count(root))

    def check_crashes(self, since):
        events = self.adb("logcat", "-b", "events", "-d", "-T", since, "-s", "am_crash:I", "am_anr:I")
        for tag in ("am_crash", "am_anr"):
            self.report[tag] = sum(tag in line and PACKAGE in line for line in events.splitlines())
        # ApplicationExitInfo survives a log buffer rollover. Include low-memory
        # kills, Java/native crashes and ANRs, excluding our deliberate force-stop.
        exits = self.shell("dumpsys", "activity", "exit-info", PACKAGE)
        require("ACTIVITY MANAGER PROCESS EXIT INFO" in exits, "Android exit history unavailable")
        self.report["abnormal_exits"] = len(re.findall(r"\breason=[3456]\b", exits))
        require(not any(self.report[key] for key in ("am_crash", "am_anr", "abnormal_exits")),
                "Android reported a crash, ANR or memory kill")

    def run(self, apk):
        require(self.shell("getprop", "ro.kernel.qemu") == "1", "Requires a disposable emulator")
        require(not self.shell("pm", "list", "packages", "-u", PACKAGE), "Use an emulator without Cloud Mail")
        self.shell("cmd", "connectivity", "airplane-mode", "enable")
        self.shell("svc", "wifi", "disable")
        with ExitStack() as cleanup:
            self.adb("install", apk)
            cleanup.callback(self.adb, "uninstall", PACKAGE)
            self.shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
            self.adb("reverse", "--no-rebind", "tcp:" + PORT, "tcp:" + PORT)
            cleanup.callback(self.adb, "reverse", "--remove", "tcp:" + PORT)
            # ExitStack unwinds in reverse: inspect history even after a failed
            # UI check, before the reverse mapping and package are removed.
            cleanup.callback(self.check_crashes, self.shell("date", "+%s") + ".000")
            self.exercise()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--sizes", type=int, nargs="+", choices=SIZES, default=SIZES)
    args = parser.parse_args()
    require(PORT.isdigit() and 1024 <= int(PORT) <= 65535, "Invalid fixture port")
    check_apk(args.apk)
    serial = os.environ.get("ANDROID_SERIAL") or command("adb", "-e", "get-serialno")
    require(re.fullmatch(r"emulator-\d+", serial), "Requires one disposable emulator")
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    results = []
    for size in args.sizes:
        scenario = Scenario(serial, size)
        results.append(scenario.report)
        try:
            with worker(size):
                scenario.run(args.apk)
            scenario.report["passed"] = True
        finally:
            REPORT.write_text(json.dumps(results, indent=2) + "\n")
        print(f"{size} messages passed", flush=True)


if __name__ == "__main__":
    try:
        main()
    except Failure as error:
        sys.exit(str(error))
    except (OSError, subprocess.SubprocessError, ET.ParseError) as error:
        sys.exit("Android mailbox check failed: " + type(error).__name__)
