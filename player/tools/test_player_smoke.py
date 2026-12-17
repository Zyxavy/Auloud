import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock
import xml.etree.ElementTree as ET

from player_smoke import Device, SmokeFailure, visible_voice


class SmokeDriverTest(unittest.TestCase):
    def test_checkpoint_pairs_the_asserted_tree_with_the_screen(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            device = Device("adb", "emulator-5554", output, evidence=True)
            device.last_xml = b'<hierarchy><node text="Book added"/></hierarchy>'
            image = b"\x89PNG\r\n\x1a\n...IEND\xaeB`\x82"
            device.adb = Mock(return_value=image)
            device.checkpoint("summary")
            self.assertEqual((output / "summary.xml").read_bytes(), device.last_xml)
            self.assertEqual((output / "summary.png").read_bytes(), image)
            device.adb.return_value = image[:-1]
            with self.assertRaises(SmokeFailure):
                device.checkpoint("truncated")
            self.assertFalse((output / "truncated.png").exists())

    def test_row_finds_checkable_parent_of_accessibility_label(self):
        device = Device("adb", "emulator-5554", Path("."))
        device.last_xml = b"""
          <hierarchy><node enabled="true" checkable="true" checked="false">
            <node text="Three live voices (experimental)" enabled="true"/>
          </node></hierarchy>
        """
        device.tree = Mock(return_value=ET.fromstring(device.last_xml))

        row = device.row("Three live voices (experimental)", "checkable")

        self.assertEqual(row.get("checked"), "false")

    def test_voice_code_comes_from_same_row_as_nested_favorite(self):
        device = Device("adb", "emulator-5554", Path("."))
        device.last_xml = b"""
          <hierarchy><node><node text="Narrator"/>
            <node><node text="English UK"/><node text="en-gb-x-rjs-local"/></node>
            <node><node content-desc="Remove English UK from favorites" enabled="true"/></node>
          </node></hierarchy>
        """
        device.tree = Mock(return_value=ET.fromstring(device.last_xml))

        self.assertEqual(visible_voice(device), ("English UK", "en-gb-x-rjs-local", True))

    def test_failure_keeps_last_hierarchy_when_fresh_dump_fails(self):
        with tempfile.TemporaryDirectory() as temp:
            device = Device("adb", "emulator-5554", Path(temp))
            device.last_xml = b"<hierarchy/>"
            device.tree = Mock(side_effect=SmokeFailure("Window changed"))
            device.adb = Mock()

            device.capture_failure("voice-search", screenshot=False)

            self.assertEqual(list(Path(temp).iterdir()), [Path(temp) / "voice-search.xml"])
            self.assertEqual((Path(temp) / "voice-search.xml").read_bytes(), device.last_xml)
            device.adb.assert_not_called()


if __name__ == "__main__":
    unittest.main()
