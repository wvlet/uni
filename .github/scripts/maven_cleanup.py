#!/usr/bin/env python3
"""Remove old Uni versions from the wvlet Maven repository. See design/releasing.md for the policy.

  maven_cleanup.py REPO --days N --keep-file FILE [--delete]

REPO is an `s3://bucket/prefix` URL or a local directory, as in maven_repo.py. Without --delete it
only reports what it would remove. Only versions under org/wvlet/uni are ever removed. A version is
kept when any of these holds:

  - it was uploaded in the last N days
  - it is the last version of its milestone (2026.3.x), or the newest one of some artifact
  - it is listed in FILE
  - the POM of another project in REPO, or of a kept Uni version, depends on it
"""

import argparse
import json
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path

from maven_repo import REMOVED, version_key, write_metadata

GROUP_ID = "org.wvlet.uni"
GROUP = "org/wvlet/uni"
ORG = "org/wvlet"
VERSION = re.compile(r"\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?")


class S3Repo:
    def __init__(self, url: str):
        self.url = url.rstrip("/")
        self.bucket, _, self.prefix = self.url.removeprefix("s3://").partition("/")

    def files(self, rel: str):
        """Yield (path relative to the repository, size, upload time) of every file under rel."""
        base = f"{self.prefix}/" if self.prefix else ""
        out = self._aws("s3api", "list-objects-v2", "--bucket", self.bucket,
                        "--prefix", f"{base}{rel}/", "--output", "json")
        for o in json.loads(out or "{}").get("Contents") or []:
            modified = datetime.fromisoformat(o["LastModified"].replace("Z", "+00:00"))
            yield o["Key"].removeprefix(base), o["Size"], modified

    def download_poms(self, rel: str, out: Path):
        self._aws("s3", "cp", f"{self.url}/{rel}/", str(out), "--recursive", "--only-show-errors",
                  "--exclude", "*", "--include", "*.pom")

    def upload(self, src: Path):
        self._aws("s3", "cp", str(src), f"{self.url}/", "--recursive", "--only-show-errors",
                  "--cache-control", "no-cache")

    def remove_dir(self, rel: str):
        self._aws("s3", "rm", f"{self.url}/{rel}/", "--recursive", "--only-show-errors")

    @staticmethod
    def _aws(*args) -> str:
        out = subprocess.run(["aws", *args], capture_output=True, text=True)
        if out.returncode != 0:
            sys.exit(f"aws {' '.join(args[:2])} failed: {out.stderr}")
        return out.stdout


class LocalRepo:
    def __init__(self, root: str):
        self.root = Path(root)

    def files(self, rel: str):
        for f in sorted((self.root / rel).rglob("*")):
            if f.is_file():
                st = f.stat()
                modified = datetime.fromtimestamp(st.st_mtime, timezone.utc)
                yield f.relative_to(self.root).as_posix(), st.st_size, modified

    def download_poms(self, rel: str, out: Path):
        for f in (self.root / rel).rglob("*.pom"):
            target = out / f.relative_to(self.root / rel)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(f, target)

    def upload(self, src: Path):
        shutil.copytree(src, self.root, dirs_exist_ok=True)

    def remove_dir(self, rel: str):
        shutil.rmtree(self.root / rel)


class Published:
    """The Uni versions a repository holds."""

    def __init__(self, repo):
        self.artifacts = defaultdict(set)  # version -> artifact ids
        self.size = defaultdict(int)
        self.uploaded = {}
        for path, size, modified in repo.files(GROUP):
            parts = path.removeprefix(f"{GROUP}/").split("/")
            if len(parts) != 3 or not VERSION.fullmatch(parts[1]):
                continue
            artifact, version, _ = parts
            self.artifacts[version].add(artifact)
            self.size[version] += size
            self.uploaded[version] = max(modified, self.uploaded.get(version, modified))

    def versions_of(self, artifact: str):
        return [v for v, artifacts in self.artifacts.items() if artifact in artifacts]


def uni_dependencies(pom: Path):
    """The Uni versions a POM depends on."""
    return {
        (dep.findtext("{*}version") or "").strip()
        for dep in ET.parse(pom).iterfind(".//{*}dependency")
        if (dep.findtext("{*}groupId") or "").strip() == GROUP_ID
    }


def read_keep_file(path: Path):
    lines = (line.partition("#")[0].strip() for line in path.read_text().splitlines())
    versions = {line for line in lines if line}
    invalid = [v for v in versions if not VERSION.fullmatch(v)]
    if invalid:
        sys.exit(f"Not a version in {path}: {', '.join(sorted(invalid))}")
    return versions


def kept_versions(published: Published, poms: Path, pinned, cutoff: datetime):
    """Map each version to keep to the reason."""
    keep = {}

    def add(version, reason):
        if version in published.artifacts:
            keep.setdefault(version, reason)

    milestones = defaultdict(list)
    for v in published.artifacts:
        milestones[tuple(v.split(".")[:2])].append(v)
    for versions in milestones.values():
        add(max(versions, key=version_key), "last of its milestone")
    for artifact in set().union(*published.artifacts.values()):
        add(max(published.versions_of(artifact), key=version_key), f"newest {artifact}")
    for v in pinned:
        add(v, "pinned")

    uni_deps = defaultdict(set)
    other_projects = 0
    for pom in sorted(poms.rglob("*.pom")):
        rel = pom.relative_to(poms)
        if rel.parts[0] == "uni":
            uni_deps[pom.parent.name] |= uni_dependencies(pom)
        else:
            other_projects += 1
            for v in uni_dependencies(pom):
                add(v, f"used by {pom.stem}")
    # Wvlet is published here, so finding no other project means the listing went wrong
    if other_projects == 0:
        sys.exit(f"Found no POM of another project under {ORG}, refusing to choose versions")

    for v, uploaded in published.uploaded.items():
        if uploaded >= cutoff:
            add(v, "recent")

    pending = list(keep)
    while pending:
        v = pending.pop()
        for dep in uni_deps[v]:
            if dep in published.artifacts and dep not in keep:
                keep[dep] = f"used by uni {v}"
                pending.append(dep)
    return keep


def upload_metadata(repo, published: Published, artifacts, removed):
    with tempfile.TemporaryDirectory() as tmp:
        for artifact in artifacts:
            versions = [v for v in published.versions_of(artifact) if v not in removed]
            write_metadata(Path(tmp) / GROUP / artifact, GROUP_ID, artifact, versions)
        repo.upload(Path(tmp))


def remove(repo, published: Published, versions):
    artifacts = sorted(set().union(*(published.artifacts[v] for v in versions)))
    # The markers go first, so that a version is never gone without one
    with tempfile.TemporaryDirectory() as tmp:
        for v in versions:
            marker = Path(tmp) / REMOVED / GROUP / v
            marker.parent.mkdir(parents=True, exist_ok=True)
            marker.touch()
        repo.upload(Path(tmp))
    upload_metadata(repo, published, artifacts, versions)
    dirs = [f"{GROUP}/{a}/{v}" for v in versions for a in sorted(published.artifacts[v])]
    with ThreadPoolExecutor(8) as pool:
        list(pool.map(repo.remove_dir, dirs))
    # A release that ran meanwhile may have listed the removed versions, or be missing above
    upload_metadata(repo, Published(repo), artifacts, set())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("repo")
    parser.add_argument("--days", type=int, required=True)
    parser.add_argument("--keep-file", type=Path, required=True)
    parser.add_argument("--delete", action="store_true")
    args = parser.parse_args()
    if args.days < 1:
        parser.error("--days must be positive")

    repo = S3Repo(args.repo) if args.repo.startswith("s3://") else LocalRepo(args.repo)
    pinned = read_keep_file(args.keep_file)
    published = Published(repo)
    if not published.artifacts:
        sys.exit(f"Found no version under {GROUP}")
    unknown = pinned - published.artifacts.keys()
    if unknown:
        sys.exit(f"In {args.keep_file} but not published: {', '.join(sorted(unknown))}")
    with tempfile.TemporaryDirectory() as tmp:
        repo.download_poms(ORG, Path(tmp))
        cutoff = datetime.now(timezone.utc) - timedelta(days=args.days)
        keep = kept_versions(published, Path(tmp), pinned, cutoff)

    old = [v for v in sorted(published.artifacts, key=version_key) if v not in keep]

    def mb(versions):
        return f"{sum(published.size[v] for v in versions) / 1e6:,.0f} MB"

    print("## Uni versions on the wvlet Maven repository\n")
    print(f"{len(published.artifacts)} versions, {mb(published.artifacts)}. "
          f"{'Removing' if args.delete else 'Dry run: would remove'} {len(old)} versions, {mb(old)}.\n")
    print("| Version | Uploaded | Size | Decision |\n| --- | --- | ---: | --- |")
    for v in sorted(published.artifacts, key=version_key):
        decision = f"keep: {keep[v]}" if v in keep else "**remove**"
        print(f"| {v} | {published.uploaded[v]:%Y-%m-%d} | {mb([v])} | {decision} |")
    sys.stdout.flush()
    if args.delete and old:
        remove(repo, published, old)
        print(f"\nRemoved {len(old)} versions.")


if __name__ == "__main__":
    main()
