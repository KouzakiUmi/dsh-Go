import hashlib
import importlib.util
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("dsh_upgrade", ROOT / "runtime" / "tools" / "dsh_upgrade.py")
UPGRADE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(UPGRADE)
RTBUILD = UPGRADE.load_rtbuild(ROOT)


class NodeRangeTest(unittest.TestCase):
    def test_alpha4_node_boundaries(self) -> None:
        requirement = "^24.22.3 || >=26.13.1"
        self.assertFalse(UPGRADE.node_satisfies("24.22.1", requirement))
        self.assertTrue(UPGRADE.node_satisfies("24.22.3", requirement))
        self.assertTrue(UPGRADE.node_satisfies("24.23.0", requirement))
        self.assertFalse(UPGRADE.node_satisfies("25.0.0", requirement))
        self.assertFalse(UPGRADE.node_satisfies("26.13.0", requirement))
        self.assertTrue(UPGRADE.node_satisfies("26.13.1", requirement))

    def test_legacy_node_range(self) -> None:
        self.assertTrue(UPGRADE.node_satisfies("24.9.0", ">=24.9.0"))
        self.assertFalse(UPGRADE.node_satisfies("24.8.9", ">=24.9.0"))


class PatchClassificationTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.patch = self.root / "example.diff"
        self.patch.write_text(
            "--- a/node_modules/example/lib/index.js\n"
            "+++ b/node_modules/example/lib/index.js\n"
            "@@ -1 +1 @@\n"
            "-old\n"
            "+new\n",
            encoding="utf-8",
        )
        self.relative = "node_modules/example/lib/index.js"

    def tearDown(self) -> None:
        self.temp.cleanup()

    def target(self, content: str | None) -> Path:
        path = self.root / self.relative
        if content is None:
            return path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        return path

    def test_clean(self) -> None:
        self.target("old\n")
        result = UPGRADE.classify_patch(RTBUILD, self.patch, {}, self.root)
        self.assertEqual(result["status"], "clean")

    def test_conflict(self) -> None:
        self.target("changed\n")
        result = UPGRADE.classify_patch(RTBUILD, self.patch, {}, self.root)
        self.assertEqual(result["status"], "conflict")

    def test_obsolete(self) -> None:
        result = UPGRADE.classify_patch(RTBUILD, self.patch, {}, self.root)
        self.assertEqual(result["status"], "obsolete")

    def test_upstream_absorbed(self) -> None:
        self.target("new\n")
        pin = {self.relative: {"after": hashlib.sha256(b"new\n").hexdigest()}}
        result = UPGRADE.classify_patch(RTBUILD, self.patch, pin, self.root)
        self.assertEqual(result["status"], "upstream-absorbed")


class PlanHashTest(unittest.TestCase):
    def test_hash_is_stable_and_content_sensitive(self) -> None:
        plan = {"to": "0.2.3-alpha.4", "counts": {"clean": 1}}
        first = UPGRADE.plan_hash(plan)
        self.assertEqual(first, UPGRADE.plan_hash(dict(plan)))
        plan["counts"]["clean"] = 2
        self.assertNotEqual(first, UPGRADE.plan_hash(plan))


if __name__ == "__main__":
    unittest.main()
