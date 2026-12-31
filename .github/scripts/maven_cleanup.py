#!/usr/bin/env python3
"""Keep the wvlet Maven repository small. See design/releasing.md for the policy.

  maven_cleanup.py REPO --days N --min-days M --max-gb G --keep-file FILE [--delete]

REPO is an `s3://bucket/prefix` URL or a local directory, as in maven_repo.py. Without --delete it
only reports what it would remove.

A Uni or Wvlet version is removed when Maven Central has all of its files, except the newest version
of each artifact. Other Wvlet versions stay. Another Uni version stays when any of these holds:

  - it was uploaded in the last N days, or fewer (down to M) while REPO is larger than G gigabytes
  - it is the last version of its milestone (2026.3.x), or the newest one of some artifact
  - it is listed in FILE
  - the POM of another project in REPO, or of a kept Uni version, depends on it

It fails when REPO is still larger than G gigabytes after that.
"""

import argparse
import json
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path

from maven_repo import REMOVED, has_file, version_key, write_metadata

ORG = "org/wvlet"
UNI = f"{ORG}/uni"
WVLET = f"{ORG}/lang"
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

    def exists(self, path: str) -> bool:
        return has_file(self.url, path)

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

    def exists(self, path: str) -> bool:
        return has_file(str(self.root), path)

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
    """The versions of one group that a repository holds."""

    def __init__(self, group: str, files):
        self.group = group
        self.files = defaultdict(dict)  # version -> path -> size
        self.artifacts = defaultdict(set)  # version -> artifact ids
        self.size = defaultdict(int)
        self.uploaded = {}
        for path, size, modified in files:
            if not path.startswith(f"{group}/"):
                continue
            parts = path.removeprefix(f"{group}/").split("/")
            if len(parts) != 3 or not VERSION.fullmatch(parts[1]):
                continue
            artifact, version, _ = parts
            self.artifacts[version].add(artifact)
            self.files[version][path] = size
            self.size[version] += size
            self.uploaded[version] = max(modified, self.uploaded.get(version, modified))

    def versions_of(self, artifact: str):
        return [v for v, artifacts in self.artifacts.items() if artifact in artifacts]


def uni_dependencies(pom: Path):
    """The Uni versions a POM depends on."""
    return {
        (dep.findtext("{*}version") or "").strip()
        for dep in ET.parse(pom).iterfind(".//{*}dependency")
        if (dep.findtext("{*}groupId") or "").strip() == "org.wvlet.uni"
    }


def read_dependencies(poms: Path):
    """Uni version -> the Uni versions it uses, and Uni version -> another project that uses it."""
    by_uni, by_others = defaultdict(set), {}
    other_projects = 0
    for pom in sorted(poms.rglob("*.pom")):
        if pom.relative_to(poms).parts[0] == "uni":
            by_uni[pom.parent.name] |= uni_dependencies(pom)
        else:
            other_projects += 1
            for v in uni_dependencies(pom):
                by_others.setdefault(v, pom.stem)
    # Wvlet is published here, so finding no other project means the listing went wrong
    if other_projects == 0:
        sys.exit(f"Found no POM of another project under {ORG}, refusing to choose versions")
    return by_uni, by_others


def read_keep_file(path: Path):
    lines = (line.partition("#")[0].strip() for line in path.read_text().splitlines())
    versions = {line for line in lines if line}
    invalid = [v for v in versions if not VERSION.fullmatch(v)]
    if invalid:
        sys.exit(f"Not a version in {path}: {', '.join(sorted(invalid))}")
    return versions


class Central:
    """Maven Central, or a local directory in tests."""

    def __init__(self, url: str):
        self.url = url.rstrip("/")

    def size(self, path: str):
        """The size of a file, or None if it does not exist."""
        if not self.url.startswith("https://"):
            f = Path(self.url) / path
            return f.stat().st_size if f.exists() else None
        request = urllib.request.Request(
            f"{self.url}/{path}", method="HEAD", headers={"User-Agent": "maven-repo-cleanup"}
        )
        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=30) as response:
                    return int(response.headers["Content-Length"])
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    return None
                error = e
            except OSError as e:
                error = e
            time.sleep(2**attempt)
        sys.exit(f"Failed to read {self.url}/{path}: {error}")

    def has(self, published: Published, version: str) -> bool:
        """True if Central has every file of the version, with the same size."""
        # Checksums and signatures come with each file
        files = {
            path: size
            for path, size in published.files[version].items()
            if not path.endswith((".asc", ".md5", ".sha1", ".sha256", ".sha512"))
        }
        poms = [path for path in files if path.endswith(".pom")]
        if not poms or self.size(poms[0]) is None:
            return False
        with ThreadPoolExecutor(8) as pool:
            return list(pool.map(self.size, files)) == list(files.values())


def newest_versions(published: Published):
    """The newest version of each artifact, which its maven-metadata.xml always needs."""
    keep = {}
    for artifact in sorted(set().union(*published.artifacts.values())):
        newest = max(published.versions_of(artifact), key=version_key)
        keep.setdefault(newest, f"newest {artifact}")
    return keep


def kept_uni_versions(uni: Published, pinned, by_uni, by_others, cutoff: datetime):
    """Map each Uni version to keep to the reason."""
    keep = {}
    milestones = defaultdict(list)
    for v in uni.artifacts:
        milestones[tuple(v.split(".")[:2])].append(v)
    for versions in milestones.values():
        keep[max(versions, key=version_key)] = "last of its milestone"
    for v, reason in newest_versions(uni).items():
        keep.setdefault(v, reason)
    for v in uni.artifacts:
        if v in pinned:
            keep.setdefault(v, "pinned")
        if v in by_others:
            keep.setdefault(v, f"used by {by_others[v]}")
        if uni.uploaded[v] >= cutoff:
            keep.setdefault(v, "recent")

    pending = list(keep)
    while pending:
        v = pending.pop()
        for dep in by_uni[v]:
            if dep in uni.artifacts and dep not in keep:
                keep[dep] = f"used by uni {v}"
                pending.append(dep)
    return keep


def upload_metadata(repo, published: Published, artifacts, removed):
    with tempfile.TemporaryDirectory() as tmp:
        for artifact in artifacts:
            versions = [v for v in published.versions_of(artifact) if v not in removed]
            group_id = published.group.replace("/", ".")
            write_metadata(Path(tmp) / published.group / artifact, group_id, artifact, versions)
        repo.upload(Path(tmp))


def remove(repo, published: Published, versions):
    group = published.group
    artifacts = sorted(set().union(*(published.artifacts[v] for v in versions)))
    # The markers go first, so that a version is never gone without one
    with tempfile.TemporaryDirectory() as tmp:
        for v in versions:
            marker = Path(tmp) / REMOVED / group / v
            marker.parent.mkdir(parents=True, exist_ok=True)
            marker.touch()
        repo.upload(Path(tmp))
    upload_metadata(repo, published, artifacts, versions)
    dirs = [f"{group}/{a}/{v}" for v in versions for a in sorted(published.artifacts[v])]
    with ThreadPoolExecutor(8) as pool:
        list(pool.map(repo.remove_dir, dirs))
    # A release that ran meanwhile may have listed the removed versions, or be missing above
    upload_metadata(repo, Published(group, repo.files(group)), artifacts, set())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("repo")
    parser.add_argument("--days", type=int, required=True)
    parser.add_argument("--min-days", type=int, required=True)
    parser.add_argument("--max-gb", type=float, required=True)
    parser.add_argument("--keep-file", type=Path, required=True)
    parser.add_argument("--central", default="https://repo1.maven.org/maven2")
    parser.add_argument("--delete", action="store_true")
    args = parser.parse_args()
    if not 1 <= args.min_days <= args.days:
        parser.error("--min-days must be between 1 and --days")

    repo = S3Repo(args.repo) if args.repo.startswith("s3://") else LocalRepo(args.repo)
    files = list(repo.files("org"))
    total = sum(size for _, size, _ in files)
    uni, wvlet = Published(UNI, files), Published(WVLET, files)
    if not uni.artifacts:
        sys.exit(f"Found no version under {UNI}")
    pinned = read_keep_file(args.keep_file)
    with tempfile.TemporaryDirectory() as tmp:
        repo.download_poms(ORG, Path(tmp))
        by_uni, by_others = read_dependencies(Path(tmp))

    central = Central(args.central)
    on_central = {}
    for group in (uni, wvlet):
        newest = newest_versions(group) if group.artifacts else {}
        on_central[group] = {v for v in group.artifacts if v not in newest and central.has(group, v)}
    unknown = {v for v in pinned - uni.artifacts.keys() if not repo.exists(f"{REMOVED}/{UNI}/{v}")}
    if unknown:
        sys.exit(f"In {args.keep_file} but not published: {', '.join(sorted(unknown))}")

    # Shorten the retention one day at a time, down to --min-days, until the rest fits the limit
    now = datetime.now(timezone.utc)
    limit = args.max_gb * 1e9
    for days in range(args.days, args.min_days - 1, -1):
        keep = kept_uni_versions(uni, pinned, by_uni, by_others, now - timedelta(days=days))
        old = {
            uni: {v for v in uni.artifacts if v not in keep} | on_central[uni],
            wvlet: on_central[wvlet],
        }
        left = total - sum(group.size[v] for group, versions in old.items() for v in versions)
        if left <= limit:
            break

    count = sum(map(len, old.values()))
    print("## The wvlet Maven repository\n")
    print(f"{total / 1e9:.2f} GB stored, limit {args.max_gb:g} GB. "
          f"{'Removing' if args.delete else 'Dry run: would remove'} {count} versions, "
          f"which leaves {left / 1e9:.2f} GB. Uni retention: {days} days.\n")
    print("| Project | Version | Uploaded | Size | Decision |\n| --- | --- | --- | ---: | --- |")
    for name, group in (("uni", uni), ("wvlet", wvlet)):
        for v in sorted(group.artifacts, key=version_key):
            if v in on_central[group]:
                decision = "**remove**: on Maven Central"
            elif v in old[group]:
                decision = "**remove**: old"
            else:
                decision = f"keep: {keep[v]}" if group is uni else "keep: not on Maven Central, or newest"
            print(f"| {name} | {v} | {group.uploaded[v]:%Y-%m-%d} | {group.size[v] / 1e6:,.0f} MB | {decision} |")
    sys.stdout.flush()
    if args.delete:
        for group, versions in old.items():
            if versions:
                remove(repo, group, sorted(versions, key=version_key))
        print(f"\nRemoved {count} versions.", flush=True)
    if left > limit:
        sys.exit(f"{left / 1e9:.2f} GB is over the limit of {args.max_gb:g} GB and nothing else can be removed. "
                 "Copy versions to Maven Central, or change the policy in design/releasing.md.")


if __name__ == "__main__":
    main()
