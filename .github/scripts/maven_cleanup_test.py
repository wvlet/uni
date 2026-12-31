#!/usr/bin/env python3
"""Tests maven_cleanup.py on a local repository."""

import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).parent
UNI = "org/wvlet/uni"
OLD = 100


def run(script, *args):
    return subprocess.run(
        [sys.executable, str(SCRIPTS / script), *map(str, args)], capture_output=True, text=True
    )


def add(root: Path, path: str, version: str, age_days: int = OLD, uses=(), size: int = 3):
    group, artifact = path.rsplit("/", 1)
    deps = "".join(
        f"<dependency><groupId>org.wvlet.uni</groupId><artifactId>uni_3</artifactId>"
        f"<version>{v}</version></dependency>"
        for v in uses
    )
    d = root / group / artifact / version
    d.mkdir(parents=True)
    pom = d / f"{artifact}-{version}.pom"
    pom.write_text(
        f'<project xmlns="http://maven.apache.org/POM/4.0.0"><version>{version}</version>'
        f"<dependencies>{deps}</dependencies></project>"
    )
    jar = d / f"{artifact}-{version}.jar"
    jar.write_bytes(b"x" * size)
    for f in (pom, jar):
        os.utime(f, (time.time() - age_days * 86400,) * 2)


class MavenCleanupTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.repo = self.tmp / "repo"
        self.central = self.tmp / "central"
        self.keep_file = self.tmp / "keep.txt"
        self.keep_file.write_text("2026.3.3  # someone\n")
        for v in ("2026.3.1", "2026.3.2", "2026.3.3", "2026.3.4", "2026.3.5", "2026.3.10"):
            add(self.repo, f"{UNI}/uni_3", v)
        add(self.repo, f"{UNI}/sbt-uni_3", "2026.3.1")
        # A kept version uses another version
        add(self.repo, f"{UNI}/sbt-uni_3", "2026.3.10", uses=["2026.3.5"])
        add(self.repo, f"{UNI}/uni_3", "2026.4.0", age_days=10)
        add(self.repo, f"{UNI}/uni_3", "2026.4.1", age_days=1)
        add(self.repo, "org/wvlet/lang/wvlet-lang_3", "2026.12.0", uses=["2026.3.4"])

    def cleanup(self, *args, max_gb=1):
        return run(
            "maven_cleanup.py", self.repo, "--days", 60, "--min-days", 30, "--max-gb", max_gb,
            "--keep-file", self.keep_file, "--central", self.central, *args,
        )

    def files(self):
        return {f.relative_to(self.repo).as_posix() for f in self.repo.rglob("*") if f.is_file()}

    def versions(self, artifact, group=UNI):
        return {d.name for d in (self.repo / group / artifact).iterdir() if d.is_dir()}

    def test_dry_run_changes_nothing(self):
        before = self.files()
        out = self.cleanup()
        self.assertEqual(out.returncode, 0, out.stderr)
        self.assertIn("would remove 2 versions", out.stdout)
        self.assertEqual(self.files(), before)

    def test_delete(self):
        lang = {f for f in self.files() if f.startswith("org/wvlet/lang/")}
        out = self.cleanup("--delete")
        self.assertEqual(out.returncode, 0, out.stderr)
        kept = {"2026.3.3", "2026.3.4", "2026.3.5", "2026.3.10", "2026.4.0", "2026.4.1"}
        self.assertEqual(self.versions("uni_3"), kept)
        self.assertEqual(self.versions("sbt-uni_3"), {"2026.3.10"})
        self.assertEqual({f for f in self.files() if f.startswith("org/wvlet/lang/")}, lang)
        metadata = (self.repo / UNI / "uni_3/maven-metadata.xml").read_text()
        self.assertNotIn("<version>2026.3.2</version>", metadata)
        self.assertIn("<release>2026.4.1</release>", metadata)
        self.assertIn("would remove 0 versions", self.cleanup().stdout)

    def test_removed_version_cannot_be_published_again(self):
        self.cleanup("--delete")
        for version, code in (("2026.3.2", 1), ("2026.3.3", 1), ("2026.4.2", 0)):
            staging = self.tmp / f"staging-{version}"
            add(staging, f"{UNI}/uni_3", version)
            self.assertEqual(run("maven_repo.py", "check", staging, self.repo).returncode, code, version)

    def test_remove_versions_on_central(self):
        lang = "org/wvlet/lang/wvlet-lang_3"
        add(self.repo, lang, "2026.12.1", age_days=5)
        add(self.repo, lang, "2026.12.2", age_days=1)
        for v in ("2026.12.1", "2026.12.2"):
            add(self.central, lang, v)
        # Recent, pinned, and the newest one
        for v in ("2026.4.0", "2026.3.3", "2026.4.1"):
            add(self.central, f"{UNI}/uni_3", v)
        # Central lacks sbt-uni_3 of this version, and has another file for the next one
        add(self.central, f"{UNI}/uni_3", "2026.3.10")
        add(self.central, f"{UNI}/uni_3", "2026.3.4", size=4)
        for _ in range(2):  # a pinned version that was removed is not an error
            out = self.cleanup("--delete")
            self.assertEqual(out.returncode, 0, out.stderr)
        self.assertEqual(self.versions("uni_3"), {"2026.3.4", "2026.3.5", "2026.3.10", "2026.4.1"})
        self.assertEqual(self.versions("wvlet-lang_3", "org/wvlet/lang"), {"2026.12.0", "2026.12.2"})
        metadata = (self.repo / lang / "maven-metadata.xml").read_text()
        self.assertIn("<groupId>org.wvlet.lang</groupId>", metadata)
        self.assertNotIn("<version>2026.12.1</version>", metadata)

    def test_shorten_retention_over_the_limit(self):
        for v, age in (("2026.5.0", 50), ("2026.5.1", 40), ("2026.5.2", 20), ("2026.5.3", 5)):
            add(self.repo, f"{UNI}/uni_3", v, age_days=age, size=1_000_000)
        self.assertIn("Uni retention: 60 days", self.cleanup(max_gb=0.0041).stdout)
        out = self.cleanup("--delete", max_gb=0.0031)
        self.assertEqual(out.returncode, 0, out.stderr)
        self.assertLessEqual({"2026.5.1", "2026.5.2", "2026.5.3"}, self.versions("uni_3"))
        self.assertNotIn("2026.5.0", self.versions("uni_3"))
        # Fails when it can't get below the limit, and keeps the versions newer than 30 days
        out = self.cleanup("--delete", max_gb=0.001)
        self.assertIn("over the limit", out.stderr)
        self.assertNotEqual(out.returncode, 0)
        self.assertNotIn("2026.5.1", self.versions("uni_3"))
        self.assertIn("2026.5.2", self.versions("uni_3"))

    def test_refuse_unknown_pinned_version(self):
        self.keep_file.write_text("2026.3.33\n")
        self.assertIn("not published: 2026.3.33", self.cleanup("--delete").stderr)

    def test_refuse_without_other_projects(self):
        (self.repo / "org/wvlet/lang").rename(self.tmp / "lang")
        before = self.files()
        self.assertNotEqual(self.cleanup("--delete").returncode, 0)
        self.assertEqual(self.files(), before)


if __name__ == "__main__":
    unittest.main()
