"""Drive an installed Player APK through Android's accessibility hierarchy."""

import argparse
from datetime import datetime
from pathlib import Path
import re
import subprocess
import tempfile
import time
from uuid import uuid4
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile


PLAYER = "app.auloud.player"
PLAYER_DIR = Path(__file__).resolve().parents[1]
CASES = {}


class SmokeFailure(Exception):
    pass


def journey(name):
    def register(function):
        CASES[name] = function
        return function
    return register


def named(label):
    return lambda node: label in (node.get("text"), node.get("content-desc"))


class Device:
    def __init__(self, adb, serial, output, *, evidence=False):
        self.command = [adb, "-s", serial]
        self.output = output
        self.evidence = evidence
        self.dump_path = f"/data/local/tmp/auloud-smoke-{uuid4().hex}.xml"
        self.last_xml = b""
        self.dump_started = False
        self.cleanups = []

    def adb(self, *arguments):
        try:
            result = subprocess.run(
                [*self.command, *arguments], capture_output=True, timeout=30, check=True
            )
        except subprocess.CalledProcessError as error:
            detail = (error.stderr or error.stdout).decode(errors="replace").strip()
            raise SmokeFailure(f"ADB {' '.join(arguments)} failed: {detail}") from error
        except (OSError, subprocess.TimeoutExpired) as error:
            raise SmokeFailure(f"ADB {' '.join(arguments)} failed: {error}") from error
        return result.stdout

    def shell(self, *arguments):
        return self.adb("shell", *arguments)

    def log(self, message):
        print(message, flush=True)
        with (self.output / "result.txt").open("a", encoding="utf-8") as report:
            report.write(message + "\n")

    def tree(self):
        self.dump_started = True
        xml = self.shell(
            f"uiautomator dump {self.dump_path} >/dev/null && cat {self.dump_path}"
        )
        try:
            tree = ET.fromstring(xml)
        except ET.ParseError as error:
            raise SmokeFailure("Android did not return a readable UI hierarchy") from error
        self.last_xml = xml
        return tree

    def find(self, label, *, match=None, scroll=False, timeout=12):
        match = match or named(label)
        deadline = time.monotonic() + timeout
        last_dump_error = None
        while True:
            try:
                tree = self.tree()
            except SmokeFailure as error:
                last_dump_error = error
            else:
                last_dump_error = None
                for node in tree.iter("node"):
                    if node.get("enabled") == "true" and match(node):
                        return node
                if scroll:
                    area = next(
                        (node for node in tree.iter("node") if node.get("scrollable") == "true"),
                        None,
                    )
                    if area is not None:
                        left, top, right, bottom = self.bounds(area)
                        x = (left + right) // 2
                        height = bottom - top
                        self.shell("input", "swipe", str(x), str(top + height * 4 // 5),
                                   str(x), str(top + height // 3), "300")
            if time.monotonic() >= deadline:
                if last_dump_error:
                    raise SmokeFailure(f"Expected {label}. Last hierarchy error: {last_dump_error}")
                raise SmokeFailure(f"Expected {label}")
            time.sleep(0.25)

    @staticmethod
    def bounds(node):
        coordinates = re.findall(r"-?\d+", node.get("bounds", ""))
        if len(coordinates) != 4:
            raise SmokeFailure(f"Missing bounds for {node.attrib}")
        return tuple(map(int, coordinates))

    def tap_node(self, node):
        left, top, right, bottom = self.bounds(node)
        if left >= right or top >= bottom:
            raise SmokeFailure(f"Element has no clickable area: {node.attrib}")
        self.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def tap(self, label, **options):
        self.tap_node(self.find(label, **options))

    def row(self, label, state, **options):
        return self.find(
            f"a {state} row for {label}",
            match=lambda node: node.get(state) == "true" and any(
                named(label)(child) for child in node.iter("node")
            ),
            **options,
        )

    def hide_keyboard(self):
        if b"mInputShown=true" in self.shell("dumpsys", "input_method"):
            self.shell("input", "keyevent", "KEYCODE_BACK")
            return True
        return False

    def launch(self):
        intent = (
            "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER", "-n", f"{PLAYER}/.MainActivity",
        )
        # Start with a fresh task even if Android Files was left over from a failed import.
        result = self.shell("am", "start", "-S", "-W", "-f", "0x10008000", *intent)
        if b"Status: ok" not in result:
            raise SmokeFailure(result.decode(errors="replace").strip())
        ready = {"Books & documents", "Get started", "Use Auloud's folder", "Not now"}
        for _ in range(6):
            node = self.find(
                "Library or the first-run setup",
                match=lambda item: (
                    item.get("text") in ready
                    or item.get("content-desc") == "Books & documents"
                    or item.get("resource-id", "").endswith(":id/permission_allow_button")
                ),
                timeout=25,
            )
            if named("Books & documents")(node):
                return
            self.tap_node(node)
            if node.get("resource-id", "").endswith(":id/permission_allow_button"):
                self.shell("am", "start", "-W", "-f", "0x20000000", *intent)
        raise SmokeFailure("Expected the first-run setup to finish")

    def screenshot(self, name):
        image = self.adb("exec-out", "screencap", "-p")
        if not image.startswith(b"\x89PNG\r\n\x1a\n") or not image.endswith(b"IEND\xaeB`\x82"):
            raise SmokeFailure(f"Missing or incomplete screenshot for {name}")
        (self.output / f"{name}.png").write_bytes(image)

    def checkpoint(self, name):
        if self.evidence:
            self.screenshot(name)
            (self.output / f"{name}.xml").write_bytes(self.last_xml)
            self.log(f"Evidence: {name}.png and {name}.xml")

    def capture_failure(self, name, screenshot):
        try:
            self.tree()
        except SmokeFailure:
            pass
        if self.last_xml:
            (self.output / f"{name}.xml").write_bytes(self.last_xml)
        if screenshot:
            try:
                self.screenshot(name)
            except (SmokeFailure, OSError) as error:
                self.log(f"Screenshot failed: {error}")


def edit_field(node):
    return node.get("class") == "android.widget.EditText"


def search_box(device):
    return device.find(
        "the focused voice search field",
        match=lambda node: edit_field(node) and node.get("focused") == "true",
    )


def close_voice_picker(device, action="Close"):
    button = device.find(action)
    if device.hide_keyboard():
        button = device.find(action)
    device.tap_node(button)


def enter_query(device, query, previous=""):
    search_box(device)
    if previous:
        device.shell("input", "keyevent", "KEYCODE_MOVE_END", *(["KEYCODE_DEL"] * len(previous)))
    # Voice codes come from the hierarchy. Restrict characters passed to the remote shell.
    if not re.fullmatch(r"[a-zA-Z0-9_.-]+", query):
        raise SmokeFailure(f"Unsupported search input: {query!r}")
    device.shell("input", "text", query)
    device.find(
        f"the search field containing {query!r}",
        match=lambda node: edit_field(node) and node.get("text") == query,
    )


def visible_voice(device):
    favorite = re.compile(r"(?:Add (.+) to|Remove (.+) from) favorites")
    device.find("an installed voice row", match=lambda node: bool(favorite.fullmatch(node.get("content-desc", ""))))
    tree = ET.fromstring(device.last_xml)
    parents = {child: parent for parent in tree.iter() for child in parent}
    for button in tree.iter("node"):
        match = favorite.fullmatch(button.get("content-desc", ""))
        if match is None:
            continue
        label = match.group(1) or match.group(2)
        row = parents.get(button)
        title = None
        while row is not None and title is None:
            title = next((node for node in row.iter("node") if named(label)(node)), None)
            if title is not None:
                break
            row = parents.get(row)
        if title is None:
            continue
        group = parents[title]
        while group is not None:
            for node in group.iter("node"):
                code = node.get("text", "")
                if code != label and re.fullmatch(r"[a-zA-Z0-9_.-]+", code):
                    return label, code, bool(match.group(2))
            if group is row:
                break
            group = parents.get(group)
    raise SmokeFailure("Expected a voice display name and searchable code in the picker")


EXPERIMENT = "Three live voices (experimental)"


def open_settings(device):
    node = device.find("Library navigation", match=lambda item: named("Open menu")(item) or named("Settings")(item))
    if named("Open menu")(node):
        device.tap_node(node)
    device.tap("Settings")


def open_experiment(device):
    device.launch()
    open_settings(device)
    return device.row(EXPERIMENT, "checkable", scroll=True)


def set_experiment(device, enabled):
    node = open_experiment(device)
    if node.get("checked") != str(enabled).lower():
        device.tap_node(node)
    if device.row(EXPERIMENT, "checkable").get("checked") != str(enabled).lower():
        raise SmokeFailure(f"Expected {EXPERIMENT} checked={enabled}")


def reset_male_voice(device):
    open_experiment(device)
    device.tap("Male Dialogue", scroll=True)
    use_default_male_voice(device)


def use_default_male_voice(device):
    close_voice_picker(device, "Use Dialogue")
    row = device.row("Male Dialogue", "clickable")
    if not any(named("Using Dialogue")(node) for node in row.iter("node")):
        raise SmokeFailure("Expected Male Dialogue to use the default voice")


def remove_test_favorite(device, label, code):
    open_experiment(device)
    device.tap("Male Dialogue", scroll=True)
    enter_query(device, code)
    device.find(label)
    tree = ET.fromstring(device.last_xml)
    remove = f"Remove {label} from favorites"
    if any(named(remove)(node) for node in tree.iter("node")):
        device.tap(remove)
        device.find(f"Add {label} to favorites")
    close_voice_picker(device)


@journey("voice-search")
def voice_search(device):
    open_settings(device)
    device.tap("Choose voices", scroll=True)
    device.tap("Narrator voice")
    search_box(device)
    label, code, _ = visible_voice(device)
    enter_query(device, code)
    device.find(label)
    device.checkpoint("narrator-match")
    enter_query(device, "auloudnomatchzzzz", previous=code)
    device.find("No matching voices")
    device.checkpoint("narrator-empty")
    close_voice_picker(device)
    device.tap("Narrator voice")
    if search_box(device).get("text", "") not in ("", "Search voices"):
        raise SmokeFailure("Expected an empty query after reopening Narrator voice")
    close_voice_picker(device)
    device.log(f"Narrator search matched {code}, handled an empty result and reset on reopen")

    initial = open_experiment(device)
    enabled = initial.get("checked") == "true"
    if not enabled:
        device.cleanups.append(lambda: set_experiment(device, False))
        device.tap_node(initial)
    row = device.row("Male Dialogue", "clickable", scroll=True)
    if not any(named("Using Dialogue")(node) for node in row.iter("node")):
        raise SmokeFailure("Use a test profile with Male Dialogue set to Using Dialogue")
    device.tap("Male Dialogue", scroll=True)
    search_box(device)
    label, code, already_favorite = visible_voice(device)
    enter_query(device, code)
    device.find(label)
    if not already_favorite:
        device.cleanups.append(lambda: remove_test_favorite(device, label, code))
        device.tap(f"Add {label} to favorites")
        device.find(f"Remove {label} from favorites")
        close_voice_picker(device)
        device.tap("Male Dialogue")
        if visible_voice(device)[0] != label:
            raise SmokeFailure("Expected the saved favorite voice first after reopening")
        device.tap(f"Remove {label} from favorites")
        device.find(f"Add {label} to favorites")
        device.cleanups.pop()
        enter_query(device, code)
        device.log(f"Male Dialogue favorite for {code} persisted after reopening and was removed")
    device.cleanups.append(lambda: reset_male_voice(device))
    device.tap(label)
    row = device.row("Male Dialogue", "clickable")
    if not any(named(label)(node) for node in row.iter("node")):
        raise SmokeFailure(f"Expected {label} to be selected for Male Dialogue")
    device.tap("Male Dialogue")
    use_default_male_voice(device)
    device.cleanups.pop()
    device.log(f"Male Dialogue search selected {code} and reset through Use Dialogue")

    device.tap("Female Dialogue", scroll=True)
    search_box(device)
    label, code, _ = visible_voice(device)
    enter_query(device, code)
    device.find(label)
    close_voice_picker(device)
    device.log(f"Female Dialogue search matched {code}")


@journey("book-import")
def book_import(device):
    title = f"Auloud Smoke {uuid4().hex[:8]}"
    filename = title.replace(" ", "-") + ".epub"
    remote = f"/sdcard/Download/{filename}"
    source = PLAYER_DIR.parent / "spec/fixtures/epub2-minimal/source/book.epub"
    device.log(f"Import fixture: {filename} ({title})")
    with tempfile.TemporaryDirectory() as temp_dir:
        fixture = Path(temp_dir) / filename
        with ZipFile(source) as original, ZipFile(fixture, "w") as seed:
            for entry in original.infolist():
                content = original.read(entry)
                if entry.filename == "OEBPS/content.opf":
                    content = content.replace(b"EPUB2 Minimal", title.encode())
                    content = content.replace(b"epub2-minimal", filename.encode())
                seed.writestr(entry, content)
        device.cleanups.append(lambda: device.shell("rm", "-f", remote))
        device.adb("push", str(fixture), remote)
    device.tap("Add book")
    device.tap("Import EPUB or PDF")
    device.tap("Show roots")
    device.tap(
        "Downloads in the Android Files drawer",
        match=lambda node: named("Downloads")(node) and node.get("resource-id") == "android:id/title",
    )
    device.tap(filename, scroll=True)
    device.find("Book added", timeout=45)
    device.find(title)
    device.find("the two-chapter import summary", match=lambda node: node.get("text", "").startswith("2 chapters,"))
    device.checkpoint("import-summary")
    device.tap("Done")
    device.find("Books & documents")
    device.find(f"More options for {title}", scroll=True)
    device.checkpoint("library-import")
    device.log(f"Android file picker imported {filename}; Library shows {title}")

    device.tap(f"More options for {title}")
    device.tap("Delete")
    device.find("Delete this book?")
    device.find("the confirmation for the test fixture", match=lambda node: title in node.get("text", ""))
    device.tap("Delete")
    device.find("Books & documents")
    if any(named(f"More options for {title}")(node) for node in ET.fromstring(device.last_xml).iter("node")):
        raise SmokeFailure(f"Expected {title} to be removed from Library")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Device serial from adb devices")
    parser.add_argument("--adb", default="adb", help="ADB executable")
    parser.add_argument("--allow-physical", action="store_true", help="Use a dedicated physical test device")
    parser.add_argument("--screenshot-on-failure", action="store_true")
    parser.add_argument("--evidence", action="store_true", help="Capture PNG and XML at UI checkpoints and failures")
    parser.add_argument("journeys", nargs="*", help=f"Default: {', '.join(CASES)}")
    args = parser.parse_args()
    unknown = set(args.journeys) - CASES.keys()
    if unknown:
        parser.error(f"Unknown journeys: {', '.join(sorted(unknown))}")
    if not re.fullmatch(r"emulator-\d+", args.serial) and not args.allow_physical:
        parser.error("Use an emulator or explicitly identify a dedicated device with --allow-physical")

    output = PLAYER_DIR / "build/smoke" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    output.mkdir(parents=True)
    device = Device(args.adb, args.serial, output, evidence=args.evidence)
    screenshot = args.screenshot_on_failure or args.evidence
    device.log(f"Device {args.serial}; results {output}")
    failed = False
    try:
        if device.adb("get-state").strip() != b"device":
            raise SmokeFailure("Expected an online ADB device")
        if device.shell("getprop", "sys.boot_completed").strip() != b"1":
            raise SmokeFailure("Expected Android to finish booting")
        if b"package:" not in device.shell("pm", "path", PLAYER):
            raise SmokeFailure("Install the Player APK before running the suite")
        for name in args.journeys or CASES:
            case_failed = False
            cleanup_failed = False
            device.last_xml = b""
            device.log(f"RUN {name}")
            try:
                device.launch()
                CASES[name](device)
            except (SmokeFailure, OSError, BadZipFile) as error:
                case_failed = True
                device.log(f"FAIL {name}: {error}")
                device.capture_failure(name, screenshot)
            finally:
                while device.cleanups:
                    try:
                        device.cleanups.pop()()
                    except SmokeFailure as error:
                        if not case_failed and not cleanup_failed:
                            device.capture_failure(name, screenshot)
                        cleanup_failed = True
                        device.log(f"FAIL {name} cleanup: {error}")
            failed = failed or case_failed or cleanup_failed
            if cleanup_failed:
                break
            if not case_failed:
                device.log(f"PASS {name}")
    except SmokeFailure as error:
        failed = True
        device.log(f"FAIL device: {error}")
    finally:
        if device.dump_started:
            try:
                device.shell("rm", "-f", device.dump_path)
            except SmokeFailure as error:
                failed = True
                device.log(f"FAIL removing temporary XML: {error}")
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
