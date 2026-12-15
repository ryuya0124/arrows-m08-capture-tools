"""端末に接続せず、一時ディレクトリの疑似 proc と APEX で判定を検証する。"""

from pathlib import Path
import subprocess
import tempfile
import unittest

PROBE = Path(__file__).resolve().parents[1] / "app/src/main/assets/vector-probe.sh"


class VectorProbeTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.process = self.root / "proc/84"
        self.wrapper = self.root / "data/adb/modules/zygisk_vector/bin/dex2oat64"
        self.stock = self.root / "apex/com.android.art@3601/bin/dex2oat64"
        self.alias = self.root / "apex/com.android.art/bin/dex2oat64"
        self.boot = self.root / "proc/sys/kernel/random/boot_id"
        for path in (self.wrapper, self.stock, self.alias, self.boot):
            path.parent.mkdir(parents=True)
        self.boot.write_text("12345678-abcd-4321-a111-123456789abc")
        self.wrapper.write_bytes(b"wrapper")
        self.stock.write_bytes(b"stock")
        self.alias.symlink_to(self.wrapper)
        (self.process / "fd").mkdir(parents=True)
        (self.process / "fdinfo").mkdir()
        (self.process / "stat").write_text("84 (vectord) S " + "0 " * 18 + "42 0")
        self.bind(195, self.stock)
        # Android とホストのコマンドオプションの差だけを吸収する。
        helper = self.root / "helper"
        helper.write_text("""#!/usr/bin/env python3
import hashlib, os, sys
p = sys.argv[-1]
if sys.argv[1] == "stat":
    s = os.stat(p)
    print(f"{s.st_dev}:{s.st_ino}:{s.st_size}")
else:
    print(hashlib.sha256(open(p, "rb").read()).hexdigest(), p)
""")
        helper.chmod(0o700)
        self.script = """
id() { echo 0; }
pidof() { echo 84; }
getprop() {
    case "$1" in
        *.start_count) echo 2 ;;
        *.start_elapsed) echo 700 ;;
    esac
}
stat() { ./helper stat "$@"; }
sha256sum() { ./helper sha "$@"; }
""" + PROBE.read_text().replace("/proc/", "./proc/").replace(
            "/apex/", "./apex/").replace("/data/adb", "./data/adb")

    def bind(self, number, source):
        path = self.process / "fd" / str(number)
        path.unlink(missing_ok=True)
        path.symlink_to(source)
        (self.process / "fdinfo" / str(number)).write_text("pos: 0\nmnt_id:\t363\n")

    def check(self, code, state, script=None):
        run = subprocess.run(["/bin/sh"], input=script or self.script, cwd=self.root,
                             text=True, capture_output=True, timeout=10)
        self.assertEqual(run.returncode, code, (run.stdout, run.stderr))
        self.assertTrue(run.stdout.startswith(state + " "), run.stdout)
        return run.stdout

    def test_versioned_stock_and_dynamic_fd(self):
        self.assertIn(" 84 42 2 700 195 363 ", self.check(0, "HEALTHY"))

    def test_wrapper_among_multiple_fds_and_latch(self):
        self.bind(217, self.alias)
        self.check(2, "CONTAMINATED")
        self.bind(217, self.stock)
        (self.process / "stat").write_text("84 (vectord) S " + "0 " * 18 + "43 0")
        self.assertIn("latched", self.check(2, "CONTAMINATED"))
        self.boot.write_text("12345678-abcd-4321-a111-123456789abd")
        self.check(0, "HEALTHY")

    def test_legacy_marker_with_different_pid(self):
        guard = self.root / "data/adb/arrowscapture-guard"
        guard.mkdir()
        (guard / (self.boot.read_text() + "-85-21")).touch()
        self.assertIn("latched", self.check(2, "CONTAMINATED"))

    def test_identical_bytes_on_different_inode_are_not_stock(self):
        self.alias.unlink()
        self.alias.write_bytes(self.stock.read_bytes())
        self.bind(195, self.alias)
        self.check(1, "UNKNOWN")

    def test_generation_or_descriptor_changed_during_hash(self):
        for command in ("echo '84 (vectord) S " + "0 " * 18 + "43 0' > proc/84/stat",
                        "echo 'mnt_id: 364' > proc/84/fdinfo/195",
                        "echo 11111111-2222-3333-4444-555555555555 > proc/sys/kernel/random/boot_id"):
            with self.subTest(command=command):
                old = {path: path.read_bytes() for path in
                       (self.process / "stat", self.process / "fdinfo/195", self.boot)}
                self.check(1, "UNKNOWN", self.script.replace("./helper sha", command + "; ./helper sha"))
                for path, data in old.items():
                    path.write_bytes(data)

    def test_pid_changed_during_hash(self):
        (self.root / "pid").write_text("84")
        (self.root / "proc/85").symlink_to(self.process)
        moved = self.script.replace("pidof() { echo 84;", "pidof() { cat pid;")
        self.check(1, "UNKNOWN", moved.replace("./helper sha", "echo 85 > pid; ./helper sha"))

    def test_missing_or_unreadable(self):
        self.check(1, "UNKNOWN", self.script.replace("id() { echo 0;", "id() { echo 2000;"))
        self.check(1, "UNKNOWN", self.script.replace("pidof() { echo 84;", "pidof() { echo 84 85;"))
        (self.process / "fdinfo/195").unlink()
        self.check(1, "UNKNOWN")
        (self.process / "fd/195").unlink()
        self.check(1, "UNKNOWN")


if __name__ == "__main__":
    unittest.main()
