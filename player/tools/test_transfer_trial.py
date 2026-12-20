import hashlib
import io
import json
import unittest
from zipfile import ZipFile

from transfer_trial import fixture


class TransferTrialTest(unittest.TestCase):
    def test_fixture_preserves_bundle_paths_and_source_digest(self):
        data = fixture()
        self.assertEqual(data, fixture())
        with ZipFile(io.BytesIO(data)) as book:
            manifest = json.loads(book.read("manifest.json"))
            source = manifest["source"]
            digest = hashlib.sha256(book.read(source["file"])).hexdigest()
            self.assertEqual(source["sha256"], digest)
            self.assertEqual(len(manifest["chapters"]), 2)
            for chapter in manifest["chapters"]:
                self.assertEqual(book.getinfo(chapter["audio"]).file_size, 4 * 1024**2)
                text = json.loads(book.read(chapter["text"]))
                self.assertEqual(text["chapter"], chapter["index"])
