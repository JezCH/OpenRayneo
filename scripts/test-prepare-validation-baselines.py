# SPDX-License-Identifier: Apache-2.0
import importlib.util
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

def load_module(path):
    spec = importlib.util.spec_from_file_location("delta_prepare", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

MODULE = load_module(Path(os.environ.get("DELTA_SCRIPT",
    Path(__file__).with_name("prepare-validation-deltas.py"))))

def row(code, draft=False, prerelease=True):
    return {"tag_name": f"validation-v{code}", "draft": draft, "prerelease": prerelease}

class BaselineSelectionTest(unittest.TestCase):
    def select(self, rows, code=4200, pinned=4026):
        with patch.dict(os.environ, {"GH_REPO": "JezCH/OpenRayneo"}), \
             patch.object(MODULE, "PINNED_BASELINE_CODE", pinned, create=True), \
             patch.object(MODULE, "run", return_value=json.dumps(rows)) as api:
            result = MODULE.release_baselines(code)
            api.assert_called_once_with("gh", "api", "repos/JezCH/OpenRayneo/releases?per_page=30", timeout=30)
            self.assertLessEqual(len(result), MODULE.LIMIT)
            return [tag for kind, tag in result if kind == "release"]

    def test_old_installed_base_replaces_oldest_recent_slot(self):
        self.assertEqual(self.select([row(4178),row(4140),row(4112),row(4093),row(4026)]),
                         ["validation-v4178","validation-v4140","validation-v4026"])

    def test_pin_already_recent_is_not_duplicated(self):
        self.assertEqual(self.select([row(4093),row(4026),row(4001),row(4026)]),
                         ["validation-v4093","validation-v4026","validation-v4001"])

    def test_absent_pin_keeps_existing_three(self):
        self.assertEqual(self.select([row(4178),row(4140),row(4112),row(4093)]),
                         ["validation-v4178","validation-v4140","validation-v4112"])

    def test_draft_or_non_prerelease_pin_is_not_admitted(self):
        for pin in [row(4026,draft=True),row(4026,prerelease=False)]:
            with self.subTest(pin=pin):
                self.assertEqual(self.select([pin,row(4178),row(4140),row(4112)]),
                                 ["validation-v4178","validation-v4140","validation-v4112"])

    def test_current_or_future_code_is_not_admitted(self):
        self.assertEqual(self.select([row(4178),row(4026),row(4001),row(3954)],code=4026),
                         ["validation-v4001","validation-v3954"])

    def test_cleared_pin_keeps_existing_three(self):
        self.assertEqual(self.select([row(4178),row(4140),row(4112),row(4026)],pinned=None),
                         ["validation-v4178","validation-v4140","validation-v4112"])

    def test_empty_release_list_is_safe(self):
        self.assertEqual(self.select([]),[])

if __name__ == "__main__":
    unittest.main()
