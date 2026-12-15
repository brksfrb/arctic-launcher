"""A mixin that only exists on some Minecraft versions keeps its imports inside its version guard.

Every Fabric target compiles every source file after preprocessing. A file whose class is wrapped in
`//#if MC >= ...` but whose imports sit above the guard still imports on the versions that drop the class,
and fails there when an imported class does not exist yet (CommandConfirmMixin: ServerboundChatCommandPacket
on 1.13.2-1.18.2).
"""
from pathlib import Path
import re
import unittest


MIXINS = Path(__file__).resolve().parents[1] / "versions/fabric/src/main/java/com/arcticlauncher/mod/mixin"
# Hooks for the "Confirm Command Execution" screen, which exists from 1.21.6.
COMMAND_CONFIRM = ("CommandConfirmMixin.java", "ChatCommandClickMixin.java")
GUARD = re.compile(r"//#if MC >= (\d+)\.(\d+)(?:\.(\d+))?\s*$")


def unguarded_minecraft_imports(source):
    """Minecraft imports that come before the file's first version guard (all of them if there is none)."""
    found = []
    for line in source.splitlines():
        if line.startswith("//#if"):
            break
        if line.startswith("import net.minecraft."):
            found.append(line)
    return found


class GuardedImportsTest(unittest.TestCase):
    def test_finds_an_import_above_the_guard(self):
        source = "package a;\nimport net.minecraft.A;\n//#if MC >= 1.21.6\nclass B {}\n//#endif\n"
        self.assertEqual(["import net.minecraft.A;"], unguarded_minecraft_imports(source))
        guarded = "//#if MC >= 1.21.6\npackage a;\nimport net.minecraft.A;\nclass B {}\n//#endif\n"
        self.assertEqual([], unguarded_minecraft_imports(guarded))

    def test_command_confirm_mixins_are_guarded_as_a_whole(self):
        for name in COMMAND_CONFIRM:
            with self.subTest(file=name):
                source = (MIXINS / name).read_text(encoding="utf-8")
                lines = source.strip().splitlines()
                guard = GUARD.match(lines[0])
                self.assertTrue(guard, "the version guard is the first line")
                self.assertGreaterEqual(tuple(int(part or 0) for part in guard.groups()), (1, 21, 6))
                self.assertEqual("//#endif", lines[-1])
                self.assertEqual([], unguarded_minecraft_imports(source))


if __name__ == "__main__":
    unittest.main()
