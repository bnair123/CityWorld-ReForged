import hashlib
import io
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import n1

CONTRACT = Path(__file__).resolve().parents[1] / "mtrnet/testdata/timetable-contract.json"


def tag(kind, name, value):
    name = name.encode("ascii")
    return struct.pack(">BH", kind, len(name)) + name + value


def compound(name, *children):
    return tag(10, name, b"".join(children) + b"\0")


class CloneSettingsTest(unittest.TestCase):
    def test_insert_and_replace_only_capacity_tags(self):
        settings = compound("settings", compound("cities", tag(3, "districts", struct.pack(">i", 5))))
        world = settings
        for name in reversed(n1.OVERWORLD_SETTINGS[:-1]):
            world = compound(name, world)
        # A sibling long array must retain its original tag type and bytes.
        unrelated = tag(12, "opaque", struct.pack(">iq", 1, -2**60))
        original = compound("", unrelated, world)
        requested = dict(map(n1.setting, (
            n1.CAPACITY + "pocketTurnsPerMinute=2.8",
            n1.CAPACITY + "fleetLimit=true",
            n1.CAPACITY + "metroHeadway=67",
        )))
        patched = n1.patch_settings(original, requested)
        self.assertIn(unrelated, patched)
        self.assertIn(tag(3, "districts", struct.pack(">i", 5)), patched)
        result = n1.read_nbt()(io.BytesIO(patched))
        for key in n1.OVERWORLD_SETTINGS:
            result = result[key]
        self.assertEqual(result["cities"]["transit"]["capacity"],
                         {"pocketTurnsPerMinute": 2.8, "fleetLimit": 1, "metroHeadway": 67})
        self.assertEqual(patched, n1.patch_settings(patched, requested))

    def test_reject_wrong_types(self):
        for setting in ("fleetLimit=1", "metroHeadway=-1", "pocketTurnsPerMinute=NaN", "unknown=1"):
            with self.subTest(setting=setting), self.assertRaises(n1.argparse.ArgumentTypeError):
                n1.setting(n1.CAPACITY + setting)

    def test_reject_registry_reference(self):
        world = tag(8, "settings", struct.pack(">H", 16) + b"cityworld:modern")
        for name in reversed(n1.OVERWORLD_SETTINGS[:-1]):
            world = compound(name, world)
        with self.assertRaisesRegex(RuntimeError, "no inline"):
            n1.patch_settings(compound("", world), {n1.CAPACITY + "fleetLimit": True})


class ResetHeadwayTest(unittest.TestCase):
    def reset(self, lines, persisted="67"):
        reader = io.BytesIO(b"CityWorld: headway reset complete at 67 s; 9 depot(s) cleared\n")
        seen = []

        def send(server, command):
            self.assertEqual(command, "cityworld trains headway 67 reset")
            offset = reader.tell()
            reader.write("\n".join(lines).encode() + b"\n")
            reader.seek(offset)

        def log_until(pattern, timeout):
            self.assertEqual(timeout, 8)
            for raw in reader:
                line = raw.decode().strip()
                seen.append(line)
                if match := pattern.search(line):
                    return match
            raise RuntimeError("Timed out")

        with patch.object(n1, "send", side_effect=send):
            n1.reset_headway(None, reader, log_until, Mock(read_text=Mock(return_value=persisted)), 67, 8, "console")
        return seen

    def test_waits_for_matching_full_reset_acknowledgement(self):
        lines = [
            "Headway 67 s full reset queued",
            "CityWorld: headway 67 s; the trains of 5 depot(s) taken off to start clean",
            "CityWorld: headway change complete at 67 s; 2 depot(s) cleared",
            "CityWorld: headway reset complete at 50 s; 7 depot(s) cleared",
            "CityWorld: headway reset complete at 67 s; 7 depot(s) cleared",
        ]
        self.assertEqual(self.reset(lines), lines)

    def test_rejects_stale_missing_failed_or_empty_reset(self):
        with self.assertRaisesRegex(RuntimeError, "Timed out"):
            self.reset(["Headway 67 s full reset queued"])
        for line in (
            "CityWorld: headway reset complete at 67 s; 0 depot(s) cleared",
            "CityWorld: setting the headway failed: MTR duties are unavailable",
            "Could not set the headway: MTR is not loaded",
        ):
            with self.subTest(line=line), self.assertRaisesRegex(RuntimeError, "did not complete"):
                self.reset([line])
        with self.assertRaisesRegex(RuntimeError, "did not complete"):
            self.reset(["CityWorld: headway reset complete at 67 s; 7 depot(s) cleared"], persisted="50")


class TimetableSettingTest(unittest.TestCase):
    def test_mode_is_a_validated_string_tag(self):
        self.assertEqual(n1.setting(n1.TIMETABLE_MODE + "=clock_face"), (n1.TIMETABLE_MODE, "clock_face"))
        self.assertEqual(n1.setting(n1.TIMETABLE_MODE + '="frequency"'), (n1.TIMETABLE_MODE, "frequency"))
        for value in ("bogus", "1", '"Clock_Face"', ""):
            with self.subTest(value=value), self.assertRaises(n1.argparse.ArgumentTypeError):
                n1.setting(n1.TIMETABLE_MODE + "=" + value)
        transit = compound("transit", compound("capacity", tag(1, "fleetLimit", b"\1")))
        world = compound("settings", compound("cities", transit))
        for name in reversed(n1.OVERWORLD_SETTINGS[:-1]):
            world = compound(name, world)
        requested = {n1.TIMETABLE_MODE: "clock_face"}
        patched = n1.patch_settings(compound("", world), requested)
        result = n1.read_nbt()(io.BytesIO(patched))
        for key in n1.OVERWORLD_SETTINGS:
            result = result[key]
        self.assertEqual(result["cities"]["transit"], {"capacity": {"fleetLimit": 1},
                                                       "timetable": {"mode": "clock_face"}})
        self.assertIn(tag(8, "mode", struct.pack(">H", 10) + b"clock_face"), patched)
        self.assertEqual(patched, n1.patch_settings(patched, requested))
        again = n1.patch_settings(patched, {n1.TIMETABLE_MODE: "frequency"})
        self.assertIn(tag(8, "mode", struct.pack(">H", 9) + b"frequency"), again)

    def test_load_plan_checks_world_and_schema(self):
        path, raw, doc = n1.load_plan(CONTRACT)
        self.assertEqual(raw, CONTRACT.read_bytes())
        self.assertEqual(doc["world"]["seed"], str(n1.WORLD_SEED))
        edits = {
            "seed": lambda d: d["world"].update(seed="1"),
            "mtr": lambda d: d["world"].update(mtrVersion="4.0.0"),
            "kind": lambda d: d.update(kind="other"),
            "schema": lambda d: d.update(schemaVersion=2),
            "cycle": lambda d: d.update(cycleMs=7_000_000),
            "dwells": lambda d: d.update(platformDwells=[{}]),
            "services": lambda d: d.update(services=[]),
            "missing": lambda d: d.pop("world"),
        }
        with tempfile.TemporaryDirectory() as folder:
            for name, edit in edits.items():
                changed = json.loads(CONTRACT.read_text(encoding="utf-8"))
                edit(changed)
                bad = Path(folder) / f"{name}.json"
                bad.write_text(json.dumps(changed), encoding="utf-8")
                with self.subTest(edit=name), self.assertRaisesRegex(RuntimeError, "plan"):
                    n1.load_plan(bad)
            text = Path(folder) / "text.json"
            text.write_bytes(b"\xff not json")
            with self.assertRaisesRegex(RuntimeError, "not a CityWorld clock-face plan"):
                n1.load_plan(text)

    def test_clock_face_arguments(self):
        for argv in (["run", "--timetable-plan", str(CONTRACT), "--headways", "67"],
                     ["run", "--setting", n1.TIMETABLE_MODE + "=clock_face"],
                     ["run", "--timetable-plan", str(CONTRACT), "--setting", n1.TIMETABLE_MODE + "=frequency"],
                     ["run", "--timetable-plan", str(CONTRACT), "--timetable-timeout", "0"]):
            with self.subTest(argv=argv), patch.object(sys, "argv", ["n1.py", "--run-id", "n1-unit-never", *argv]), \
                    patch.object(n1, "setup") as setup, patch.object(n1, "sweep") as sweep, \
                    patch("sys.stderr", io.StringIO()), self.assertRaises(SystemExit):
                n1.main()
            setup.assert_not_called()
            sweep.assert_not_called()

    def test_clock_face_run_has_no_headway_steps(self):
        argv = ["n1.py", "run", "--run-id", "n1-unit-never", "--timetable-plan", str(CONTRACT), "--minutes", "30"]
        with patch.object(sys, "argv", argv), patch.object(n1, "setup") as setup, patch.object(n1, "sweep") as sweep:
            n1.main()
        self.assertEqual(setup.call_args.args[1].setting, {n1.TIMETABLE_MODE: "clock_face"})
        self.assertEqual(sweep.call_args.args[2], [])
        argv = ["n1.py", "run", "--run-id", "n1-unit-never"]
        with patch.object(sys, "argv", argv), patch.object(n1, "setup"), patch.object(n1, "sweep") as sweep:
            n1.main()
        self.assertEqual([h for h, _ in sweep.call_args.args[2]], list(n1.DEFAULT_HEADWAYS))


class ApplyTimetableTest(unittest.TestCase):
    SHA = hashlib.sha256(b"plan").hexdigest()

    def apply(self, line, depots=None, state="verified", sha=None):
        with tempfile.TemporaryDirectory() as folder:
            record = Path(folder) / n1.TIMETABLE_RECORD
            record.write_text(json.dumps({"recordVersion": 1, "planSha256": sha or self.SHA, "state": state,
                                          "depots": depots if depots is not None else [
                                              {"depotId": "-5", "serviceId": "L1", "slots": 1296, "allocated": 1296},
                                              {"depotId": "7", "serviceId": "IC1", "slots": 864, "allocated": 864}]}),
                              encoding="utf-8")
            # A verified line from before the reload must not count.
            reader = io.BytesIO(b"CityWorld: clock-face timetable " + self.SHA[:12].encode()
                                + b" verified: 2 depot(s), 2160 departure(s) a day allocated (stale)\n")

            def send(server, command):
                self.assertEqual(command, "cityworld trains timetable reload")
                offset = reader.tell()
                reader.write(line.encode() + b"\n")
                reader.seek(offset)

            def log_until(pattern, timeout):
                for raw in reader:
                    if match := pattern.search(raw.decode()):
                        return match
                raise RuntimeError("Timed out")

            with patch.object(n1, "send", side_effect=send), patch("builtins.print"):
                return n1.apply_timetable(None, reader, log_until, record, self.SHA, 9, "console")

    def verified(self, how="2 depot(s) changed, their trains taken off", depots=2, slots=2160, sha=None):
        return (f"[12:00:00] [Server thread/INFO] [cityworld/]: CityWorld: clock-face timetable {(sha or self.SHA)[:12]} "
                f"verified: {depots} depot(s), {slots} departure(s) a day allocated ({how})")

    def test_waits_for_a_fresh_verified_line_and_reads_the_record(self):
        applied = self.apply(self.verified())
        self.assertEqual(applied["applied"], "2 depot(s) changed, their trains taken off")
        self.assertEqual(applied["depots"][0], {"depot_id": "-5", "service": "L1", "slots": 1296, "allocated": 1296})
        self.assertEqual(self.apply(self.verified("already applied"))["applied"], "already applied")

    def test_rejects_failure_other_plan_or_short_record(self):
        other = hashlib.sha256(b"other").hexdigest()
        for line in ("CityWorld: clock-face timetable not applied: depot 5 is not CityWorld's",
                     f"CityWorld: clock-face timetable {self.SHA[:12]} failed readback: L1: 3 slot(s) missing",
                     "CityWorld: the clock-face timetable is off for this session: java.lang.Error",
                     "CityWorld: clock-face timetable: MTR did not answer within 300 s",
                     "Could not reload the timetable: java.lang.Error",
                     self.verified(sha=other)):
            with self.subTest(line=line), self.assertRaisesRegex(RuntimeError, "was not verified"):
                self.apply(line)
        with self.assertRaisesRegex(RuntimeError, "Timed out"):
            self.apply("nothing relevant")
        short = [{"depotId": "-5", "serviceId": "L1", "slots": 1296, "allocated": 1295},
                 {"depotId": "7", "serviceId": "IC1", "slots": 864, "allocated": 865}]
        for kwargs in ({"depots": short}, {"state": "applying"}, {"sha": other}, {"depots": short[:1]}):
            with self.subTest(**{k: str(v)[:20] for k, v in kwargs.items()}), \
                    self.assertRaisesRegex(RuntimeError, "as verified"):
                self.apply(self.verified(), **kwargs)

    def test_accepts_departures_the_fleet_cannot_cover(self):
        shortfall = [{"depotId": "-5", "serviceId": "L1", "slots": 1296, "allocated": 1000},
                     {"depotId": "7", "serviceId": "IC1", "slots": 864, "allocated": 864}]
        applied = self.apply(self.verified(), depots=shortfall)
        self.assertEqual((applied["planned"], applied["allocated"]), (2160, 1864))
        self.assertEqual(applied["depots"][0]["allocated"], 1000)
