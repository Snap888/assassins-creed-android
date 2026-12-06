#!/usr/bin/env python3
"""Fail the Android build when any app locale is missing strings or format arguments."""
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1] / "android/app/src/main/res"
PLACEHOLDER = re.compile(r"%(?:[0-9]+\\$)?[-#+ 0,(<]*[0-9]*(?:\\.[0-9]+)?[a-zA-Z%]")

def load(path):
    root = ET.parse(path).getroot()
    values = {}
    for item in root.findall("string"):
        name = item.attrib.get("name")
        if not name:
            continue
        if name in values:
            raise ValueError(f"{path}: duplicate string name {name}")
        values[name] = "".join(item.itertext())
    return values

def placeholders(value):
    return sorted(PLACEHOLDER.findall(value))

def main():
    default_path = ROOT / "values/strings.xml"
    default = load(default_path)
    if not default:
        raise SystemExit("Default Android strings.xml is empty")
    failed = False
    for folder in sorted(p for p in ROOT.glob("values-*") if p.is_dir()):
        path = folder / "strings.xml"
        if not path.exists():
            continue
        try:
            localized = load(path)
        except Exception as exc:
            print(f"ERROR {path.relative_to(ROOT)}: {exc}")
            failed = True
            continue
        missing = sorted(set(default) - set(localized))
        extra = sorted(set(localized) - set(default))
        if missing or extra:
            print(f"ERROR {folder.name}: missing={missing}, extra={extra}")
            failed = True
        for key in sorted(set(default) & set(localized)):
            expected = placeholders(default[key])
            actual = placeholders(localized[key])
            if expected != actual:
                print(f"ERROR {folder.name}/{key}: format placeholders {actual}, expected {expected}")
                failed = True
        if not missing and not extra:
            print(f"OK {folder.name}: {len(localized)} strings")
    if failed:
        return 1
    print(f"All Android locales are synchronized ({len(default)} strings).")
    return 0

if __name__ == "__main__":
    sys.exit(main())
