"""Summarize complete AlarmFiringInstrumentedTest runs without exposing log content."""
import argparse
import math
import re
import statistics
import xml.etree.ElementTree as ET
from pathlib import Path

SUITE = "com.anaalarm.alarm.AlarmFiringInstrumentedTest"
MANIFEST = Path(__file__).with_name("instrumented-tests.txt")
EXPECTED = {line.split("#")[1] for line in MANIFEST.read_text(encoding="utf-8-sig").splitlines()
            if line.startswith(SUITE + "#")}


def read_run(folder):
    report = ET.parse(folder / "instrumentation.xml").getroot()
    if (not EXPECTED or len(report.findall("testcase")) != len(EXPECTED)
            or {case.get("name") for case in report.findall("testcase")
                if case.get("classname") == SUITE} != EXPECTED
            or any(int(report.get(k, 0)) for k in ("failures", "errors", "skipped"))):
        raise ValueError("expected a complete, passing alarm firing suite only")
    durations = {}
    skipped_frames = [0, 0]
    delivered = False
    home = None
    wake = []
    current = None
    for line in (folder / "logcat.txt").read_text(encoding="utf-8-sig", errors="replace").splitlines():
        marker = re.search(r"TestRunner: (started|finished): (\w+)\(" + re.escape(SUITE) + r"\)", line)
        if marker:
            event, name = marker.groups()
            if event == "started":
                if current or name in durations:
                    raise ValueError("overlapping or repeated test")
                current = name
                delivered = False
            else:
                if current != name or name not in durations:
                    raise ValueError(f"missing start or playback for {name}")
                current = None
        if "AnaLatency:" in line and "metric=alarm_to_first_audio " in line:
            duration = re.search(r"duration_ms=(\d+)\b", line)
            if not current or current in durations or not duration or "outcome=started" not in line:
                raise ValueError("extra, failed or malformed playback measurement")
            durations[current] = int(duration[1])
        if current and "AnaAlarm: AlarmReceiver fired" in line:
            delivered = True
        displayed = re.search(
            r"Displayed com\.anaalarm/\.(MainActivity|ui\.wakeup\.WakeUpActivity)"
            r"(?: for user \d+)?: \+(?:(\d+)s)?(\d+)ms", line)
        if current and displayed:
            ms = int(displayed[2] or 0) * 1000 + int(displayed[3])
            if displayed[1] == "MainActivity":
                if home is None:
                    home = ms
            else:
                wake.append(ms)
        frames = re.search(r"Choreographer: Skipped (\d+) frames", line)
        if current and frames:
            skipped_frames[int(delivered)] += int(frames[1])
    if current or durations.keys() != EXPECTED:
        raise ValueError("incomplete log, check buffer size")
    return list(durations.values()), skipped_frames, home, wake


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="+", type=Path, help="evidence directories from one build and device")
    args = parser.parse_args()
    if len({p.resolve() for p in args.runs}) != len(args.runs):
        parser.error("duplicate evidence directory")
    values, homes, wakes = [], [], []
    before = after = 0
    for folder in args.runs:
        try:
            durations, skipped, home, wake = read_run(folder)
        except (ValueError, OSError, ET.ParseError) as exc:
            parser.error(f"{folder.name} — {exc}")
        values.extend(durations)
        before += skipped[0]
        after += skipped[1]
        if home is not None:
            homes.append(home)
        wakes.extend(wake)
    p95 = sorted(values)[math.ceil(len(values) * .95) - 1]
    print(f"{len(values)} starts, median {statistics.median(values):g} ms, p95 {p95} ms")
    print(f"Choreographer reported {before + after} skipped frames "
          f"({before} before delivery, {after} after delivery)")
    for label, times in (("First Home display", homes), ("Wake screen display", wakes)):
        if times:
            print(f"{label}, n={len(times)}, median {statistics.median(times):g} ms")


if __name__ == "__main__":
    main()
