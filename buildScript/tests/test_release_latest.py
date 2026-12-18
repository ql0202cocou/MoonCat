import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "buildScript/lib/release_latest.sh"


class ReleaseLatestTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="release-latest-test-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        # 只替换 gh 这一个网络边界：按 settings.json 回答 releases/latest，并记下每次调用的参数。
        # 失败时与真实 gh 一样：stdout 带出错误 JSON，stderr 是「gh: <原因> (HTTP <状态码>)」，退出码 1
        gh = self.bin / "gh"
        gh.write_text(f"#!{sys.executable}\n" + '''
import json
import os
from pathlib import Path
import sys

root = Path(os.environ["RELEASE_LATEST_TEST_ROOT"])
settings = json.loads((root / "settings.json").read_text())
with (root / "calls.jsonl").open("a") as log:
    log.write(json.dumps(sys.argv[1:]) + "\\n")
if sys.argv[1:] != ["api", "repos/owner/repo/releases/latest", "--jq", ".tag_name"]:
    raise SystemExit("unexpected gh call: " + repr(sys.argv[1:]))
status = settings["status"]
if status == 200:
    print(settings["latest"])
    raise SystemExit(0)
reason = {404: "Not Found", 403: "Forbidden", 502: "Bad Gateway"}.get(status, "Error")
print(json.dumps({"message": reason, "status": str(status)}), end="")
print(f"gh: {reason} (HTTP {status})", file=sys.stderr)
raise SystemExit(1)
''')
        gh.chmod(0o755)

    def run_script(self, tag, prerelease="", status=200, latest=""):
        (self.root / "settings.json").write_text(json.dumps({"status": status, "latest": latest}))
        env = {
            "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
            "RELEASE_LATEST_TEST_ROOT": str(self.root),
            "GH_REPO": "owner/repo",
        }
        return subprocess.run(
            ["bash", str(SCRIPT), tag, prerelease],
            env=env, capture_output=True, text=True, timeout=15,
        )

    def calls(self):
        log = self.root / "calls.jsonl"
        return log.read_text().splitlines() if log.exists() else []

    def assert_flags(self, result, *flags):
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(list(flags), result.stdout.splitlines())

    def test_first_release_is_latest(self):
        # 只有 404（确实还没有正式 release）才按首发处理
        self.assert_flags(self.run_script("1.9.5", status=404), "--latest=true")

    def test_rerun_of_older_release_keeps_current_latest(self):
        self.assert_flags(self.run_script("1.9.3", latest="1.9.4"), "--latest=false")

    def test_rerun_of_current_release_stays_latest(self):
        self.assert_flags(self.run_script("1.9.4", latest="1.9.4"), "--latest=true")

    def test_newer_release_becomes_latest(self):
        self.assert_flags(self.run_script("1.9.5", latest="1.9.4"), "--latest=true")
        self.assert_flags(self.run_script("1.10.0", latest="1.9.10"), "--latest=true")

    def test_prerelease_never_queries_or_takes_latest(self):
        self.assert_flags(self.run_script("1.9.5-a5", "y", status=502), "--latest=false", "--prerelease")
        self.assertEqual([], self.calls())

    def test_query_failure_aborts_instead_of_taking_latest(self):
        for status in (403, 502):
            with self.subTest(status=status):
                result = self.run_script("1.9.3", status=status)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", result.stdout)
                self.assertIn(f"HTTP {status}", result.stderr)
                self.assertIn("aborting", result.stderr)


if __name__ == "__main__":
    unittest.main()
