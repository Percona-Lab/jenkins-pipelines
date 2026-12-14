"""Build only from the verified checkout. Run tests without executing a product script on the host."""

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PRODUCT = ROOT / "orchestrator/sources/orchestrator"
DOCKERFILES = {"cve": "cve", "integration": "test", "system": "system"}
LEVELS = ("symbol", "package", "module")
COUNTERS = ("affecting_cves_cnt", "waring_package_cves_cnt", "waring_import_cves_cnt")

# The two files in cve-v3 are byte copies of script/ at the reviewed product revision.
# Remove this bridge when the native scanner and reporter reach Orchestrator master.
BRIDGE_BASE = "058ede838be24a5166c8442ee4444f9e5e4b702d"
BRIDGE_PROVIDER = "059c3b647e97bf89134b5791a1c79c1872f51ccb"
BRIDGE_REPOS = (
    "https://github.com/percona/orchestrator",
    "https://github.com/nogueiraanderson/orchestrator",
    "https://github.com/nogueiraanderson/orchestrator-staging",
)
LEGACY_SHA256 = "169d5c612c5c0516ec9ee89e930b23ad4eed17cb213177d36dc34c1837c28b91"
BRIDGE_FILES = ROOT / "orchestrator/local/cve-v3"
BRIDGE_HASHES = {
    "script/test-cve": "4ff230ec7c08c97691662a3383bf59a591495b59c9939589b7aa0ba0075e93c6",
    "script/cve-report.go": "a77e56925b4b08ea9c9de00a9efff5223471e1f519c38cca94ae4356f0a2e479",
}


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def git(root, *args):
    return subprocess.check_output(["git", "--no-replace-objects", *args], cwd=root)


def verify_source(kind):
    proof = json.loads((ROOT / "checkout-proof" / f"{kind}.json").read_text())
    require(type(proof.get("schema")) is int and proof["schema"] == 1, "Unsupported checkout proof")
    sha = git(PRODUCT, "rev-parse", "--verify", "HEAD^{commit}").decode().strip()
    require(proof["stage"] == kind and proof["sha"] == sha, "Product checkout changed after verification")
    expected = os.getenv("EXPECTED_SHA", "")
    require(proof["expected_sha"] == expected and (not expected or sha == expected), "Unexpected checkout proof")
    require(proof["build_number"] == os.environ["BUILD_NUMBER"], "Checkout proof belongs to another build")
    dirty = git(PRODUCT, "status", "--porcelain", "--ignored", "--untracked-files=all")
    require(not dirty, "Product checkout has local changes")
    scripts = git(ROOT, "rev-parse", "--verify", "HEAD^{commit}").decode().strip()
    require(scripts == proof["scripts_sha"] == os.getenv("SCRIPTS_SHA", scripts), "Pipeline checkout changed")
    require(proof["repository"] == (os.getenv("GIT_REPO") or BRIDGE_REPOS[0] + ".git"), "Repository changed")
    require(proof["branch"] == (os.getenv("BRANCH") or "master"), "Branch changed")
    return proof


def tracked(root, revision, name):
    path = root / name
    require(path.is_file() and path.resolve() == path, f"Missing or unsafe scanner input: {name}")
    data = git(root, "show", f"{revision}:{name}")
    require(data == path.read_bytes(), f"Scanner input changed: {name}")
    return data


def verify_bridge(sha):
    require(not os.path.lexists(PRODUCT / ".claude"), "Unexpected product skill on the legacy scanner path")
    script = tracked(PRODUCT, sha, "script/test-cve")
    require(hashlib.sha256(script).hexdigest() == LEGACY_SHA256, "Unrecognized legacy scanner")
    image = "docker/Dockerfile.cve"
    controls = ("script", ".dockerignore", "docker/Dockerfile.cve.dockerignore")
    changes = [BRIDGE_BASE, sha, "--", *controls]
    require(not git(PRODUCT, "diff", "--summary", *changes, image), "Unexpected control file or mode change")
    changed = git(PRODUCT, "diff", "--no-renames", "--name-only", "-z", *changes)
    require(changed in (b"", b"script/ensure-go-installed\0"), "The legacy scan controls changed")
    original = git(PRODUCT, "show", f"{BRIDGE_BASE}:{image}")
    current = tracked(PRODUCT, sha, image)
    tag, _, body = current.partition(b"\n")
    version = re.fullmatch(rb"FROM golang:1\.([0-9]+)\.([0-9]+)-bookworm", tag)
    require(
        version and tuple(map(int, version.groups())) >= (26, 11) and body == original.partition(b"\n")[2],
        "Unapproved change to the legacy scanner image",
    )
    if changed:
        pin = "script/ensure-go-installed"
        before = git(PRODUCT, "show", f"{BRIDGE_BASE}:{pin}")
        go = b"1." + b".".join(version.groups())
        allowed = before.replace(b"PREFERRED_GO_VERSION=go1.26.11\n", b"PREFERRED_GO_VERSION=go" + go + b"\n")
        require(tracked(PRODUCT, sha, pin) == allowed, "Only the matching Go version pin may change")


def scanner_proof(proof):
    sha = proof["sha"]
    expected = proof["expected_sha"]
    native = os.path.lexists(PRODUCT / "script/cve-report.go")
    if not native:
        parent = git(PRODUCT, "show", "-s", "--format=%P", sha).decode().strip()
        approved = any(proof["repository"] in (url, url + ".git") for url in BRIDGE_REPOS)
        if not (approved and (sha == BRIDGE_BASE or (expected == sha and parent == BRIDGE_BASE))):
            require(not expected and os.getenv("CVE_SCAN_TIMER") != "true", "No approved scanner for this revision")
            return None
        verify_bridge(sha)

    digests = {}
    for name in BRIDGE_HASHES:
        if native:
            data = tracked(PRODUCT, sha, name)
        else:
            path = (BRIDGE_FILES / Path(name).name).relative_to(ROOT)
            data = tracked(ROOT, proof["scripts_sha"], path)
        digests[name] = hashlib.sha256(data).hexdigest()
    if native:
        require(digests["script/test-cve"] != LEGACY_SHA256, "Legacy script with a native reporter")
    else:
        require(digests == BRIDGE_HASHES, "Unexpected pinned scanner files")
    return {
        **{key: proof[key] for key in ("schema", "stage", "build_number", "sha", "scripts_sha")},
        "mode": "native" if native else "bridge",
        "provider_revision": sha if native else BRIDGE_PROVIDER,
        "sha256": digests,
    }


def run_image(kind, scratch, scanner=None):
    dockerfile = PRODUCT / "docker" / f"Dockerfile.{DOCKERFILES[kind]}"
    require(dockerfile.is_file() and dockerfile.resolve() == dockerfile, "Invalid Dockerfile")
    iid = scratch / "image.id"
    build = ["docker", "build", "--iidfile", str(iid), "-f", str(dockerfile)]
    run = ["docker", "run", "--rm", "--pull=never"]
    if kind == "system":
        repo = os.getenv("CI_ENV_GIT_REPO") or "https://github.com/percona/orchestrator-ci-env.git"
        branch = os.getenv("CI_ENV_BRANCH") or "master"
        build.extend(["--build-arg", f"ci_env_repo={repo}", "--build-arg", f"ci_env_branch={branch}"])
        run.extend(["--env", "ALLOW_TESTS_FAILURES=YES"])
    if kind != "cve":
        run.extend(["--env", "RUN_TESTS=YES", "--env", "TARBALL_URL=" + os.getenv("PS_TARBALL", "")])
    command = []
    if scanner and scanner["mode"] == "bridge":
        # The signed script scans the product WORKDIR and runs ./script/cve-report.go explicitly.
        # The reporter has a Go ignore build tag, so it adds no package to the scan.
        for name, destination in (
            ("test-cve", "/opt/cve-v3/test-cve"),
            ("cve-report.go", "/go/src/github.com/openark/orchestrator/script/cve-report.go"),
        ):
            run.extend(["--mount", f"type=bind,src={BRIDGE_FILES / name},dst={destination},readonly"])
        run.extend(["--entrypoint", "/bin/bash"])
        command = ["/opt/cve-v3/test-cve"]
    if kind == "integration":
        # Older test-all scripts return only the docs status. Keep Dockerfile.test's
        # working directory and commands, but propagate each script failure.
        run.extend(["--entrypoint", "/bin/bash"])
        command = ["-ec", "bash -e script/download-mysql && exec bash -e script/test-all"]
    subprocess.run(build + ["."], cwd=PRODUCT, check=True)
    image = iid.read_text().strip()
    require(re.fullmatch(r"sha256:[0-9a-f]{64}", image), "Docker did not return an image ID")
    # Keep the runtime output separate from build logs so a cached layer cannot supply a result.
    with (scratch / "run.log").open("w+b") as output:
        with subprocess.Popen(
            run + [image, *command], cwd=PRODUCT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT
        ) as proc:
            for chunk in iter(lambda: proc.stdout.read1(65536), b""):
                sys.stdout.buffer.write(chunk)
                sys.stdout.buffer.flush()
                output.write(chunk)
            require(proc.wait() == 0, "Test container failed")
        output.seek(0)
        return output.read().decode("utf-8", errors="replace")


def unique_keys(pairs):
    data = dict(pairs)
    require(len(data) == len(pairs), "Duplicate key in CVE report")
    return data


def validate_report(raw, counts, result):
    data = json.loads(raw, object_pairs_hook=unique_keys)
    require(
        isinstance(data, dict)
        and set(data)
        == {
            "schema",
            "scanner",
            "version",
            "db",
            "db_last_modified",
            "go_version",
            "exit",
            "complete",
            "findings",
            "counts",
            "result",
        },
        "Incorrect CVE report fields",
    )
    require(type(data["schema"]) is int and data["schema"] == 1, "Unsupported CVE schema")
    require(data["scanner"] == "govulncheck" and data["version"] == "v1.9.0", "Unexpected scanner")
    require(data["db"] == "https://vuln.go.dev", "Unexpected scanner database")
    modified = data["db_last_modified"]
    require(
        re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)", modified),
        "Missing scanner database timestamp",
    )
    datetime.fromisoformat(modified.replace("Z", "+00:00"))
    require(re.fullmatch(r"go1\.\d+\.\d+", data["go_version"]), "Missing Go version")
    require(data["complete"] is True and type(data["exit"]) is int and data["exit"] == 0, "Incomplete scan")
    items = data["findings"]
    require(
        isinstance(items, dict)
        and all(re.fullmatch(r"GO-[0-9]{4}-[0-9]{1,7}", key) and level in LEVELS for key, level in items.items()),
        "Invalid finding",
    )
    actual = {level: list(items.values()).count(level) for level in LEVELS}
    require(
        actual == data["counts"] == counts and all(type(n) is int for n in data["counts"].values()),
        "Inconsistent scanner counters",
    )
    require(data["result"] == result == ("FAILED" if items else "PASSED"), "Contradictory scan result")
    return data


def legacy_scan(text, counts, result):
    # The unversioned product prints the verbose report twice. Never reuse that report as verified evidence.
    text = " ".join(text.split())
    require(
        "The package pattern matched the following" in text and "Govulncheck scanned the following" in text,
        "Missing scan output",
    )
    require("No packages matched" not in text, "No packages scanned")
    if result == "PASSED":
        require(
            not any(counts.values())
            and text.rstrip().endswith("No vulnerabilities found.")
            and "Vulnerability #" not in text
            and "Your code is affected" not in text,
            "Incomplete legacy clean scan",
        )
    else:
        require(
            "=== Module Results ===" in text
            and "Your code is affected by" in text
            and "modules you require" in text
            and "Vulnerability #" in text,
            "Incomplete legacy findings",
        )
        require(
            result == ("FAILED" if counts["symbol"] else "WARNING") and any(counts.values()),
            "Inconsistent legacy scan result",
        )


def scan_result(text, *, require_report=False):
    lines = text.splitlines()
    require(len(lines) >= 5 and text.endswith("\n"), "Incomplete scan result")
    tail = lines[-4:]
    require(
        not any(line.startswith(COUNTERS + ("CVE check result:",)) for line in lines[:-4]),
        "Duplicate scan counters or result",
    )
    counts = {}
    for key, label, line in zip(LEVELS, COUNTERS, tail):
        match = re.fullmatch(label + r":[ \t]+([0-9]+)", line)
        require(match, "Missing scan counter")
        counts[key] = int(match.group(1))
    match = re.fullmatch(r"CVE check result: (PASSED|FAILED|WARNING)", tail[-1])
    require(match, "Missing final scan result")
    result = match.group(1)
    reports = [line for line in lines if line.startswith("CVE_REPORT")]
    if not reports and not require_report and not os.getenv("EXPECTED_SHA"):
        legacy_scan("\n".join(lines[:-4]), counts, result)
    else:
        require(len(reports) == 1 and reports[0].startswith("CVE_REPORT "), "Missing or duplicate CVE report")
        data = validate_report(reports[0][len("CVE_REPORT ") :], counts, result)
        with (ROOT / "cve-report.json").open("x", encoding="utf-8") as file:
            json.dump(data, file, sort_keys=True)
            file.write("\n")
    return result


def test_inventory(kind):
    root = PRODUCT / "tests" / kind
    require(root.resolve() == root and root.is_dir(), f"Invalid {kind} test directory")
    cases = {case.name: case for case in root.iterdir() if not case.is_symlink() and case.is_dir()}
    require(cases, f"No {kind} tests in product checkout")
    return cases


def integration_result(text):
    if "+ FAIL" in text or re.search(r"^\s*(?:--- FAIL:|FAIL(?:\s|$))", text, re.MULTILINE):
        return "FAILURE"
    cases = test_inventory("integration")
    markers = [
        "Code formatting check result: PASSED",
        "# Building",
        "# Running unit tests",
        "# Running integration tests",
        "### testing via mysql",
        "- done testing via mysql",
        "### testing via sqlite",
        "- done testing via sqlite",
        "# Validating documentation",
    ]
    lines = text.splitlines()
    require([line for line in lines if line in markers] == markers, "Missing, duplicate or out-of-order test suite")
    for db in ("mysql", "sqlite"):
        start = lines.index(f"### testing via {db}")
        end = lines.index(f"- done testing via {db}")
        passed = set()
        pending = None
        for line in lines[start + 1 : end]:
            if line.startswith("Testing: "):
                # The runner appends progress dots, then an optional configuration message.
                name = line[len("Testing: ") :].partition("..")[0]
                require(pending is None and name in cases and name not in passed, f"Unexpected {db} test case")
                pending = name
            elif line == "+ pass":
                require(pending is not None, f"Unmatched {db} pass")
                passed.add(pending)
                pending = None
        require(pending is None and passed == cases.keys(), f"Incomplete {db} integration tests")
    return "SUCCESS"


def system_result(text):
    cases = test_inventory("system")
    finished = re.findall(r"^Test finished\. Testname: (\S+) status: (\S+)$", text, re.MULTILINE)
    require(
        len(finished) == len(cases) and dict(finished).keys() == cases.keys(), "Incomplete or duplicate system tests"
    )
    skipped = [name for name, result in finished if result == "SKIPPED"]
    reasons = re.findall(
        r"^Skipping execution of test (\S+), because its run condition is not met$", text, re.MULTILINE
    )
    require(sorted(reasons) == sorted(skipped), "Unverified system test skip")
    for name in skipped:
        condition = cases[name] / "run_condition"
        require(not condition.is_symlink() and condition.is_file(), "Skipped an unconditional system test")
    records = re.findall(r"^(PASSED|UNSTABLE|SKIPPED|FAILED):[ \t]+(\d+)/(\d+)/(\d+)$", text, re.MULTILINE)
    counts = {label: int(count) for label, count, _, _ in records}
    require(len(records) == len(counts) == 4, "Missing or duplicate system test totals")
    total = len(cases)
    require(
        sum(counts.values()) == total
        and all(int(ran) == int(expected) == total for _, _, ran, expected in records)
        and all(count == sum(status == label for _, status in finished) for label, count in counts.items()),
        "Inconsistent system test totals",
    )
    if counts["FAILED"]:
        return "FAILURE"
    if counts["UNSTABLE"]:
        return "UNSTABLE"
    require(counts["PASSED"] > 0, "No system test passed")
    return "SUCCESS"


def main(kind):
    proof = verify_source(kind)
    scanner = scanner_proof(proof) if kind == "cve" else None
    with tempfile.TemporaryDirectory() as work:
        text = run_image(kind, Path(work), scanner)
    if kind == "cve":
        result = scan_result(text, require_report=scanner is not None)
        if scanner:
            with (ROOT / "scanner-proof.json").open("x", encoding="utf-8") as file:
                json.dump(scanner, file, sort_keys=True)
                file.write("\n")
    else:
        result = {"integration": integration_result, "system": system_result}[kind](text)
    path = Path(os.getenv("RESULT_FILE") or ROOT / f"{kind}-tests.result")
    with path.open("x", encoding="utf-8") as file:
        file.write(result + "\n")


if __name__ == "__main__":
    main(sys.argv[1])
