import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "buildScript/lib/replace-assets.sh"


# replace-assets.sh 的锁：锁目录还没写 pid（刚建好，或持有者在那一刻被杀）、持有者已退出、
# 刚建好的锁随后写进了仍在运行的持有者。只用真实的 bash 与进程，不替换任何命令
class ReplaceAssetsLockTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="replace-assets-test-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.source = self.root / "source"
        self.source.mkdir()
        (self.source / "geoip.db").write_text("new")
        self.parent = self.root / "assets"
        self.parent.mkdir()
        self.destination = self.parent / "sing-box"
        self.destination.mkdir()
        (self.destination / "geoip.db").write_text("old")
        self.lock = self.parent / ".asset-replacement.lock"

    def start(self, grace=1):
        env = dict(os.environ, REPLACE_ASSETS_NO_OWNER_GRACE=str(grace))
        return subprocess.Popen(
            ["bash", str(SCRIPT), str(self.source), str(self.destination)],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )

    def finish(self, process, timeout=20):
        out, err = process.communicate(timeout=timeout)
        self.assertEqual(0, process.returncode, err)
        self.assertEqual("new", (self.destination / "geoip.db").read_text())
        self.assertFalse(self.lock.exists())
        self.assertEqual([], [p.name for p in self.parent.iterdir() if p.name.startswith(".asset-replacement")])

    def dead_pid(self):
        process = subprocess.Popen(["true"])
        process.wait()
        return process.pid

    def test_lock_without_owner_is_reclaimed_after_grace(self):
        # 修复前：set -e 下读不到 pid 直接退出 1，之后每次构建都一样
        self.lock.mkdir()
        self.finish(self.start(grace=1))

    def test_lock_of_exited_owner_is_reclaimed(self):
        self.lock.mkdir()
        (self.lock / "pid").write_text(f"{self.dead_pid()}\n")
        self.finish(self.start())

    def test_new_lock_that_gets_a_live_owner_is_respected(self):
        # 锁目录先没有 pid，随后写进一个还在运行的持有者：等待者不能把它当失效锁删掉，
        # 持有者退出之后才接手
        self.lock.mkdir()
        holder = subprocess.Popen(["sleep", "60"])
        self.addCleanup(holder.kill)
        waiter = self.start(grace=3)
        time.sleep(1)
        (self.lock / "pid").write_text(f"{holder.pid}\n")
        time.sleep(4)
        self.assertIsNone(waiter.poll(), "the waiter must keep waiting for a live owner")
        self.assertEqual(f"{holder.pid}\n", (self.lock / "pid").read_text())
        self.assertEqual("old", (self.destination / "geoip.db").read_text())
        holder.kill()
        holder.wait()
        self.finish(waiter)


if __name__ == "__main__":
    unittest.main()
