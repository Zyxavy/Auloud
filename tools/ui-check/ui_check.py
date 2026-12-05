"""Auloud UI check: read the tablet's current screen as text instead of a screenshot.

Usage (from the repo root):
  uv run --no-project python tools/ui-check/ui_check.py            # list what is on screen
  uv run --no-project python tools/ui-check/ui_check.py library    # also check it against screens.json
  uv run --no-project python tools/ui-check/ui_check.py --self-test

Reads the screen with "adb exec-out uiautomator dump /dev/tty" (prints to stdout, writes
nothing on the device). Sees text, content descriptions, bounds, clickable, checked and
selected state. Does NOT see colors, fonts, clipping or images: take a screenshot for those.
Stdlib only. Exit codes: 0 ok, 1 a check failed, 2 the app is not on screen or adb failed.
"""
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "app.auloud.player"
HERE = Path(__file__).resolve().parent
BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True, encoding="utf-8", errors="replace").stdout


def density():
    out = adb("shell", "wm", "density")
    m = re.search(r"Override density: (\d+)", out) or re.search(r"Physical density: (\d+)", out)
    return int(m.group(1)) / 160 if m else 1.0


def parse(xml_text):
    """Nodes of the app as dicts: text, desc, clickable, checked, selected, enabled, x, y, w, h (px)."""
    xml_text = xml_text[: xml_text.rfind("</hierarchy>") + len("</hierarchy>")]
    nodes = []

    def walk(el, inherited_label):
        label = el.get("text") or el.get("content-desc") or ""
        m = BOUNDS.match(el.get("bounds", ""))
        if m and el.get("package") == PKG:
            x1, y1, x2, y2 = map(int, m.groups())
            child_label = any((c.get("text") or c.get("content-desc")) for c in el.iter() if c is not el)
            nodes.append({
                "text": el.get("text", ""), "desc": el.get("content-desc", ""),
                "clickable": el.get("clickable") == "true", "checked": el.get("checked") == "true",
                "selected": el.get("selected") == "true", "enabled": el.get("enabled") == "true",
                "labelled": bool(label) or child_label or inherited_label,
                "x": x1, "y": y1, "w": x2 - x1, "h": y2 - y1,
            })
        for c in el:
            walk(c, inherited_label or (el.get("clickable") == "true" and bool(label)))

    root = ET.fromstring(xml_text)
    for el in root:
        walk(el, False)
    return nodes


def report(nodes, dp):
    """One line per node worth reading, plus problem flags (touch target under 48 dp, unlabelled button)."""
    lines, problems = [], []
    top = min((n["y"] for n in nodes), default=0)  # window edges from the whole tree
    bottom = max((n["y"] + n["h"] for n in nodes), default=0)
    for n in nodes:
        if not (n["text"] or n["desc"] or n["clickable"]):
            continue
        w, h = round(n["w"] / dp), round(n["h"] / dp)
        flags = [f for f, on in (("button", n["clickable"]), ("checked", n["checked"]),
                                  ("selected", n["selected"]), ("disabled", not n["enabled"])) if on]
        label = " ".join(p for p in (f'"{n["text"]}"' if n["text"] else "", f'({n["desc"]})' if n["desc"] else "") if p)
        line = f"{label or '<no label>'}  @{round(n['x'] / dp)},{round(n['y'] / dp)} {w}x{h}dp {' '.join(flags)}".rstrip()
        lines.append(line)
        if n["clickable"] and (w < 48 or h < 48):
            edge = " (clipped at edge?)" if n["y"] <= top or n["y"] + n["h"] >= bottom else ""
            problems.append(f"SMALL TARGET{edge} {w}x{h}dp: {label or '<no label>'}")
        if n["clickable"] and not n["labelled"]:
            problems.append(f"NO LABEL: button at {round(n['x'] / dp)},{round(n['y'] / dp)}")
    return lines, problems


def check(nodes, spec):
    """PASS/FAIL lines for a screens.json entry: must (substring of some text or desc), must_not."""
    labels = [n["text"] for n in nodes] + [n["desc"] for n in nodes]
    out = []
    for s in spec.get("must", []):
        out.append(("PASS" if any(s in l for l in labels) else "FAIL") + f" has: {s}")
    for s in spec.get("must_not", []):
        out.append(("FAIL" if any(s in l for l in labels) else "PASS") + f" lacks: {s}")
    return out


def self_test():
    sample = (f'<hierarchy><node package="{PKG}" bounds="[0,0][1200,2000]" text="" content-desc="" clickable="false" enabled="true">'
              f'<node package="{PKG}" text="Library" content-desc="" clickable="false" enabled="true" bounds="[0,0][200,60]"/>'
              f'<node package="{PKG}" text="" content-desc="More options for War" clickable="true" enabled="true" bounds="[0,100][72,172]"/>'
              f'<node package="{PKG}" text="" content-desc="" clickable="true" enabled="true" bounds="[0,200][30,230]"/>'
              f'<node package="{PKG}" text="Edge" content-desc="" clickable="true" enabled="true" bounds="[0,1960][72,2000]"/>'
              '</node></hierarchy>UI hierchary dumped to: /dev/tty')
    nodes = parse(sample)
    lines, problems = report(nodes, 1.5)
    assert any('"Library"' in l for l in lines), lines
    assert problems == ["SMALL TARGET 20x20dp: <no label>", "NO LABEL: button at 0,133", "SMALL TARGET (clipped at edge?) 48x27dp: \"Edge\""], problems
    res = check(nodes, {"must": ["Library", "More options"], "must_not": ["RA4"]})
    assert res == ["PASS has: Library", "PASS has: More options", "PASS lacks: RA4"], res
    assert check(nodes, {"must": ["Settings"]}) == ["FAIL has: Settings"]
    print("self-test ok")


def main():
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")  # Windows console codepage chokes on some labels
    if "--self-test" in sys.argv:
        self_test()
        return 0
    raw = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    if "<hierarchy" not in raw:
        print("adb dump failed: " + raw.strip()[:200])
        return 2
    nodes = parse(raw[raw.index("<?xml") if "<?xml" in raw else raw.index("<hierarchy"):])
    if not nodes:
        focus = re.search(r"mCurrentFocus=.*", adb("shell", "dumpsys", "window"))
        print("Auloud is not on screen. " + (focus.group(0) if focus else ""))
        return 2
    lines, problems = report(nodes, density())
    print("\n".join(lines))
    for p in problems:
        print(p)
    screens = [a for a in sys.argv[1:] if not a.startswith("--")]
    failed = False
    if screens:
        spec = json.loads((HERE / "screens.json").read_text(encoding="utf-8"))
        for name in screens:
            if name not in spec:
                print(f"FAIL unknown screen '{name}' (known: {', '.join(k for k in spec if not k.startswith('_'))})")
                failed = True
                continue
            for r in check(nodes, spec[name]):
                print(f"[{name}] {r}")
                failed |= r.startswith("FAIL")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
