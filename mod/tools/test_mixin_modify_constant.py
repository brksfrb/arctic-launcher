"""Regression coverage for mixcheck's @ModifyConstant check (LoadingFadeMixin on 26.4)."""
import importlib.util
from pathlib import Path
import unittest


MOD = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("mixcheck", MOD / "versions/fabric/mixcheck.py")
mixcheck = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mixcheck)

CLS = "net.minecraft.client.gui.screens.LoadingOverlay"
# javap -p -c of 26.4's LoadingOverlay, trimmed: the fade's 1000 ms moved from extractRenderState into fadeOutAnim().
CODE = """  private float fadeOutAnim();
    Code:
        11: invokestatic  #102                // Method net/minecraft/util/Util.getMillis:()J
        19: l2f
        20: ldc           #150                // float 1000.0f
        22: fdiv
        26: ldc           #151                // float -1.0f
        28: freturn

  public void extractRenderState(net.minecraft.client.gui.GuiGraphicsExtractor);
    Code:
        24: fconst_1
        26: bipush        12
        85: ldc           #204                // float 255.0f
        90: ldc           #205                // String loading
"""


class ModifyConstantTest(unittest.TestCase):
    def setUp(self):
        self.jar = mixcheck.Jar("unused")
        self.jar.code_cache[CLS] = CODE

    def problems(self, method, constant):
        annotation = f'method = "{method}", constant = @Constant({constant}), require = 0'
        return mixcheck.constant_problems(self.jar, CLS, method, annotation)

    def test_the_moved_fade_constant_is_reported(self):
        self.assertTrue(self.problems("extractRenderState", "floatValue = 1000.0F"))
        self.assertFalse(self.problems("fadeOutAnim", "floatValue = 1000.0F"))

    def test_short_opcodes_and_other_kinds(self):
        self.assertFalse(self.problems("extractRenderState", "floatValue = 1.0F"))
        self.assertFalse(self.problems("extractRenderState", "intValue = 12"))
        self.assertTrue(self.problems("extractRenderState", "intValue = 13"))
        self.assertFalse(self.problems("extractRenderState", 'stringValue = "loading"'))
        self.assertFalse(self.problems("fadeOutAnim", "floatValue = -1.0F"))

    def test_an_unknown_method_is_left_to_the_member_check(self):
        self.assertFalse(self.problems("render", "floatValue = 1000.0F"))


if __name__ == "__main__":
    unittest.main()
