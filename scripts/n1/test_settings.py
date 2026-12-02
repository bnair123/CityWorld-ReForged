import io
import struct
import unittest
from unittest.mock import Mock, patch

import n1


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
