#!/usr/bin/env python3
"""Test plan generator for Kubernetes Operators."""

import json
import re
import argparse
import hashlib
import subprocess
from datetime import datetime, timezone
from functools import partial
import requests
from pathlib import Path

GENERATOR_VERSION = "1"

PG_RELEASE_MAJORS = ("19", "18", "17", "16", "15", "14")
PG_PRIMARY_ROWS = (
    ("19", "max", "YES"),
    ("18", "max", "YES"),
    ("17", "max", "NO"),
    ("16", "min", "YES"),
    ("15", "min", "NO"),
    ("14", "max", "YES"),
)

OPERATOR_NAMES = {
    "PXC": "PXC",
    "MYSQL": "PS",
    "MONGOD": "PSMDB",
    "POSTGRESQL": "PG",
}

PLATFORM_DISPLAY = {
    "GKE": "GKE",
    "EKS": "EKS",
    "AKS": "AKS",
    "OPENSHIFT": "OpenShift",
    "MINIKUBE": "MiniKube",
    "DOKS": "DOKS",
    "RANCHER": "Rancher/RKE2",
}

DB_TYPE_TO_OPERATOR = {
    "PXC": "pxc",
    "MYSQL": "ps",
    "MONGOD": "psmdb",
    "POSTGRESQL": "pg",
}

OPERATOR_PLATFORMS = {
    "ps": ["DOKS", "EKS", "GKE", "MINIKUBE", "OPENSHIFT", "RANCHER"],
    "psmdb": ["AKS", "EKS", "GKE", "MINIKUBE", "OPENSHIFT", "RANCHER"],
    "pxc": ["AKS", "DOKS", "EKS", "GKE", "MINIKUBE", "OPENSHIFT"],
    "pg": ["AKS", "DOKS", "EKS", "GKE", "MINIKUBE", "OPENSHIFT", "RANCHER"],
}


def parse_versions_file(filepath: str) -> dict[str, str]:
    versions = {}
    with open(filepath) as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            if "=" in line:
                key, value = line.split("=", 1)
                versions[key.strip()] = value.strip()
    return versions


def detect_db_type(versions: dict[str, str]) -> str | None:
    patterns = ["PXC", "MYSQL", "MONGOD", "POSTGRESQL"]
    for pattern in patterns:
        if any(key.startswith(f"IMAGE_{pattern}") for key in versions):
            return pattern
    return None


def extract_db_versions(versions: dict[str, str], db_type: str) -> list[str]:
    pattern = re.compile(rf"^IMAGE_{db_type}(\d+)$")
    found = set()
    for key in versions:
        match = pattern.match(key)
        if match:
            found.add(match.group(1))
    return sorted(found, key=int, reverse=True)


def extract_community_versions(versions: dict[str, str]) -> list[tuple[str, str]]:
    pattern = re.compile(r"^IMAGE_POSTGRESQL(\d+)_(UBI\d+)_COMMUNITY$")
    found = {
        (match.group(1), match.group(2))
        for key in versions
        if (match := pattern.match(key)) and versions[key] and match.group(2) != "UBI10"
    }
    return sorted(found, key=lambda item: (int(item[0]), item[1]), reverse=True)


def extract_postgis_versions(versions: dict[str, str]) -> list[str]:
    pattern = re.compile(r"^IMAGE_POSTGIS(\d+)$")
    found = {
        match.group(1)
        for key in versions
        if (match := pattern.match(key)) and versions[key]
    }
    return sorted(found, key=int, reverse=True)


def image_tag(value: str) -> str:
    return value.split(":")[-1] if ":" in value else value


def dotted_major(suffix: str) -> str:
    return f"{suffix[0]}.{suffix[1:]}" if len(suffix) == 2 else suffix


def mysql_component_major(suffix: str) -> str:
    return f"{suffix[0]}.{suffix[1:] if len(suffix) > 1 else '0'}"


def prefixed_images(versions: dict[str, str], prefix: str, reverse: bool = True):
    for key, val in sorted(versions.items(), reverse=reverse):
        if key.startswith(prefix) and val:
            yield key, val, key.replace(prefix, "")


def _pg_image_variable(kind: str, major: str, ubi: str) -> str:
    prefix = "POSTGIS" if kind == "PostGIS" else "POSTGRESQL"
    suffix = "" if ubi == "UBI9" else f"_{ubi}"
    return f"IMAGE_{prefix}{major}{suffix}"


def _pg_matrix_cell(
    k8s_platforms: dict[str, dict[str, str]],
    platform: str,
    k8s_version: str,
    major: str,
    cluster_wide: str,
    kind: str,
    flavor: str,
    ubi_version: str,
    image_variable: str,
    manual: bool = False,
    architecture: str = "amd64",
    test_suite: str | None = None,
) -> dict | None:
    platform_versions = k8s_platforms[platform]
    actual = platform_versions.get(k8s_version)
    if actual is None:
        return None
    suffix = (
        "-postgis"
        if kind == "PostGIS"
        else "-community" if flavor == "community" else ""
    )
    cell = {
        "platform": platform,
        "k8s_version": k8s_version,
        "k8s_version_actual": actual,
        "architecture": architecture,
        "pillar_version": f"{major}{suffix}",
        "cluster_wide": cluster_wide,
        "kind": kind,
        "flavor": flavor,
        "ubi_version": ubi_version,
        "image_variable": image_variable,
        "manual": manual,
    }
    if test_suite:
        cell["test_suite"] = test_suite
    return cell


def _add_pg_cell(
    cells: list[dict],
    versions: dict[str, str],
    k8s_platforms: dict[str, dict[str, str]],
    platform: str,
    k8s_version: str,
    major: str,
    cluster_wide: str,
    kind: str,
    flavor: str,
    ubi_version: str,
    image_variable: str | None = None,
    manual: bool = False,
    architecture: str = "amd64",
    test_suite: str | None = None,
) -> None:
    variable = image_variable or _pg_image_variable(kind, major, ubi_version)
    if not manual and not versions.get(variable):
        return
    cell = _pg_matrix_cell(
        k8s_platforms,
        platform,
        k8s_version,
        major,
        cluster_wide,
        kind,
        flavor,
        ubi_version,
        variable,
        manual,
        architecture,
        test_suite,
    )
    if cell:
        cells.append(cell)


def _add_pg_gke_official(add) -> None:
    for major, k8s_version, cluster_wide in PG_PRIMARY_ROWS:
        add(
            "GKE",
            k8s_version,
            major,
            cluster_wide,
            "PostgreSQL",
            "official",
            "UBI9",
        )
    add("GKE", "max", "14", "NO", "PostGIS", "official", "UBI9")


def _add_pg_doks_official(add) -> None:
    for major, _, cluster_wide in PG_PRIMARY_ROWS:
        add(
            "DOKS",
            "latest",
            major,
            cluster_wide,
            "PostgreSQL",
            "official",
            "UBI8",
        )


def _add_pg_platform_official(add) -> None:
    for platform, kind, ubi_version in (
        ("EKS", "PostgreSQL", "UBI10"),
        ("OPENSHIFT", "PostGIS", "UBI8"),
        ("RANCHER", "PostGIS", "UBI10"),
    ):
        for major, k8s_version, cluster_wide in PG_PRIMARY_ROWS:
            add(
                platform,
                k8s_version,
                major,
                cluster_wide,
                kind,
                "official",
                ubi_version,
            )


def _add_pg_aks_postgis(add) -> None:
    for major, k8s_version, cluster_wide in PG_PRIMARY_ROWS[:-1]:
        add(
            "AKS",
            k8s_version,
            major,
            cluster_wide,
            "PostGIS",
            "official",
            "UBI9",
        )


def _add_pg_minikube(add) -> None:
    for major, cluster_wide in (("18", "YES"), ("17", "NO")):
        add(
            "MINIKUBE",
            "max",
            major,
            cluster_wide,
            "PostgreSQL",
            "official",
            "UBI9",
        )


def _add_pg_community(add) -> None:
    for platform, ubi_version in (("GKE", "UBI8"), ("EKS", "UBI9")):
        for major in PG_RELEASE_MAJORS:
            add(
                platform,
                "max",
                major,
                "YES",
                "PostgreSQL",
                "community",
                ubi_version,
                f"IMAGE_POSTGRESQL{major}_{ubi_version}_COMMUNITY",
            )


def _add_pg_gke_arm(add) -> None:
    for kind, flavor, ubi_versions in (
        ("PostGIS", "official", ("UBI9", "UBI10", "UBI8")),
        ("PostgreSQL", "official", ("UBI9", "UBI10", "UBI8")),
        ("PostgreSQL", "community", ("UBI8", "UBI9")),
    ):
        for ubi_version in ubi_versions:
            for major in PG_RELEASE_MAJORS:
                variable = (
                    f"IMAGE_POSTGRESQL{major}_{ubi_version}_COMMUNITY"
                    if flavor == "community"
                    else None
                )
                add(
                    "GKE",
                    "max",
                    major,
                    "YES",
                    kind,
                    flavor,
                    ubi_version,
                    variable,
                    architecture="arm64",
                    test_suite="run-community.csv",
                )


def _add_pg_custom(add, versions: dict[str, str]) -> None:
    for major in ("19", "18", "17", "16"):
        if versions.get(f"IMAGE_POSTGRESQL{major}"):
            add(
                "DOKS",
                "latest",
                major,
                "YES",
                "PostgreSQL-CUSTOM",
                "custom",
                "UBI9",
                "enter manually",
                manual=True,
            )


def generate_pg_test_plan(
    versions: dict[str, str],
    k8s_platforms: dict[str, dict[str, str]],
) -> list[dict]:
    cells = []
    add = partial(_add_pg_cell, cells, versions, k8s_platforms)
    _add_pg_gke_official(add)
    _add_pg_doks_official(add)
    _add_pg_platform_official(add)
    _add_pg_aks_postgis(add)
    _add_pg_minikube(add)
    _add_pg_community(add)
    _add_pg_gke_arm(add)
    _add_pg_custom(add, versions)
    return cells


def get_minikube():
    resp = requests.get(
        "https://api.github.com/repos/kubernetes/minikube/releases/latest", timeout=10
    )
    resp.raise_for_status()
    return resp.json().get("tag_name", "").lstrip("v")


def extract_k8s_platforms(
    versions: dict[str, str], operator: str
) -> dict[str, dict[str, str]]:
    platforms = {}
    for platform in OPERATOR_PLATFORMS[operator]:
        info = {}
        key_platform = "RKE2" if platform == "RANCHER" else platform
        for suffix in ["MIN", "MAX", "REL"]:
            key = f"{key_platform}_{suffix}"
            if key in versions:
                label = "version" if suffix == "REL" else suffix.lower()
                info[label] = versions[key]
        platforms[platform] = info or {"latest": "latest"}
    return platforms


def derive_git_branch(versions: dict[str, str], override: str | None = None) -> str:
    if override:
        return override

    operator_image = versions.get("IMAGE_OPERATOR", "")
    _, separator, tag = operator_image.rpartition(":")
    if not separator or not tag:
        raise ValueError(
            "IMAGE_OPERATOR must contain a tag, or pass --branch explicitly"
        )
    return f"release-{tag}"


def repository_revision() -> str | None:
    try:
        result = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            check=True,
            capture_output=True,
            text=True,
            timeout=5,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    return result.stdout.strip() or None


def _minikube_info_line(name: str, info: dict[str, str]) -> str | None:
    k8s_ver = info.get("max") or info.get("version") or info.get("latest")
    if k8s_ver == "latest":
        return f"{name} latest"
    if k8s_ver:
        return f"{name} {get_minikube()} with Kubernetes v{k8s_ver}"
    return None


def _cloud_platform_info_line(name: str, info: dict[str, str]) -> str:
    min_v = info.get("min", "")
    max_v = info.get("max", "")
    if min_v and max_v:
        return f"{name} {min_v} - {max_v}"
    if max_v:
        return f"{name} {max_v}"
    return f"{name} latest"


def _platform_info_line(platform: str, info: dict[str, str]) -> str | None:
    name = PLATFORM_DISPLAY[platform]
    if platform == "MINIKUBE":
        return _minikube_info_line(name, info)
    return _cloud_platform_info_line(name, info)


def generate_version_info(versions: dict[str, str], db_type: str) -> str:
    """Generate informational message about tested versions.

    Does not include cert-manager (taken separately).
    """
    op_name = OPERATOR_NAMES.get(db_type, db_type)
    release_version = ""
    if "IMAGE_OPERATOR" in versions:
        release_version = versions["IMAGE_OPERATOR"].split(":")[-1]

    operator = DB_TYPE_TO_OPERATOR[db_type]
    k8s_platforms = extract_k8s_platforms(versions, operator)
    lines = [
        f"INFO: For {op_name} Operator {release_version} release we will proceed with:",
        "",
        "Kubernetes Platforms:",
    ]
    for platform in OPERATOR_PLATFORMS[operator]:
        line = _platform_info_line(platform, k8s_platforms[platform])
        if line:
            lines.append(line)
    lines.append("")
    lines.append("Software supported:")
    lines.extend(_get_software_versions(versions, db_type))
    return "\n".join(lines)


def _mongodb_software_versions(versions: dict[str, str]) -> list[str]:
    lines = []
    for _, val, suffix in prefixed_images(versions, "IMAGE_MONGOD"):
        lines.append(f"MongoDB {suffix[0]}.{suffix[1:]}: {image_tag(val)}")
    _add_if_exists(lines, versions, "IMAGE_BACKUP", "PBM")
    _add_if_exists(lines, versions, "IMAGE_PMM_CLIENT", "PMM Client")
    _add_if_exists(lines, versions, "IMAGE_LOGCOLLECTOR", "LogCollector")
    _add_if_exists(lines, versions, "IMAGE_SEARCH", "Percona Search")
    _add_if_exists(lines, versions, "IMAGE_CLUSTERSYNC", "ClusterSync")
    _add_cert_manager(lines, versions)
    return lines


def _pxc_software_versions(versions: dict[str, str]) -> list[str]:
    lines = []
    for _, val, suffix in prefixed_images(versions, "IMAGE_PXC"):
        lines.append(f"PXC {dotted_major(suffix)}: {image_tag(val)}")
    for key in ["IMAGE_BACKUP84", "IMAGE_BACKUP80", "IMAGE_BACKUP57"]:
        if key in versions and versions[key]:
            suffix = key.replace("IMAGE_BACKUP", "")
            lines.append(f"XtraBackup-{dotted_major(suffix)}: {image_tag(versions[key])}")
    _add_if_exists(lines, versions, "IMAGE_HAPROXY", "HAProxy")
    _add_if_exists(lines, versions, "IMAGE_PROXY", "ProxySQL")
    _add_if_exists(lines, versions, "IMAGE_PROXYSQL", "ProxySQL")
    _add_if_exists(lines, versions, "IMAGE_LOGCOLLECTOR", "LogCollector (fluent-bit)")
    _add_if_exists(lines, versions, "IMAGE_PMM2_CLIENT", "PMM-Client2")
    _add_if_exists(lines, versions, "IMAGE_PMM3_CLIENT", "PMM-Client3")
    _add_cert_manager(lines, versions)
    return lines


def _mysql_software_versions(versions: dict[str, str]) -> list[str]:
    lines = []
    for _, val, suffix in prefixed_images(versions, "IMAGE_MYSQL"):
        lines.append(f"Percona Server {dotted_major(suffix)}: {image_tag(val)}")
    for _, val, suffix in prefixed_images(versions, "IMAGE_BACKUP"):
        if suffix:
            lines.append(
                f"XtraBackup {mysql_component_major(suffix)}: {image_tag(val)}"
            )
    for _, val, suffix in prefixed_images(versions, "IMAGE_ROUTER"):
        if suffix:
            lines.append(
                f"MySQL Router {mysql_component_major(suffix)}: {image_tag(val)}"
            )
    _add_if_exists(lines, versions, "IMAGE_HAPROXY", "HAProxy")
    _add_if_exists(lines, versions, "IMAGE_ORCHESTRATOR", "Orchestrator")
    _add_if_exists(lines, versions, "IMAGE_TOOLKIT", "Percona Toolkit")
    _add_if_exists(lines, versions, "IMAGE_BINLOG_SERVER", "Binlog Server")
    _add_if_exists(lines, versions, "IMAGE_LOG_COLLECTOR", "LogCollector (fluent-bit)")
    _add_if_exists(lines, versions, "IMAGE_PMM_CLIENT", "PMM Client")
    _add_cert_manager(lines, versions)
    return lines


def _postgresql_software_versions(versions: dict[str, str]) -> list[str]:
    lines = []
    pg_versions = [
        image_tag(val)
        for key, val in sorted(versions.items())
        if re.fullmatch(r"IMAGE_POSTGRESQL\d+", key) and val
    ]
    if pg_versions:
        lines.append(f"Postgres: {', '.join(pg_versions)}")
    community_versions = [
        f"{major} {ubi}"
        for major, ubi in extract_community_versions(versions)
        if major in PG_RELEASE_MAJORS
    ]
    if community_versions:
        lines.append(f"Community Postgres: {', '.join(community_versions)}")
    _add_unique_versions(lines, versions, "IMAGE_BACKREST", "PGBackRest")
    _add_unique_versions(lines, versions, "IMAGE_PGBOUNCER", "PGBouncer")
    lines.append("patroni: <OVERRIDE>")
    _add_postgis_versions(lines, versions)
    _add_if_exists(lines, versions, "IMAGE_PMM_CLIENT", "PMM")
    _add_cert_manager(lines, versions)
    return lines


SOFTWARE_VERSION_REPORTERS = {
    "MONGOD": _mongodb_software_versions,
    "PXC": _pxc_software_versions,
    "MYSQL": _mysql_software_versions,
    "POSTGRESQL": _postgresql_software_versions,
}


def _get_software_versions(versions: dict[str, str], db_type: str) -> list[str]:
    """Extract software versions based on database type."""
    reporter = SOFTWARE_VERSION_REPORTERS.get(db_type)
    return reporter(versions) if reporter else []


def _add_if_exists(lines: list[str], versions: dict[str, str], key: str, label: str):
    """Helper to add version line if key exists."""
    if key in versions and versions[key]:
        lines.append(f"{label}: {image_tag(versions[key])}")


def _add_cert_manager(lines: list[str], versions: dict[str, str]):
    lines.append(f"cert-manager: {versions.get('CERT_MANAGER') or '<OVERRIDE>'}")


def _add_unique_versions(
    lines: list[str], versions: dict[str, str], prefix: str, label: str
):
    """Extract unique versions from keys matching prefix (e.g., IMAGE_PGBOUNCER18)."""
    seen = set()
    for key, val in versions.items():
        if key.startswith(prefix) and val:
            ver = val.split(":")[-1] if ":" in val else val
            seen.add(ver)
    if seen:
        lines.append(f"{label}: {', '.join(sorted(seen))}")


def _add_postgis_versions(lines: list[str], versions: dict[str, str]):
    """Extract PostGis versions as 'pg_version: gis_version' pairs."""
    values = []
    for key, val in sorted(versions.items()):
        if key.startswith("IMAGE_POSTGIS") and val:
            tag = val.split(":")[-1] if ":" in val else val
            match = re.search(r"ppg([\d.]+)-postgres-gis([\d.]+)", tag)
            if match:
                values.append(f"{match.group(1)}: {match.group(2)}")
            else:
                values.append(tag)
    if values:
        lines.append(f"PostGis: {', '.join(values)}")


def _minikube_labels(info: dict[str, str]) -> list[str]:
    if "max" in info:
        return ["max"]
    if "version" in info:
        return ["version"]
    return ["latest"]


def _single_k8s_label(info: dict[str, str]) -> list[str]:
    if "max" in info:
        return ["max"]
    return ["latest"]


def _k8s_labels(platform: str, info: dict[str, str], is_latest: bool) -> list[str]:
    if platform == "MINIKUBE":
        return _minikube_labels(info)
    if platform == "DOKS" or not is_latest:
        return _single_k8s_label(info)
    return [label for label in ("min", "max") if label in info] or ["latest"]


def _standard_platform_cells(
    platform: str,
    k8s_info: dict[str, str],
    db_versions: list[str],
    latest: str,
    primary_platform: str,
) -> list[dict]:
    cells = []
    for db_ver in db_versions:
        is_latest = db_ver == latest
        if not is_latest and platform != primary_platform:
            continue
        cw_modes = ["YES", "NO"] if is_latest else ["YES"]
        for k8s_label in _k8s_labels(platform, k8s_info, is_latest):
            k8s_actual = k8s_info[k8s_label]
            for cw in cw_modes:
                cells.append(
                    {
                        "platform": platform,
                        "k8s_version": k8s_label,
                        "k8s_version_actual": k8s_actual,
                        "pillar_version": db_ver,
                        "cluster_wide": cw,
                    }
                )
    return cells


def _mongodb_arm_cells(
    k8s_platforms: dict[str, dict[str, str]],
    db_versions: list[str],
) -> list[dict]:
    gke_info = k8s_platforms.get("GKE", {})
    k8s_actual = gke_info.get("max")
    if k8s_actual is None:
        return []
    return [
        {
            "platform": "GKE",
            "k8s_version": "max",
            "k8s_version_actual": k8s_actual,
            "architecture": "arm64",
            "pillar_version": db_ver,
            "cluster_wide": "YES",
        }
        for db_ver in db_versions
    ]


def generate_test_plan(versions_file: str, primary_platform: str = "GKE") -> list[dict]:
    versions = parse_versions_file(versions_file)
    db_type = detect_db_type(versions)

    if not db_type:
        print("Error: Could not detect database type")
        return []

    operator = DB_TYPE_TO_OPERATOR[db_type]
    db_versions = extract_db_versions(versions, db_type)
    if not db_versions:
        print("Error: Could not detect database versions")
        return []

    k8s_platforms = extract_k8s_platforms(versions, operator)

    print(f"Database: {db_type}")
    print(f"Versions: {', '.join(db_versions)}")
    if db_type == "POSTGRESQL":
        print("Matrix: PostgreSQL image coverage\n")
        return generate_pg_test_plan(versions, k8s_platforms)

    latest = db_versions[0]
    print(f"Primary version: {latest}")
    print(f"Primary platform: {primary_platform}\n")
    cells = []
    for platform, k8s_info in k8s_platforms.items():
        cells.extend(
            _standard_platform_cells(
                platform, k8s_info, db_versions, latest, primary_platform
            )
        )
    if db_type == "MONGOD":
        cells.extend(_mongodb_arm_cells(k8s_platforms, db_versions))
    return cells


def generate_markdown_table(test_plan: list[dict]) -> str:
    lines = [
        "| Platform | K8s Version | Arch | Pillar Version | UBI | CW | Failed Tests | Done |",
        "|----------|-------------|------|----------------|-----|----|--------------|----|",
    ]

    sorted_plan = sorted(
        test_plan,
        key=lambda x: (
            x["platform"],
            x["k8s_version_actual"],
            x.get("architecture", "amd64"),
            x["pillar_version"],
            x.get("ubi_version", ""),
        ),
    )

    for t in sorted_plan:
        arch = t.get("architecture", "amd64")
        cw = "Yes" if t["cluster_wide"] == "YES" else "No"
        ubi = t.get("ubi_version", "")
        lines.append(
            f"| {t['platform']} | {t['k8s_version_actual']} | {arch} | {t['pillar_version']} | {ubi} | {cw} |  |  |"
        )

    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(
        description="Generate test plan from versions file"
    )
    parser.add_argument("versions_file", help="Path to versions file")
    parser.add_argument(
        "--branch",
        help="Operator branch to test (default: release-{IMAGE_OPERATOR tag})",
    )
    args = parser.parse_args()

    if not Path(args.versions_file).exists():
        print(f"Error: File '{args.versions_file}' not found")
        return 1

    versions = parse_versions_file(args.versions_file)
    db_type = detect_db_type(versions)

    if not db_type:
        print("Error: Could not detect database type")
        return 1

    operator = DB_TYPE_TO_OPERATOR[db_type]
    try:
        git_branch = derive_git_branch(versions, args.branch)
    except ValueError as exc:
        print(f"Error: {exc}")
        return 1

    test_plan = generate_test_plan(args.versions_file)
    if not test_plan:
        return 1

    with open("test_plan.json", "w") as f:
        json.dump(
            {
                "schema_version": 1,
                "operator": operator,
                "git_branch": git_branch,
                "generated_at": datetime.now(timezone.utc).isoformat(),
                "generator": {
                    "version": GENERATOR_VERSION,
                    "repository_revision": repository_revision(),
                    "versions_sha256": hashlib.sha256(
                        Path(args.versions_file).read_bytes()
                    ).hexdigest(),
                },
                "cells": test_plan,
            },
            f,
            indent=2,
        )
        f.write("\n")
    print("Saved: test_plan.json")

    md_content = [
        generate_version_info(versions, db_type),
        "",
        "---",
        "",
        generate_markdown_table(test_plan),
    ]

    full_md = "\n".join(md_content)
    with open("test_plan.md", "w") as f:
        f.write(full_md)
    print("Saved: test_plan.md")

    print("\n" + "=" * 80)
    print(full_md)

    return 0


if __name__ == "__main__":
    exit(main())
