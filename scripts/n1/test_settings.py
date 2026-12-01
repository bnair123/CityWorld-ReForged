import io
import struct
import unittest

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
