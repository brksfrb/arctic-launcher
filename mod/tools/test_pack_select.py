import json
import lzma
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

MOD = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(MOD))
import build  # noqa: E402
import select_targets  # noqa: E402

TARGETS = json.loads((MOD / "targets.json").read_text(encoding="utf-8"))


class SelectTargets(unittest.TestCase):
    def test_shared_sources_build_only_the_two(self):
        self.assertEqual(select_targets.select(TARGETS, ["mod/versions/fabric/src/main/java/A.java"]), "26.2 1.8.9")

    def test_legacy_project_adds_its_targets(self):
        got = select_targets.select(TARGETS, ["mod/versions/legacy/src/X.java"]).split()
        self.assertEqual(set(got), {"26.2", "1.12.2", "1.11.2", "1.10.2", "1.9.4", "1.8.9", "1.7.10", "forge-1.8.9", "forge-1.7.10"})

    def test_build_changes_select_all(self):
        self.assertEqual(select_targets.select(TARGETS, ["mod/build.py"]), "all")
        self.assertEqual(select_targets.select(TARGETS, ["mod/targets.json"]), "all")
        self.assertEqual(build.select(TARGETS, ["26.4"]), {"26.4"})

    def test_forge_changes_select_forge(self):
        self.assertEqual(select_targets.select(TARGETS, ["mod/forge/build_forge.py"]), "26.2 1.8.9 1.7.10 forge-1.8.9 forge-1.7.10")

    def test_unknown_version_is_an_error(self):
        with self.assertRaises(SystemExit):
            build.select(TARGETS, ["1.8.99"])
        self.assertEqual(build.select(TARGETS, ["1.8.9", "forge-1.8.9"]), {"1.8.9", "forge-1.8.9"})
        self.assertEqual(build.select(TARGETS, ["forge-1.7.10"]), {"forge-1.7.10"})


class Args(unittest.TestCase):
    def run_main(self, *argv):
        old = sys.argv
        sys.argv = ["build.py", *argv]
        try:
            with self.assertRaises(SystemExit) as e:
                build.main()
        finally:
            sys.argv = old
        return str(e.exception)

    def test_versions_rejects_positional_and_pack(self):
        self.assertIn("positional", self.run_main("--versions", "1.8.9", "26.2"))
        self.assertIn("--pack", self.run_main("--versions", "1.8.9", "--pack"))

    def test_missing_option_value_is_a_usage_error(self):
        self.assertIn("--versions needs a value", self.run_main("--versions"))
        self.assertIn("--base-pack needs a value", self.run_main("--base-pack"))
        self.assertIn("--versions needs a value", self.run_main("--versions", "--pack"))

    def test_base_pack_without_versions_is_rejected(self):
        self.assertIn("--base-pack only makes sense with --versions", self.run_main("--base-pack", "x.pack", "--pack"))


class FillFromBase(unittest.TestCase):
    def test_unbuilt_targets_come_from_the_base_pack(self):
        old_dist, old_pack = build.DIST, build.PACK
        targets = [{"build": "a"}, {"build": "b"}]
        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            build.DIST, build.PACK = dist, dist / "out.pack"
            try:
                def jar(name, text):
                    with zipfile.ZipFile(dist / f"arctic-mod-{name}.jar", "w") as z:
                        z.writestr("dir/", "")
                        z.writestr("f.txt", text)
                jar("a", "old a"), jar("b", "old b")
                for forge in ("1.8.9", "1.7.10"):
                    with zipfile.ZipFile(dist / f"arctic-forge-{forge}.jar", "w") as z:
                        z.writestr("f.txt", f"forge {forge}")
                build.pack(targets)
                base = build.PACK.read_bytes()
                jar("a", "new a"), jar("b", "stale b")  # b is lying around in dist but not built now
                build.pack(targets, {"a"}, base)
                got = build.read_pack(build.PACK.read_bytes())
            finally:
                build.DIST, build.PACK = old_dist, old_pack
        self.assertEqual(set(got), {"a", "b", "forge-1.8.9", "forge-1.7.10"})
        self.assertEqual(dict(got["forge-1.7.10"])["f.txt"], b"forge 1.7.10")
        self.assertEqual(dict(got["a"])["f.txt"], b"new a")
        self.assertEqual(dict(got["b"])["f.txt"], b"old b")
        self.assertIsNone(dict(got["b"])["dir/"])

    def test_target_missing_from_the_base_pack_is_an_error(self):
        old_dist, old_pack = build.DIST, build.PACK
        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            build.DIST, build.PACK = dist, dist / "out.pack"
            try:
                with zipfile.ZipFile(dist / "arctic-mod-a.jar", "w") as z:
                    z.writestr("f.txt", "a")
                build.pack([{"build": "a"}])
                base = build.PACK.read_bytes()
                with self.assertRaises(SystemExit) as e:
                    build.pack([{"build": "a"}, {"build": "b"}], {"a"}, base)
            finally:
                build.DIST, build.PACK = old_dist, old_pack
        self.assertIn("b is neither built nor in the base pack", str(e.exception))


if __name__ == "__main__":
    unittest.main()
