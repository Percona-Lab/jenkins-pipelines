"""Run with uv run --no-project orchestrator/tests/test_jobs.py from the repository root."""

import hashlib
import importlib.util
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
REPO = "https://github.com/nogueiraanderson/orchestrator-staging"
SCRIPTS = "https://github.com/Percona-Lab/jenkins-pipelines.git"
STAGES = ("cve", "integration", "system")
IID = "sha256:" + "d" * 64
PROVIDER = "059c3b647e97bf89134b5791a1c79c1872f51ccb"
PROVIDER_HASHES = {
    "script/test-cve": "4ff230ec7c08c97691662a3383bf59a591495b59c9939589b7aa0ba0075e93c6",
    "script/cve-report.go": "a77e56925b4b08ea9c9de00a9efff5223471e1f519c38cca94ae4356f0a2e479",
}
OLD_SCRIPT = b"#!/bin/bash\nexit 99\n"
OLD_OUTPUT = (
    "The package pattern matched the following 2 root packages:\n  example/pkg\n  example/pkg2\n"
    "Govulncheck scanned the following 1 modules and the go1.26.11 standard library:\n"
    "  example\n\nNo vulnerabilities found.\n"
)
SUITES = ("source", "build", "unit", "integration", "docs")
INTEGRATION = """Code formatting check result: PASSED
# Building
# Running unit tests
ok   github.com/openark/orchestrator/go/inst
Automatic tests start requested
# Running integration tests
### testing via mysql
Testing: analysis-ok....
+ pass
Testing: can-replicate..- applying configuration: ./tests/integration/can-replicate/config.json
..
+ pass
- done testing via mysql
### testing via sqlite
Testing: analysis-ok....
+ pass
Testing: can-replicate....
+ pass
- done testing via sqlite
# Validating documentation
"""
SYSTEM = """Test finished. Testname: co-master-failover status: PASSED
Test finished. Testname: gtid-errant status: PASSED
Test results (cnt/executed_tests_cnt/total_tests_count):
PASSED:   2/2/2
UNSTABLE: 0/2/2
SKIPPED:  0/2/2
FAILED:   0/2/2
"""


def report(level=None):
    return {
        "schema": 1,
        "scanner": "govulncheck",
        "version": "v1.9.0",
        "db": "https://vuln.go.dev",
        "db_last_modified": "2026-12-11T20:01:02Z",
        "go_version": "go1.26.11",
        "exit": 0,
        "complete": True,
        "findings": {"GO-2026-1000": level} if level else {},
        "counts": {key: int(level == key) for key in ("module", "package", "symbol")},
        "result": "FAILED" if level else "PASSED",
    }


def scan(data):
    counters = data["counts"]
    return (
        f"CVE_REPORT {json.dumps(data)}\n"
        f"affecting_cves_cnt:       {counters['symbol']}\n"
        f"waring_package_cves_cnt:  {counters['package']}\n"
        f"waring_import_cves_cnt:   {counters['module']}\n"
        f"CVE check result: {data['result']}\n"
    )


class Jobs(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        self.product = self.work / "origin"
        self.jobs = self.work / "jobs"
        self.result = self.jobs / "result"
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(
            HOME=str(self.work),
            GIT_CONFIG_NOSYSTEM="1",
            GIT_ALLOW_PROTOCOL="file",
            GIT_REPO=REPO,
            BRANCH="master",
            BUILD_NUMBER="456",
            RESULT_FILE=str(self.result),
            PATH=f"{self.work}:{self.env['PATH']}",
            WORKSPACE=str(self.jobs),
            PS_TARBALL="https://example.invalid/tarball",
            DOCKER_CALLS=str(self.work / "calls"),
        )
        self.git(self.work, "config", "--global", f"url.{self.product.as_uri()}.insteadOf", REPO)
        self.product.mkdir()
        self.git(self.product, "init", "-q", "-b", "master")
        # A product checkout must never cause the host to execute a script from the product.
        (self.product / "script").mkdir()
        (self.product / "script/test-cve").write_text("#!/bin/bash\nexit 42\n")
        (self.product / "script/test-cve").chmod(0o755)
        (self.product / "script/cve-report.go").write_text("//go:build ignore\n\npackage main\n")
        dock = self.product / "script/dock"
        dock.write_text('#!/bin/sh\ntouch "$WORKSPACE/unsafe"\nexit 1\n')
        dock.chmod(0o755)
        (self.product / "docker").mkdir()
        for kind in ("cve", "test", "system"):
            (self.product / f"docker/Dockerfile.{kind}").write_text("FROM scratch\n")
        for kind, names in (
            ("integration", ("analysis-ok", "can-replicate")),
            ("system", ("gtid-errant", "co-master-failover")),
        ):
            for name in names:
                case = self.product / "tests" / kind / name
                case.mkdir(parents=True)
                (case / "run").touch()
        (self.product / "tests/system/gtid-errant/run_condition").touch()
        # Older product branches omit errexit. Exercise the exact command passed to Docker.
        (self.product / "script/test-all").write_text("".join(f"script/test-{name}\n" for name in SUITES))
        for name in ("download-mysql", *(f"test-{suite}" for suite in SUITES)):
            step = self.product / "script" / name
            step.write_text('#!/bin/bash\n[[ ${FAIL_STEP:-} != "${0##*/}" ]]\n')
            step.chmod(0o755)
        self.sha = self.commit(self.product)
        self.env["EXPECTED_SHA"] = self.sha
        shutil.copytree(ROOT / "orchestrator/local", self.jobs / "orchestrator/local")
        self.git(self.jobs, "init", "-q", "-b", "orchestrator")
        self.scripts_sha = self.commit(self.jobs)
        fake = self.work / "docker"
        fake.write_text(
            '#!/bin/bash\nset -eu\necho "$*" >> "$DOCKER_CALLS"\n'
            "if [[ $1 == build ]]; then\n"
            "    while [[ $1 != --iidfile ]]; do shift; done\n"
            '    echo "${DOCKER_IID:-' + IID + '}" > "$2"\n'
            '    exit "${BUILD_EXIT:-0}"\n'
            "fi\n"
            "[[ $1 == run ]]\n"
            "if [[ ${CHECK_ENTRYPOINT:-} == yes ]]; then\n"
            "    while [[ $1 != --entrypoint ]]; do shift; done\n"
            "    [[ $2 == /bin/bash && $3 == sha256:* ]]\n"
            '    "$2" "${@:4}"\n'
            "fi\n"
            'printf "%s" "$FIXTURE"\n'
            'exit "${RUN_EXIT:-0}"\n'
        )
        fake.chmod(0o755)

    def git(self, cwd, *args):
        return subprocess.check_output(["git", *args], env=self.env, cwd=cwd, text=True).strip()

    def commit(self, cwd):
        self.git(cwd, "add", ".")
        self.git(cwd, "-c", "user.name=CI", "-c", "user.email=ci@example.invalid", "commit", "-qm", "test")
        return self.git(cwd, "rev-parse", "HEAD")

    def invoke(self, script, *args, ok=True, **extra):
        proc = subprocess.run(
            [f"./orchestrator/local/{script}", *args],
            cwd=self.jobs,
            env={**self.env, **extra},
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertEqual(proc.returncode == 0, ok, proc.stdout)
        return proc.stdout

    def legacy_product(self):
        (self.product / "script/cve-report.go").unlink()
        (self.product / "script/test-cve").write_bytes(OLD_SCRIPT)
        (self.product / "script/ensure-go-installed").write_text("PREFERRED_GO_VERSION=go1.26.11\n")
        (self.product / ".dockerignore").write_text("README.md\n")
        (self.product / "docker/Dockerfile.cve").write_text(
            "FROM golang:1.26.11-bookworm\nWORKDIR /go/src/github.com/openark/orchestrator\nCOPY . .\n"
        )
        self.base = self.commit(self.product)
        self.env.pop("EXPECTED_SHA", None)
        path = self.jobs / "orchestrator/local/run-tests.py"
        spec = importlib.util.spec_from_file_location("job_runner", path)
        self.runner = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.runner)
        # Exercise the real Git ancestry and file checks on a small, isolated local history.
        self.runner.BRIDGE_BASE = self.base
        self.runner.LEGACY_SHA256 = hashlib.sha256(OLD_SCRIPT).hexdigest()

    def bridge_scan(self, output=None, **extra):
        with patch.dict(
            os.environ, {**self.env, "FIXTURE": scan(report()) if output is None else output, **extra}, clear=True
        ):
            self.runner.main("cve")

    def scanner_proof(self, mode, sha, hashes):
        proof = json.loads((self.jobs / "scanner-proof.json").read_text())
        self.assertEqual(
            proof,
            {
                "schema": 1,
                "stage": "cve",
                "build_number": "456",
                "sha": sha,
                "scripts_sha": self.scripts_sha,
                "mode": mode,
                "provider_revision": PROVIDER if mode == "bridge" else sha,
                "sha256": hashes,
            },
        )

    def no_scan_result(self):
        for path in (self.result, self.jobs / "scanner-proof.json", self.jobs / "cve-report.json"):
            self.assertFalse(path.exists())

    def test_jjb_renders_pinned_jobs(self):
        for name in ("orchestrator-cve-check", "orchestrator"):
            xml = subprocess.check_output(
                ["jenkins-jobs", "--ignore-cache", "test", f"orchestrator/jenkins/{name}.yml"],
                cwd=ROOT,
                text=True,
            )
            root = ET.fromstring(xml)
            self.assertEqual(root.findtext(".//scm//url"), SCRIPTS)
            self.assertEqual(root.findtext(".//scm/branches/*/name"), "orchestrator")
            params = {e.findtext("name"): e.findtext("defaultValue") for e in root.findall(".//parameterDefinitions/*")}
            self.assertEqual(params["EXPECTED_SHA"], "")
            self.assertEqual(params["JENKINS_SCRIPTS_REPO"], SCRIPTS)
            self.assertEqual(params["JENKINS_SCRIPTS_BRANCH"], "orchestrator")
            self.assertEqual(params["BRANCH"], "master")
            self.assertEqual(
                len(root.findall(".//hudson.triggers.TimerTrigger")), int(name == "orchestrator-cve-check")
            )

    def test_all_three_stage_contracts(self):
        for stage in STAGES:
            with self.subTest(stage=stage):
                self.invoke("checkout", stage)
                proof = json.loads((self.jobs / f"checkout-proof/{stage}.json").read_text())
                self.assertEqual(
                    proof,
                    {
                        "schema": 1,
                        "stage": stage,
                        "repository": REPO,
                        "branch": "master",
                        "expected_sha": self.sha,
                        "sha": self.sha,
                        "scripts_sha": self.scripts_sha,
                        "build_number": "456",
                    },
                )
                shutil.rmtree(self.jobs / "orchestrator/sources")

    def test_optional_sha_and_tag(self):
        self.git(self.product, "tag", "v1")
        del self.env["EXPECTED_SHA"]
        self.invoke("checkout", "system", BRANCH="v1")
        proof = json.loads((self.jobs / "checkout-proof/system.json").read_text())
        self.assertEqual((proof["expected_sha"], proof["sha"], proof["branch"]), ("", self.sha, "v1"))

    def test_wrong_expected_sha_for_every_checkout(self):
        for stage in STAGES:
            with self.subTest(stage=stage):
                output = self.invoke("checkout", stage, EXPECTED_SHA="f" * 40, ok=False)
                self.assertIn("EXPECTED_SHA", output)
                self.assertFalse((self.jobs / f"checkout-proof/{stage}.json").exists())
                shutil.rmtree(self.jobs / "orchestrator/sources")

    def test_malformed_sha(self):
        for value in ("a" * 39, "A" * 40, "g" * 40, " ", "a" * 40 + "\n"):
            with self.subTest(value=value):
                self.invoke("checkout", "cve", EXPECTED_SHA=value, ok=False)
                self.assertFalse((self.jobs / "orchestrator/sources").exists())

    def test_moved_branch_and_stale_workspace(self):
        (self.product / "changed").touch()
        self.commit(self.product)
        self.invoke("checkout", "integration", ok=False)
        self.assertFalse((self.jobs / "checkout-proof/integration.json").exists())
        self.git(self.product, "reset", "--hard", self.sha)
        self.invoke("checkout", "integration", ok=False)
        self.assertFalse((self.jobs / "checkout-proof/integration.json").exists())

    def test_scan_clean_and_findings(self):
        self.invoke("checkout", "cve")
        for level in (None, "symbol", "package", "module"):
            with self.subTest(level=level):
                data = report(level)
                self.invoke("run-cve-tests", FIXTURE=scan(data))
                self.assertEqual(self.result.read_text().strip(), data["result"])
                self.assertEqual(json.loads((self.jobs / "cve-report.json").read_text()), data)
                self.scanner_proof(
                    "native",
                    self.sha,
                    {path: hashlib.sha256((self.product / path).read_bytes()).hexdigest() for path in PROVIDER_HASHES},
                )
                self.result.unlink()
                (self.jobs / "cve-report.json").unlink()
                (self.jobs / "scanner-proof.json").unlink()
        self.assertFalse((self.jobs / "unsafe").exists())
        calls = (self.work / "calls").read_text()
        self.assertIn(IID, calls)
        self.assertNotIn(":latest", calls)

    def test_incomplete_or_contradictory_scan(self):
        self.invoke("checkout", "cve")
        valid = scan(report())
        invalid = [
            "",
            "CVE check result: PASSED\n",
            valid.split("CVE check result")[0],
            valid + "CVE check result: PASSED\n",
            valid + valid,
            valid.replace("       0", "       1"),
            valid.replace("CVE_REPORT ", "CVE_REPORT {"),
            valid.replace('"exit": 0', '"exit": 0, "exit": 0'),
            valid.replace('"complete": true', '"complete": false'),
            valid.replace('"exit": 0', '"exit": 1'),
            valid.replace("go1.26.11", "unknown"),
            valid.replace("v1.9.0", "v1.8.9"),
            valid.replace("2026-12-11", "2026-14-55"),
            valid.replace("vuln.go.dev", "bad.invalid"),
            valid.replace('"module": 0', '"module": false'),
            valid.replace('"module": 0', '"module": 1'),
            scan(report("package")).replace("FAILED", "PASSED"),
            scan(report("symbol")).replace("GO-", "X-"),
        ]
        for fixture in invalid:
            with self.subTest(fixture=fixture):
                self.invoke("run-cve-tests", FIXTURE=fixture, ok=False)
                self.assertFalse(self.result.exists())
                self.assertFalse((self.jobs / "cve-report.json").exists())

    def test_old_product(self):
        self.legacy_product()
        self.invoke("checkout", "cve")
        tail = scan(report()).split("\n", 1)[1]
        self.invoke("run-cve-tests", FIXTURE=tail, ok=False)
        self.invoke("run-cve-tests", FIXTURE=OLD_OUTPUT * 2 + tail)
        self.assertEqual(self.result.read_text().strip(), "PASSED")
        self.assertFalse((self.jobs / "cve-report.json").exists())
        self.assertFalse((self.jobs / "scanner-proof.json").exists())

    def test_old_product_findings(self):
        self.legacy_product()
        self.invoke("checkout", "cve")
        summary = (
            "The package pattern matched the following 2 root packages:\n  example/pkg\n  example/pkg2\n"
            "Govulncheck scanned the following 1 modules and the go1.26.11 standard library:\n"
            "  example\n\n=== Symbol Results ===\nVulnerability #1: GO-2026-1234\n"
            "=== Package Results ===\n=== Module Results ===\n"
            "Your code is affected by 1 vulnerability from the Go standard library.\n"
            "This scan found no other vulnerabilities in packages you import or modules you\nrequire.\n"
        )
        tail = scan(report("symbol")).split("\n", 1)[1]
        self.invoke("run-cve-tests", FIXTURE=summary * 2 + tail)
        self.assertEqual(self.result.read_text().strip(), "FAILED")
        self.assertFalse((self.jobs / "cve-report.json").exists())

    def test_native_scan_requires_complete_report_without_expected_sha(self):
        del self.env["EXPECTED_SHA"]
        self.invoke("checkout", "cve")
        legacy = OLD_OUTPUT * 2 + scan(report()).split("\n", 1)[1]
        self.invoke("run-cve-tests", FIXTURE=legacy, ok=False)
        self.no_scan_result()

    def test_unrelated_legacy_history_cannot_satisfy_timer_or_expected_sha(self):
        self.legacy_product()
        self.invoke("checkout", "cve")
        legacy = OLD_OUTPUT * 2 + scan(report()).split("\n", 1)[1]
        self.invoke("run-cve-tests", CVE_SCAN_TIMER="true", FIXTURE=legacy, ok=False)
        self.no_scan_result()
        shutil.rmtree(self.jobs / "orchestrator/sources")
        (self.jobs / "checkout-proof/cve.json").unlink()
        self.env["EXPECTED_SHA"] = self.base
        self.invoke("checkout", "cve")
        self.invoke("run-cve-tests", FIXTURE=scan(report()), ok=False)
        self.no_scan_result()

    def test_bridge_timer_pins_both_read_only_files_and_saves_findings(self):
        self.legacy_product()
        self.invoke("checkout", "cve")
        self.bridge_scan(scan(report("module")), CVE_SCAN_TIMER="true")
        self.assertEqual(self.result.read_text(), "FAILED\n")
        self.scanner_proof("bridge", self.base, PROVIDER_HASHES)
        self.assertEqual(json.loads((self.jobs / "cve-report.json").read_text()), report("module"))
        calls = (self.work / "calls").read_text()
        self.assertIn("dst=/opt/cve-v3/test-cve,readonly", calls)
        self.assertIn("dst=/go/src/github.com/openark/orchestrator/script/cve-report.go,readonly", calls)
        self.assertIn(f"--entrypoint /bin/bash {IID} /opt/cve-v3/test-cve", calls)
        self.assertNotIn("--env", calls)
        self.assertEqual(self.git(self.runner.PRODUCT, "status", "--porcelain", "--ignored"), "")

    def test_bridge_allows_detached_base_and_only_a_pinned_direct_child(self):
        self.legacy_product()
        (self.product / "go.mod").write_text("module example.org/p\n\ngo 1.27.5\n")
        (self.product / "script/ensure-go-installed").write_text("PREFERRED_GO_VERSION=go1.27.5\n")
        image = self.product / "docker/Dockerfile.cve"
        image.write_text(image.read_text().replace("1.26.11", "1.27.5"))
        child = self.commit(self.product)
        for sha in (self.base, child):
            with self.subTest(sha=sha):
                self.env.update(EXPECTED_SHA=sha, BRANCH=sha)
                self.invoke("checkout", "cve")
                self.bridge_scan()
                self.assertEqual(self.result.read_text(), "PASSED\n")
                self.scanner_proof("bridge", sha, PROVIDER_HASHES)
                for path in ("checkout-proof/cve.json", "scanner-proof.json", "cve-report.json", "result"):
                    (self.jobs / path).unlink()
                shutil.rmtree(self.jobs / "orchestrator/sources")
        self.env.update(EXPECTED_SHA="", BRANCH="master")
        self.invoke("checkout", "cve")
        with self.assertRaises(SystemExit):
            self.bridge_scan(CVE_SCAN_TIMER="true")
        self.no_scan_result()

    def test_bridge_rejects_modified_controls_and_untrusted_lineage(self):
        self.legacy_product()
        for reason in (
            "script",
            "dock",
            "test-all",
            "go-pin",
            "dockerignore",
            "build-ignore",
            "mode",
            "command",
            "downgrade",
            "distro",
            "claude",
            "reporter",
            "grandchild",
            "merge",
        ):
            with self.subTest(reason=reason):
                self.git(self.product, "reset", "--hard", self.base)
                dockerfile = self.product / "docker/Dockerfile.cve"
                if reason in ("script", "dock", "test-all", "go-pin", "dockerignore", "build-ignore"):
                    path = {
                        "script": "script/test-cve",
                        "dock": "script/dock",
                        "test-all": "script/test-all",
                        "go-pin": "script/ensure-go-installed",
                        "dockerignore": ".dockerignore",
                        "build-ignore": "docker/Dockerfile.cve.dockerignore",
                    }[reason]
                    (self.product / path).write_text("changed")
                elif reason == "mode":
                    dockerfile.chmod(0o755)
                elif reason in ("command", "downgrade", "distro"):
                    change = {
                        "command": ("COPY", "RUN"),
                        "downgrade": ("1.26.11", "1.25.0"),
                        "distro": ("bookworm", "alpine"),
                    }[reason]
                    dockerfile.write_text(dockerfile.read_text().replace(*change))
                elif reason in ("claude", "reporter"):
                    (self.product / (".claude" if reason == "claude" else "script/cve-report.go")).symlink_to("missing")
                else:
                    (self.product / "intermediate").touch()
                    self.commit(self.product)
                    (self.product / "other").touch()
                child = self.commit(self.product)
                if reason == "merge":
                    child = self.git(
                        self.product,
                        "-c",
                        "user.name=CI",
                        "-c",
                        "user.email=ci@example.invalid",
                        "commit-tree",
                        "HEAD^{tree}",
                        "-p",
                        self.base,
                        "-p",
                        child,
                        "-m",
                        "merge",
                    )
                    self.git(self.product, "reset", "--hard", child)
                self.env["EXPECTED_SHA"] = child
                self.invoke("checkout", "cve")
                with self.assertRaises(SystemExit):
                    self.bridge_scan()
                self.no_scan_result()
                self.assertFalse((self.work / "calls").exists())
                shutil.rmtree(self.jobs / "orchestrator/sources")
                (self.jobs / "checkout-proof/cve.json").unlink()

    def test_bridge_rejects_missing_partial_or_failed_scan(self):
        self.legacy_product()
        self.invoke("checkout", "cve")
        legacy = OLD_OUTPUT * 2 + scan(report()).split("\n", 1)[1]
        for output, code in ((legacy, "0"), ("", "0"), (scan(report())[:-12], "0"), (scan(report()), "17")):
            with self.assertRaises(SystemExit):
                self.bridge_scan(output, CVE_SCAN_TIMER="true", RUN_EXIT=code)
            self.no_scan_result()

    def test_bridge_checks_scripts_revision_bytes_and_product_cleanliness(self):
        self.legacy_product()
        self.invoke("checkout", "cve")
        with self.assertRaises(SystemExit):
            self.bridge_scan(SCRIPTS_SHA="f" * 40)
        for name in ("test-cve", "cve-report.go"):
            path = self.jobs / "orchestrator/local/cve-v3" / name
            data = path.read_bytes()
            path.write_bytes(data + b"# changed\n")
            with self.assertRaises(SystemExit):
                self.bridge_scan()
            path.write_bytes(data)
        (self.runner.PRODUCT / "untracked").touch()
        with self.assertRaises(SystemExit):
            self.bridge_scan()
        self.no_scan_result()
        self.assertFalse((self.work / "calls").exists())

    def test_committed_provider_files_must_match_the_independent_hashes(self):
        self.legacy_product()
        (self.jobs / "orchestrator/local/cve-v3/test-cve").write_bytes(OLD_SCRIPT)
        self.commit(self.jobs)
        self.invoke("checkout", "cve")
        with self.assertRaisesRegex(SystemExit, "Unexpected pinned scanner files"):
            self.bridge_scan()
        self.no_scan_result()
        self.assertFalse((self.work / "calls").exists())

    def test_bridge_rejects_a_different_repository_even_with_the_same_tree(self):
        self.legacy_product()
        other = "https://github.com/example/orchestrator"
        self.git(self.work, "config", "--global", "--add", f"url.{self.product.as_uri()}.insteadOf", other)
        self.env.update(GIT_REPO=other, EXPECTED_SHA=self.base)
        self.invoke("checkout", "cve")
        with self.assertRaises(SystemExit):
            self.bridge_scan()
        self.no_scan_result()
        self.assertFalse((self.work / "calls").exists())

    def test_product_files_changed_after_proof(self):
        self.invoke("checkout", "integration")
        product = self.jobs / "orchestrator/sources/orchestrator"
        (product / "docker/Dockerfile.test").write_text("FROM busybox\n")
        self.invoke("run-integration-tests", FIXTURE="", ok=False)
        self.assertFalse((self.work / "calls").exists())

    def test_docker_or_scanner_failure(self):
        self.invoke("checkout", "cve")
        for var in ("RUN_EXIT", "BUILD_EXIT", "DOCKER_IID"):
            with self.subTest(var=var):
                self.invoke("run-cve-tests", FIXTURE=scan(report()), ok=False, **{var: "42"})
                self.assertFalse(self.result.exists())
                self.assertFalse((self.jobs / "cve-report.json").exists())

    def test_integration_completion(self):
        self.invoke("checkout", "integration")
        self.invoke("run-integration-tests", FIXTURE=INTEGRATION, RUN_EXIT="1", ok=False)
        invalid = [
            INTEGRATION.split("### testing via sqlite")[0],
            INTEGRATION.replace("Testing: analysis-ok....\n+ pass\n", "", 1),
            INTEGRATION.replace("analysis-ok", "can-replicate", 1),
            INTEGRATION.replace("analysis-ok", "other", 1),
            INTEGRATION.replace("+ pass\n", "", 1),
            INTEGRATION.replace("+ pass\n", "+ pass\n+ pass\n", 1),
            INTEGRATION.replace("# Running unit tests\n", ""),
            INTEGRATION.replace("# Validating documentation\n", ""),
            INTEGRATION + INTEGRATION,
        ]
        for fixture in invalid:
            with self.subTest(fixture=fixture):
                self.invoke("run-integration-tests", FIXTURE=fixture, ok=False)
                self.assertFalse(self.result.exists())
        self.invoke("run-integration-tests", FIXTURE=INTEGRATION, CHECK_ENTRYPOINT="yes")
        self.assertEqual(self.result.read_text().strip(), "SUCCESS")

    def test_inventory_must_come_from_the_product_suite(self):
        tests = self.product / "tests"
        (tests / "integration").rename(tests / "other")
        (tests / "integration").symlink_to("other")
        for case in (tests / "system").iterdir():
            shutil.rmtree(case)
        (tests / "system/README").touch()
        self.env["EXPECTED_SHA"] = self.commit(self.product)
        for stage, fixture in (("integration", INTEGRATION), ("system", SYSTEM)):
            self.invoke("checkout", stage)
            self.invoke(f"run-{stage}-tests", FIXTURE=fixture, ok=False)
            self.assertFalse(self.result.exists())
            shutil.rmtree(self.jobs / "orchestrator/sources")

    def test_legacy_script_stops_after_each_failure(self):
        self.env.pop("EXPECTED_SHA")
        self.invoke("checkout", "integration")
        for name in ("download-mysql", *(f"test-{suite}" for suite in SUITES)):
            with self.subTest(name=name):
                self.invoke(
                    "run-integration-tests", FIXTURE=INTEGRATION, CHECK_ENTRYPOINT="yes", FAIL_STEP=name, ok=False
                )
                self.assertFalse(self.result.exists())
        self.invoke("run-integration-tests", FIXTURE=INTEGRATION, CHECK_ENTRYPOINT="yes")
        self.assertEqual(self.result.read_text().strip(), "SUCCESS")

    def test_failed_tests_cannot_be_overridden_by_passes(self):
        self.invoke("checkout", "integration")
        for failure in ("--- FAIL: TestRegression\nFAIL\tpackage-name", "FAIL\tpackage-name [build failed]", "+ FAIL"):
            with self.subTest(failure=failure):
                self.invoke("run-integration-tests", FIXTURE=failure + "\n" + INTEGRATION)
                self.assertEqual(self.result.read_text().strip(), "FAILURE")
                self.result.unlink()

    def test_system_completion(self):
        self.invoke("checkout", "system")
        self.invoke("run-system-tests", FIXTURE=SYSTEM, RUN_EXIT="1", ok=False)
        partial = SYSTEM.split("\n", 1)[1]
        invalid = [
            SYSTEM.replace("/2/2", "/2/3"),
            SYSTEM.replace("gtid-errant", "other"),
            SYSTEM.replace("gtid-errant", "co-master-failover"),
            SYSTEM.replace("status: PASSED", "status: FAILED", 1),
            partial,
            partial.replace("2/2/2", "1/1/1").replace("/2/2", "/1/1"),
            SYSTEM + SYSTEM,
        ]
        for fixture in invalid:
            with self.subTest(fixture=fixture):
                self.invoke("run-system-tests", FIXTURE=fixture, ok=False)
                self.assertFalse(self.result.exists())
        self.invoke("run-system-tests", FIXTURE=SYSTEM)
        self.assertEqual(self.result.read_text().strip(), "SUCCESS")

    def test_system_case_status_and_conditions(self):
        self.invoke("checkout", "system")
        one = SYSTEM.replace("2/2/2", "1/2/2")
        for status, expected in (("FAILED", "FAILURE"), ("UNSTABLE", "UNSTABLE")):
            fixture = one.replace("status: PASSED", f"status: {status}", 1)
            fixture = fixture.replace(f"{status + ':':10}0", f"{status + ':':10}1")
            self.invoke("run-system-tests", FIXTURE=fixture)
            self.assertEqual(self.result.read_text().strip(), expected)
            self.result.unlink()
        skipped = one.replace("gtid-errant status: PASSED", "gtid-errant status: SKIPPED").replace(
            "SKIPPED:  0", "SKIPPED:  1"
        )
        reason = "Skipping execution of test gtid-errant, because its run condition is not met\n"
        self.invoke("run-system-tests", FIXTURE=skipped, ok=False)
        swapped = (reason + skipped).replace("co-master-failover", "temp").replace("gtid-errant", "co-master-failover")
        self.invoke("run-system-tests", FIXTURE=swapped.replace("temp", "gtid-errant"), ok=False)
        self.invoke("run-system-tests", FIXTURE=reason + skipped)
        self.assertEqual(self.result.read_text().strip(), "SUCCESS")


if __name__ == "__main__":
    unittest.main()
