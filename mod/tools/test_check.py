"""Exercise the CI cache fallback without launching Gradle or contacting a repository."""
import os
import sys
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest.mock import call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check  # noqa: E402


@patch.dict(os.environ, GITHUB_ACTIONS="true", ARCTIC_GRADLE_WARM_CACHE="true")
class GradleCache(unittest.TestCase):
    @patch.object(check, "run_gradle")
    def test_loom_manifest_miss_retries_online(self, run):
        url = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
        cmd = ["gradlew", "compileJava", "-Pminecraft_version=26.4"]
        failure = f"Failed to download {url} after 3 attempts: Unable to download {url} in offline mode"
        run.side_effect = [CompletedProcess(cmd, 1, failure), CompletedProcess(cmd, 0, "")]
        self.assertEqual(check.gradle(cmd).returncode, 0)
        self.assertEqual(run.call_args_list, [call([*cmd, "--offline"]), call(cmd)])

    def test_download_error_formats(self):
        for line in ("Failed download after 3 attempts",
                     "Failed to download https://example.org/client.jar after 3 attempts",
                     "Unable to download https://example.org/client.jar in offline mode"):
            self.assertRegex(line, check.OFFLINE_CACHE_MISS)

    @patch.object(check, "run_gradle")
    def test_compile_error_does_not_retry(self, run):
        run.return_value = CompletedProcess([], 1, "error: cannot find symbol")
        self.assertEqual(check.gradle(["gradlew"]).returncode, 1)
        run.assert_called_once_with(["gradlew", "--offline"])

    @patch.object(check, "run_gradle")
    def test_explicit_offline_never_uses_network(self, run):
        cmd = ["gradlew", "--offline"]
        run.return_value = CompletedProcess(cmd, 1, "Unable to download https://example.org/jar in offline mode")
        self.assertEqual(check.gradle(cmd).returncode, 1)
        run.assert_called_once_with(cmd)
