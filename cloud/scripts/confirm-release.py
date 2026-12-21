#!/usr/bin/env python3
"""Verify that operator, Helm chart, and version-service releases are in sync."""

import argparse
import difflib
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import yaml


HELM_METADATA_PREFIXES = ("helm.sh/", "meta.helm.sh/")
CRD_DIFF_MAX_LINES = 100

OPERATOR_REPOSITORIES = {
    "psmdb": "percona-server-mongodb-operator",
    "pxc": "percona-xtradb-cluster-operator",
    "ps": "percona-server-mysql-operator",
    "pg": "percona-postgresql-operator",
}

VS_ENDPOINTS = {
    "development": "https://check-dev.percona.com/versions/v1",
    "production": "https://check.percona.com/versions/v1",
}

DOCKER_HUB_API = "https://hub.docker.com/v2/repositories"
DOCKER_HUB_PREFIXES = (
    "docker.io/",
    "index.docker.io/",
    "registry-1.docker.io/",
)

GITHUB_API = "https://api.github.com"
HELM_CHARTS_REPO = "percona/percona-helm-charts"
POST_RELEASE_TAG_REPOS = (
    ("percona-docker", "percona/percona-docker"),
    ("jenkins-pipelines", "Percona-Lab/jenkins-pipelines"),
)
DOCS_RELEASE_NOTES_URLS = {
    "psmdb": "https://docs.percona.com/percona-operator-for-mongodb/latest/RN/index.html",
    "pxc": "https://docs.percona.com/percona-operator-for-xtradb-cluster/latest/ReleaseNotes/index.html",
    "ps": "https://docs.percona.com/percona-operator-for-mysql/latest/ReleaseNotes/index.html",
    "pg": "https://docs.percona.com/percona-operator-for-postgresql/latest/ReleaseNotes/index.html",
}
OPERATORHUB_REPOS = (
    (
        "community-operators-prod",
        "redhat-openshift-ecosystem/community-operators-prod",
        "",
    ),
    (
        "certified-operators",
        "redhat-openshift-ecosystem/certified-operators",
        "-certified",
    ),
    (
        "k8s-operatorhub",
        "k8s-operatorhub/community-operators",
        "",
    ),
)


def log(section: str, message: str) -> None:
    print(f"[{section}] {message}", file=sys.stderr, flush=True)


def log_list(section: str, label: str, items: Iterable[str]) -> None:
    values = list(items)
    log(section, f"{label} ({len(values)}):")
    if not values:
        log(section, "  (none)")
        return
    for item in values:
        log(section, f"  - {item}")


def load_yaml_docs(path: Path) -> List[Any]:
    with path.open() as stream:
        return [doc for doc in yaml.safe_load_all(stream) if doc is not None]


def render_helm_template(
    chart_dir: Path,
    set_args: Optional[List[str]] = None,
    include_crds: bool = False,
) -> List[Any]:
    command = ["helm", "template", "release-name", str(chart_dir)]
    for value in set_args or []:
        command.extend(["--set", value])
    if include_crds:
        command.append("--include-crds")

    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or "helm template failed")
    return [doc for doc in yaml.safe_load_all(result.stdout) if doc is not None]


def without_helm_keys(mapping: Optional[Dict[str, Any]]) -> Dict[str, Any]:
    return {
        key: value
        for key, value in (mapping or {}).items()
        if not key.startswith(HELM_METADATA_PREFIXES)
    }


def normalize_crd(doc: Dict[str, Any]) -> Dict[str, Any]:
    metadata = doc.get("metadata", {})
    return {
        "apiVersion": doc.get("apiVersion"),
        "kind": doc.get("kind"),
        "metadata": {
            "name": metadata.get("name"),
            "annotations": without_helm_keys(metadata.get("annotations")),
            "labels": without_helm_keys(metadata.get("labels")),
        },
        "spec": doc.get("spec"),
    }


def documents_by_kind(docs: Iterable[Any], kind: str) -> List[Dict[str, Any]]:
    return [doc for doc in docs if isinstance(doc, dict) and doc.get("kind") == kind]


def first_document(docs: Iterable[Any], kind: str) -> Optional[Dict[str, Any]]:
    return next(iter(documents_by_kind(docs, kind)), None)


def main_rbac_document(docs: Iterable[Any], kind: str) -> Optional[Dict[str, Any]]:
    return next(
        (
            doc
            for doc in documents_by_kind(docs, kind)
            if not doc.get("metadata", {}).get("name", "").endswith("-leaderelection")
        ),
        None,
    )


def crds_by_name(docs: Iterable[Any]) -> Dict[str, Any]:
    result = {}
    for doc in documents_by_kind(docs, "CustomResourceDefinition"):
        name = doc.get("metadata", {}).get("name", "<unknown>")
        result[name] = normalize_crd(doc)
    return result


def load_chart_crds(chart_dir: Path) -> List[Any]:
    crd_dir = chart_dir / "crds"
    crd_files = []
    if crd_dir.exists():
        crd_files = sorted(crd_dir.glob("*.yaml")) + sorted(crd_dir.glob("*.yml"))

    if crd_files:
        docs = []
        for path in crd_files:
            docs.extend(load_yaml_docs(path))
        return docs

    return render_helm_template(chart_dir, include_crds=True)


def classify_crds(
    source: Dict[str, Any], target: Dict[str, Any]
) -> Tuple[List[str], List[str], List[str], List[str]]:
    missing = sorted(source.keys() - target.keys())
    extra = sorted(target.keys() - source.keys())
    identical = []
    different = []
    for name in sorted(source.keys() & target.keys()):
        if source[name] == target[name]:
            identical.append(name)
        else:
            different.append(name)
    return identical, missing, extra, different


def crd_diff(name: str, source_label: str, target_label: str, source: Any, target: Any) -> str:
    return unified_diff(
        f"CRD diff {name} ({source_label} vs {target_label})",
        source_label,
        target_label,
        yaml.safe_dump(source, sort_keys=True).splitlines(),
        yaml.safe_dump(target, sort_keys=True).splitlines(),
        CRD_DIFF_MAX_LINES,
    )


def compare_crds(
    source_label: str,
    source: Dict[str, Any],
    target_label: str,
    target: Dict[str, Any],
) -> Tuple[List[str], List[str]]:
    identical, missing, extra, different = classify_crds(source, target)
    log_list("CRDs", f"{target_label} CRDs", sorted(target))
    log_list("CRDs", "identical", identical)
    log_list("CRDs", f"only in {source_label}", missing)
    log_list("CRDs", f"only in {target_label}", extra)
    log_list("CRDs", "content differs", different)
    errors = [
        f"CRD '{name}' is present in {source_label} but missing from {target_label}"
        for name in missing
    ]
    errors.extend(
        f"CRD '{name}' is present in {target_label} but missing from {source_label}"
        for name in extra
    )
    errors.extend(
        f"CRD '{name}' differs between {source_label} and {target_label}"
        for name in different
    )
    diffs = [
        crd_diff(name, source_label, target_label, source[name], target[name])
        for name in different
    ]
    return errors, diffs


def load_helm_crds(
    chart_dir: Path, chart_name: str
) -> Tuple[Optional[Dict[str, Any]], List[str]]:
    log("CRDs", f"helm chart: {chart_dir}")
    if not chart_dir.exists():
        log("CRDs", f"helm chart '{chart_name}' is missing")
        return None, [f"Missing Helm chart: {chart_dir}"]
    try:
        helm_crds = crds_by_name(load_chart_crds(chart_dir))
    except RuntimeError as exc:
        log("CRDs", f"failed to load CRDs from '{chart_name}': {exc}")
        return None, [f"Failed to render Helm chart '{chart_name}' for CRDs: {exc}"]
    if not helm_crds:
        log("CRDs", f"no CRDs found in helm chart '{chart_name}'")
        return None, [f"No CRDs found in Helm chart '{chart_name}'"]
    return helm_crds, []


def crd_chart_names(helm_dir: Path, abbrev: str) -> List[str]:
    crds_chart = f"{abbrev}-operator-crds"
    names = [f"{abbrev}-operator"]
    if (helm_dir / "charts" / crds_chart).exists():
        names.append(crds_chart)
    return names


def check_crds(
    operator_dir: Path, helm_dir: Path, abbrev: str
) -> Tuple[List[str], List[str]]:
    operator_path = operator_dir / "deploy" / "crd.yaml"
    log("CRDs", f"operator: {operator_path}")
    if not operator_path.exists():
        log("CRDs", "operator CRD file is missing")
        return [f"Missing CRD file in operator repo: {operator_path}"], []

    operator_crds = crds_by_name(load_yaml_docs(operator_path))
    log_list("CRDs", "operator CRDs", sorted(operator_crds))
    if not operator_crds:
        return [f"No CRDs found in operator repo: {operator_path}"], []

    errors: List[str] = []
    diffs: List[str] = []
    for bundle in ("bundle.yaml", "cw-bundle.yaml"):
        bundle_path = operator_dir / "deploy" / bundle
        log("CRDs", f"operator bundle: {bundle_path}")
        if not bundle_path.exists():
            errors.append(f"Missing {bundle} in operator repo: {bundle_path}")
            continue
        bundle_errors, bundle_diffs = compare_crds(
            "operator crd.yaml",
            operator_crds,
            f"operator {bundle}",
            crds_by_name(load_yaml_docs(bundle_path)),
        )
        errors.extend(bundle_errors)
        diffs.extend(bundle_diffs)

    for chart_name in crd_chart_names(helm_dir, abbrev):
        helm_crds, chart_errors = load_helm_crds(helm_dir / "charts" / chart_name, chart_name)
        if helm_crds is None:
            errors.extend(chart_errors)
            continue
        chart_errors, chart_diffs = compare_crds(
            "operator crd.yaml", operator_crds, f"helm chart '{chart_name}'", helm_crds
        )
        errors.extend(chart_errors)
        diffs.extend(chart_diffs)
    return errors, diffs


def dict_image_ref(value: Any) -> Optional[str]:
    if not isinstance(value, dict):
        return None
    repository = value.get("repository")
    tag = value.get("tag")
    if repository and tag:
        return f"{repository}:{tag}"
    return None


def image_ref(key: str, value: Any) -> Optional[str]:
    if key != "image":
        return None
    if isinstance(value, str):
        return value or None
    return dict_image_ref(value)


def nested_path(prefix: str, key: str) -> str:
    return f"{prefix}.{key}" if prefix else key


def walk_images(tree: Any, prefix: str, found: Dict[str, str]) -> None:
    if isinstance(tree, list):
        for value in tree:
            walk_images(value, prefix, found)
        return
    if not isinstance(tree, dict):
        return
    for key, value in tree.items():
        path = nested_path(prefix, key)
        image = image_ref(key, value)
        if image:
            found[path] = image
            continue
        walk_images(value, path, found)


def collect_images_with_paths(tree: Any) -> Dict[str, str]:
    found: Dict[str, str] = {}
    walk_images(tree, "", found)
    return found


def collect_images(tree: Any) -> Set[str]:
    return set(collect_images_with_paths(tree).values())


def collect_init_images(tree: Any) -> Set[str]:
    found: Set[str] = set()
    if isinstance(tree, list):
        for value in tree:
            found |= collect_init_images(value)
    elif isinstance(tree, dict):
        for key, value in tree.items():
            if key == "initImage" and isinstance(value, str) and value:
                found.add(value)
            else:
                found |= collect_init_images(value)
    return found


def check_images(
    cr_path: Path, values_path: Path, version: Optional[str] = None
) -> Tuple[List[str], Set[str]]:
    log("Images", f"operator cr.yaml: {cr_path}")
    log("Images", f"helm values.yaml: {values_path}")
    if not cr_path.exists():
        log("Images", "cr.yaml is missing")
        return [f"Missing cr.yaml in operator repo: {cr_path}"], set()
    if not values_path.exists():
        log("Images", "values.yaml is missing")
        return [f"Missing values.yaml in Helm charts repo: {values_path}"], set()

    cr_docs = load_yaml_docs(cr_path)
    values_docs = load_yaml_docs(values_path)
    operator_images = collect_images(cr_docs)
    helm_images = collect_images(values_docs)
    only_operator = sorted(operator_images - helm_images)
    only_helm = sorted(helm_images - operator_images)
    log_list("Images", "cr.yaml", sorted(operator_images))
    log_list("Images", "values.yaml", sorted(helm_images))
    log_list("Images", "in both", sorted(operator_images & helm_images))
    log_list("Images", "only in cr.yaml", only_operator)
    log_list("Images", "only in values.yaml", only_helm)
    errors = [
        f"Image '{image}' is used in cr.yaml but not found in Helm values.yaml"
        for image in only_operator
    ]
    errors.extend(
        f"Image '{image}' is used in Helm values.yaml but not found in cr.yaml"
        for image in only_helm
    )

    cr_init_images = collect_init_images(cr_docs)
    helm_init_images = collect_init_images(values_docs)
    if cr_init_images and helm_init_images and cr_init_images != helm_init_images:
        errors.append(
            f"initImage differs between cr.yaml ({sorted(cr_init_images)}) "
            f"and Helm values.yaml ({sorted(helm_init_images)})"
        )
    if version:
        for source, init_images in (("cr.yaml", cr_init_images), ("Helm values.yaml", helm_init_images)):
            for init_image in sorted(init_images):
                if not init_image.endswith(f":{version}"):
                    errors.append(
                        f"initImage '{init_image}' in {source} does not match release version {version}"
                    )

    return errors, operator_images | helm_images


def normalize_image(image: str) -> str:
    image = image.strip()
    if "@" in image:
        image = image.split("@", 1)[0]
    for prefix in DOCKER_HUB_PREFIXES:
        if image.startswith(prefix):
            image = image[len(prefix):]
            break
    if image.startswith("library/"):
        image = image[len("library/"):]
    return image


def recommended_image(node: Dict[str, Any]) -> Optional[str]:
    if node.get("status") != "recommended":
        return None
    image_path = node.get("image_path") or node.get("imagePath")
    if not image_path:
        return None
    return normalize_image(image_path)


def collect_recommended_images(node: Any, found: Optional[Set[str]] = None) -> Set[str]:
    if found is None:
        found = set()
    if isinstance(node, dict):
        image = recommended_image(node)
        if image:
            found.add(image)
        for value in node.values():
            collect_recommended_images(value, found)
    elif isinstance(node, list):
        for value in node:
            collect_recommended_images(value, found)
    return found


def images_missing_from_recommended(images: Set[str], recommended: Set[str]) -> List[str]:
    return sorted(
        image for image in images if normalize_image(image) not in recommended
    )


def log_recommended_comparison(
    section: str, images: Set[str], recommended: Set[str], missing: List[str]
) -> None:
    log_list(section, "release images", sorted(images))
    log_list(section, "recommended images", sorted(recommended))
    matched = []
    for image in sorted(images):
        normalized = normalize_image(image)
        if normalized in recommended:
            if image == normalized:
                matched.append(image)
            else:
                matched.append(f"{image} -> {normalized}")
    log_list(section, "matched as recommended", matched)
    log_list(section, "not marked recommended", missing)


def check_vs_recommended(
    images: Set[str], vs_path: Path, label: str = "VS JSON"
) -> Tuple[List[str], Optional[str]]:
    log(label, f"file: {vs_path}")
    if not vs_path.exists():
        log(label, "file not found, skipping")
        return [], f"Version-service file not found ({vs_path}); skipping this check"

    with vs_path.open() as stream:
        recommended = collect_recommended_images(json.load(stream))
    missing = images_missing_from_recommended(images, recommended)
    log_recommended_comparison(label, images, recommended, missing)
    errors = [
        f"Image '{image}' is not marked 'recommended' in the version-service JSON"
        for image in missing
    ]
    return errors, None


def fetch_json(url: str) -> Any:
    headers = {"Accept": "application/json", "User-Agent": "confirm-release"}
    if url.startswith(f"{GITHUB_API}/"):
        headers["Accept"] = "application/vnd.github+json"
        token = os.environ.get("GITHUB_TOKEN")
        if token:
            headers["Authorization"] = f"Bearer {token}"
    request = Request(url, headers=headers)
    with urlopen(request, timeout=30) as response:
        return json.load(response)


def fetch_release_cr_images(abbrev: str, version: str) -> Tuple[Set[str], Optional[str]]:
    repo = OPERATOR_REPOSITORIES[abbrev]
    url = f"https://raw.githubusercontent.com/percona/{repo}/v{version}/deploy/cr.yaml"
    log("VS post", f"GET {url}")
    try:
        request = Request(url, headers={"User-Agent": "confirm-release"})
        with urlopen(request, timeout=30) as response:
            docs = [doc for doc in yaml.safe_load_all(response.read()) if doc is not None]
        images = collect_images(docs)
    except (HTTPError, URLError, TimeoutError, yaml.YAMLError) as exc:
        log("VS post", f"could not load cr.yaml from tag v{version}: {exc}")
        return set(), f"Could not load deploy/cr.yaml from tag v{version} ({url}): {exc}"
    if not images:
        log("VS post", f"no images found in cr.yaml from tag v{version}")
        return set(), f"No images found in deploy/cr.yaml at tag v{version}: {url}"
    return images, None


def check_live_vs(
    images: Set[str],
    abbrev: str,
    version: str,
    environment: str,
    base_url: str,
    cr_error: Optional[str] = None,
) -> List[str]:
    url = f"{base_url.rstrip('/')}/{abbrev}-operator/{version}"
    section = f"VS {environment}"
    log(section, f"GET {url}")
    try:
        payload = fetch_json(url)
    except HTTPError as exc:
        log(section, f"HTTP {exc.code}")
        return [f"{environment} endpoint returned HTTP {exc.code}: {url}"]
    except (URLError, TimeoutError, json.JSONDecodeError) as exc:
        log(section, f"request failed: {exc}")
        return [f"{environment} endpoint request failed ({url}): {exc}"]

    versions = payload.get("versions") if isinstance(payload, dict) else None
    if not versions:
        log(section, "endpoint returned no versions")
        return [f"{environment} endpoint has no data for {abbrev}-operator {version}: {url}"]

    recommended = collect_recommended_images(payload)
    if not recommended:
        log(section, "endpoint returned no recommended images")
        return [f"{environment} endpoint has no recommended images for {abbrev}-operator {version}: {url}"]

    if cr_error or not images:
        log_list(section, "recommended images", sorted(recommended))
        reason = cr_error or f"no release images available to compare for {abbrev}-operator {version}"
        return [f"Cannot verify {environment} endpoint recommended images: {reason}"]

    missing = images_missing_from_recommended(images, recommended)
    log_recommended_comparison(section, images, recommended, missing)
    return [
        f"Image '{image}' is not marked 'recommended' in the {environment} endpoint"
        for image in missing
    ]


def docker_hub_tag(namespace: str, repository: str, tag: str) -> Tuple[bool, Optional[str], Optional[str]]:
    url = f"{DOCKER_HUB_API}/{namespace}/{repository}/tags/{tag}"
    try:
        payload = fetch_json(url)
    except HTTPError as exc:
        if exc.code == 404:
            return False, None, None
        return False, None, f"Docker Hub returned HTTP {exc.code} for {namespace}/{repository}:{tag}"
    except (URLError, TimeoutError, json.JSONDecodeError) as exc:
        return False, None, f"Docker Hub request failed for {namespace}/{repository}:{tag}: {exc}"
    return True, payload.get("digest"), None


def check_docker_hub_image(
    namespace: str, abbrev: str, tag: str, kind: str
) -> Tuple[List[str], List[str], Optional[str], str]:
    repository = OPERATOR_REPOSITORIES[abbrev]
    image = f"{namespace}/{repository}:{tag}"
    exists, digest, request_error = docker_hub_tag(namespace, repository, tag)
    log(kind, f"{image}: exists={exists} digest={digest or '(none)'}")
    errors = []
    details = []
    if request_error:
        log(kind, f"{image}: {request_error}")
        errors.append(request_error)
    elif not exists:
        errors.append(f"{kind} does not exist: {image}")
    elif not digest:
        errors.append(f"Docker Hub did not return a digest for {kind.lower()}: {image}")
    else:
        details.append(f"{image} digest {digest}")
    return errors, details, digest if exists else None, image


def check_bundle_image(
    namespace: str, abbrev: str, version: str
) -> Tuple[List[str], List[str], Optional[str], str]:
    return check_docker_hub_image(
        namespace, abbrev, f"{version}-community-bundle", "Bundle image"
    )


def check_operator_image(
    namespace: str, abbrev: str, version: str
) -> Tuple[List[str], List[str], Optional[str], str]:
    return check_docker_hub_image(namespace, abbrev, version, "Operator image")


def check_git_tag(repo: str, tag: str) -> Tuple[List[str], List[str]]:
    api_url = f"{GITHUB_API}/repos/{repo}/git/ref/tags/{tag}"
    web_url = f"https://github.com/{repo}/releases/tag/{tag}"
    log("Git Tag", f"GET {api_url}")
    try:
        fetch_json(api_url)
    except HTTPError as exc:
        if exc.code == 404:
            log("Git Tag", f"{repo}: tag '{tag}' not found")
            return [f"Tag '{tag}' not found in {repo}: {web_url}"], []
        log("Git Tag", f"{repo}: HTTP {exc.code}")
        return [f"GitHub API returned HTTP {exc.code} for {repo} tag '{tag}'"], []
    except (URLError, TimeoutError, json.JSONDecodeError) as exc:
        log("Git Tag", f"{repo}: request failed: {exc}")
        return [f"GitHub API request failed for {repo} tag '{tag}': {exc}"], []
    log("Git Tag", f"{repo}: found tag '{tag}'")
    return [], [web_url]


def check_docs_release_notes(abbrev: str, version: str) -> Tuple[List[str], List[str]]:
    url = DOCS_RELEASE_NOTES_URLS[abbrev]
    log("Docs", f"GET {url}")
    try:
        request = Request(url, headers={"User-Agent": "confirm-release"})
        with urlopen(request, timeout=30) as response:
            body = response.read().decode("utf-8", errors="replace")
    except HTTPError as exc:
        log("Docs", f"HTTP {exc.code}")
        return [f"Documentation release notes returned HTTP {exc.code}: {url}"], []
    except (URLError, TimeoutError) as exc:
        log("Docs", f"request failed: {exc}")
        return [f"Documentation release notes request failed ({url}): {exc}"], []

    if not re.search(rf"(?<![\d.]){re.escape(version)}(?![\d.])", body):
        log("Docs", f"version {version} not found on {url}")
        return [f"Version {version} is not listed in documentation release notes: {url}"], []

    log("Docs", f"version {version} found on {url}")
    return [], [url]


def check_image_digests(
    lab_image: str,
    lab_digest: Optional[str],
    prod_image: str,
    prod_digest: Optional[str],
    kind: str,
) -> Tuple[List[str], List[str], Optional[str]]:
    if not lab_digest or not prod_digest:
        reason = f"one or both {kind.lower()}s are missing a digest"
        log(kind, f"digest comparison skipped: {reason}")
        return [], [], reason

    if lab_digest != prod_digest:
        log(kind, f"digests differ: {lab_digest} vs {prod_digest}")
        return (
            [
                f"{kind} digests differ: {lab_image}={lab_digest}, "
                f"{prod_image}={prod_digest}"
            ],
            [],
            None,
        )

    log(kind, f"digests match: {lab_digest}")
    return [], [f"Both {kind.lower()}s use digest {lab_digest}"], None


def check_operatorhub_bundle(
    repo: str, dir_suffix: str, abbrev: str, version: str
) -> Tuple[List[str], List[str]]:
    operator_dir = f"{OPERATOR_REPOSITORIES[abbrev]}{dir_suffix}"
    path = f"operators/{operator_dir}/{version}"
    api_url = f"{GITHUB_API}/repos/{repo}/contents/{path}?ref=main"
    web_url = f"https://github.com/{repo}/tree/main/{path}"
    log("OperatorHub", f"GET {api_url}")
    try:
        payload = fetch_json(api_url)
    except HTTPError as exc:
        if exc.code == 404:
            log("OperatorHub", f"{repo}: bundle not found at {path}")
            return [f"Bundle not found in {repo}: {web_url}"], []
        log("OperatorHub", f"{repo}: HTTP {exc.code}")
        return [f"GitHub API returned HTTP {exc.code} for {repo} ({path})"], []
    except (URLError, TimeoutError, json.JSONDecodeError) as exc:
        log("OperatorHub", f"{repo}: request failed: {exc}")
        return [f"GitHub API request failed for {repo} ({path}): {exc}"], []

    if not isinstance(payload, list) or not payload:
        log("OperatorHub", f"{repo}: empty or non-directory at {path}")
        return [f"Bundle directory is empty or invalid in {repo}: {web_url}"], []

    log("OperatorHub", f"{repo}: found {len(payload)} entries at {path}")
    return [], [web_url]


def check_github_release(
    repo: str, tag: str, section: str
) -> Tuple[List[str], List[str]]:
    api_url = f"{GITHUB_API}/repos/{repo}/releases/tags/{tag}"
    log(section, f"GET {api_url}")
    try:
        payload = fetch_json(api_url)
    except HTTPError as exc:
        if exc.code == 404:
            log(section, f"{repo}: release '{tag}' not found")
            return [f"Release '{tag}' is not published in {repo}"], []
        log(section, f"{repo}: HTTP {exc.code} for '{tag}'")
        return [f"GitHub API returned HTTP {exc.code} checking release '{tag}' in {repo}"], []
    except (URLError, TimeoutError, json.JSONDecodeError) as exc:
        log(section, f"{repo}: request failed for '{tag}': {exc}")
        return [f"GitHub API request failed checking release '{tag}' in {repo}: {exc}"], []

    if not isinstance(payload, dict):
        return [f"Unexpected GitHub API response checking release '{tag}' in {repo}"], []
    if payload.get("draft"):
        log(section, f"{repo}: release '{tag}' is a draft")
        return [f"Release '{tag}' in {repo} is still a draft"], []
    if payload.get("prerelease"):
        log(section, f"{repo}: release '{tag}' is a prerelease")
        return [f"Release '{tag}' in {repo} is marked as prerelease"], []

    release_url = payload.get("html_url") or f"https://github.com/{repo}/releases/tag/{tag}"
    log(section, f"{repo}: release '{tag}' is published ({release_url})")
    return [], [f"{tag}: {release_url}"]


def check_operator_release(abbrev: str, version: str) -> Tuple[List[str], List[str]]:
    repo = f"percona/{OPERATOR_REPOSITORIES[abbrev]}"
    return check_github_release(repo, f"v{version}", "Operator Release")


def check_helm_chart_releases(abbrev: str, version: str) -> Tuple[List[str], List[str]]:
    api_url = f"{GITHUB_API}/repos/{HELM_CHARTS_REPO}/contents/charts?ref=main"
    log("Helm Releases", f"GET {api_url}")
    try:
        entries = fetch_json(api_url)
    except HTTPError as exc:
        log("Helm Releases", f"HTTP {exc.code} listing charts")
        return [f"GitHub API returned HTTP {exc.code} listing charts in {HELM_CHARTS_REPO}"], []
    except (URLError, TimeoutError, json.JSONDecodeError) as exc:
        log("Helm Releases", f"request failed listing charts: {exc}")
        return [f"GitHub API request failed listing charts in {HELM_CHARTS_REPO}: {exc}"], []

    charts = sorted(
        entry["name"]
        for entry in (entries if isinstance(entries, list) else [])
        if isinstance(entry, dict)
        and entry.get("type") == "dir"
        and entry.get("name", "").startswith(f"{abbrev}-")
    )
    log_list("Helm Releases", "related charts", charts)
    if not charts:
        return [f"No charts matching '{abbrev}-*' found in {HELM_CHARTS_REPO}"], []

    errors: List[str] = []
    details: List[str] = []
    for chart in charts:
        chart_errors, chart_details = check_github_release(
            HELM_CHARTS_REPO, f"{chart}-{version}", "Helm Releases"
        )
        errors.extend(chart_errors)
        details.extend(chart_details)
    return errors, details


def parse_readme_row(line: str) -> Optional[Tuple[str, str]]:
    if not line.startswith("|") or "---" in line:
        return None
    cells = [cell.strip() for cell in line.strip("|").split("|")]
    if len(cells) < 3:
        return None
    parameter = re.sub(r"[`~]", "", cells[0]).strip()
    default = cells[-1].replace("`", "").strip()
    if not parameter or parameter.lower() == "parameter":
        return None
    return parameter, default


def parse_readme_table(path: Path) -> Dict[str, str]:
    rows = {}
    for raw_line in path.read_text().splitlines():
        row = parse_readme_row(raw_line.strip())
        if row:
            parameter, default = row
            rows[parameter] = default
    return rows


def readme_image_part(parameter: str) -> Optional[Tuple[str, str]]:
    if parameter.endswith(".image.repository") or parameter == "image.repository":
        return parameter[: -len(".repository")], "repository"
    if parameter.endswith(".image.tag") or parameter == "image.tag":
        return parameter[: -len(".tag")], "tag"
    return None


def is_image_parameter(parameter: str) -> bool:
    return parameter.endswith(".image") or parameter == "image"


def composed_readme_images(parts: Dict[str, Dict[str, str]]) -> Dict[str, str]:
    images = {}
    for base, values in parts.items():
        repository = values.get("repository")
        tag = values.get("tag")
        if repository and tag:
            images[base] = f"{repository}:{tag}"
    return images


def readme_images(rows: Dict[str, str]) -> Dict[str, str]:
    images = {}
    parts: Dict[str, Dict[str, str]] = {}
    for parameter, default in rows.items():
        part = readme_image_part(parameter)
        if part:
            base, field = part
            parts.setdefault(base, {})[field] = default
            continue
        if default and is_image_parameter(parameter):
            images[parameter] = default
    images.update(composed_readme_images(parts))
    return images


def compare_readme_images(
    values_images: Dict[str, str], documented: Dict[str, str]
) -> Tuple[List[str], List[str], List[str], List[str]]:
    errors = []
    matching = []
    missing = []
    mismatched = []
    for path, image in sorted(values_images.items()):
        documented_image = documented.get(path)
        if documented_image is None:
            missing.append(f"{path} = {image}")
            errors.append(
                f"values.yaml image '{image}' at '{path}' is not documented in README.md"
            )
        elif documented_image != image:
            mismatched.append(f"{path}: values.yaml={image} README.md={documented_image}")
            errors.append(
                f"values.yaml image at '{path}' is '{image}' but README.md documents "
                f"'{documented_image}'"
            )
        else:
            matching.append(f"{path} = {image}")
    return errors, matching, missing, mismatched


def check_readme_images(values_path: Path, readme_path: Path) -> List[str]:
    log("README", f"values.yaml: {values_path}")
    log("README", f"README.md: {readme_path}")
    if not values_path.exists():
        log("README", "values.yaml is missing")
        return [f"Missing values.yaml in Helm charts repo: {values_path}"]
    if not readme_path.exists():
        log("README", "README.md is missing")
        return [f"Missing README.md in Helm charts repo: {readme_path}"]

    values_images: Dict[str, str] = {}
    for doc in load_yaml_docs(values_path):
        values_images.update(collect_images_with_paths(doc))
    documented = readme_images(parse_readme_table(readme_path))
    log_list(
        "README",
        "values.yaml images",
        [f"{path} = {image}" for path, image in sorted(values_images.items())],
    )
    log_list(
        "README",
        "README.md images",
        [f"{path} = {image}" for path, image in sorted(documented.items())],
    )

    errors, matching, missing, mismatched = compare_readme_images(
        values_images, documented
    )
    log_list("README", "matching", matching)
    log_list("README", "missing from README.md", missing)
    log_list("README", "value mismatch", mismatched)
    return errors


def unified_diff(
    title: str,
    operator_label: str,
    helm_label: str,
    operator_lines: List[str],
    helm_lines: List[str],
    max_lines: Optional[int] = None,
) -> str:
    lines = list(
        difflib.unified_diff(
            operator_lines,
            helm_lines,
            fromfile=operator_label,
            tofile=helm_label,
            lineterm="",
        )
    )
    if max_lines and len(lines) > max_lines:
        lines = lines[:max_lines] + [f"... {len(lines) - max_lines} more diff line(s)"]
    return f"  --- {title} ---\n" + "\n".join(f"    {line}" for line in lines)


Permission = Tuple[str, str, str, Tuple[str, ...]]


def resource_permissions(rule: Dict[str, Any]) -> Set[Permission]:
    verbs = rule.get("verbs") or []
    names = tuple(sorted(rule.get("resourceNames") or []))
    return {
        (api_group, resource, verb, names)
        for api_group in rule.get("apiGroups") or [""]
        for resource in rule.get("resources") or []
        for verb in verbs
    }


def non_resource_permissions(rule: Dict[str, Any]) -> Set[Permission]:
    verbs = rule.get("verbs") or []
    return {
        ("<non-resource>", url, verb, ())
        for url in rule.get("nonResourceURLs") or []
        for verb in verbs
    }


def normalize_permissions(rules: Any) -> Set[Permission]:
    permissions: Set[Permission] = set()
    for rule in rules or []:
        permissions |= resource_permissions(rule)
        permissions |= non_resource_permissions(rule)
    return permissions


def permission_lines(permissions: Set[Permission]) -> List[str]:
    lines = []
    for api_group, resource, verb, resource_names in sorted(permissions):
        group = api_group or '""'
        suffix = f" resourceNames={','.join(resource_names)}" if resource_names else ""
        lines.append(f"{group}/{resource}: {verb}{suffix}")
    return lines


def load_rbac_docs(
    kind: str,
    mode: str,
    operator_path: Path,
    chart_dir: Path,
    set_args: List[str],
) -> Tuple[Optional[Dict[str, Any]], Optional[Dict[str, Any]], List[str]]:
    if not operator_path.exists():
        log("RBAC", f"{mode}: operator file is missing")
        return None, None, [f"Missing {mode} RBAC file in operator repo: {operator_path}"]
    operator_doc = main_rbac_document(load_yaml_docs(operator_path), kind)
    if operator_doc is None:
        log("RBAC", f"{mode}: no {kind} in {operator_path.name}")
        return None, None, [f"No {kind} found in operator repo's {operator_path.name}"]
    try:
        helm_doc = main_rbac_document(render_helm_template(chart_dir, set_args), kind)
    except RuntimeError as exc:
        log("RBAC", f"{mode}: helm template failed: {exc}")
        return None, None, [f"Failed to render Helm chart for {mode} RBAC: {exc}"]
    if helm_doc is None:
        log("RBAC", f"{mode}: helm chart did not render a {kind}")
        return None, None, [f"Helm chart did not render a {kind} in {mode} mode"]
    return operator_doc, helm_doc, []


def rbac_mismatch(
    mode: str,
    operator_path: Path,
    kind: str,
    operator_permissions: Set[Permission],
    helm_permissions: Set[Permission],
) -> Tuple[List[str], List[str]]:
    if operator_permissions == helm_permissions:
        log("RBAC", f"{mode}: identical")
        return [], []
    log_list(
        "RBAC",
        f"{mode} missing from helm",
        permission_lines(operator_permissions - helm_permissions),
    )
    log_list(
        "RBAC",
        f"{mode} only in helm",
        permission_lines(helm_permissions - operator_permissions),
    )
    missing = len(operator_permissions - helm_permissions)
    extra = len(helm_permissions - operator_permissions)
    error = (
        f"RBAC ({mode}) differs: {missing} permission(s) missing from Helm and "
        f"{extra} permission(s) only in Helm"
    )
    diff = unified_diff(
        f"RBAC diff ({mode})",
        f"operator:{operator_path.name}",
        f"helm:rendered-{kind}",
        permission_lines(operator_permissions),
        permission_lines(helm_permissions),
    )
    return [error], [diff]


def check_rbac_mode(
    kind: str,
    mode: str,
    operator_path: Path,
    chart_dir: Path,
    set_args: List[str],
) -> Tuple[List[str], List[str]]:
    helm_args = ",".join(set_args) if set_args else "(defaults)"
    log("RBAC", f"{mode}: {operator_path} vs helm template {chart_dir} --set {helm_args}")
    operator_doc, helm_doc, errors = load_rbac_docs(
        kind, mode, operator_path, chart_dir, set_args
    )
    if errors:
        return errors, []
    operator_permissions = normalize_permissions(operator_doc.get("rules"))
    helm_permissions = normalize_permissions(helm_doc.get("rules"))
    log(
        "RBAC",
        f"{mode}: operator={len(operator_permissions)} permissions, "
        f"helm={len(helm_permissions)} permissions",
    )
    return rbac_mismatch(
        mode, operator_path, kind, operator_permissions, helm_permissions
    )


def check_rbac(
    operator_dir: Path, helm_dir: Path, abbrev: str
) -> Tuple[List[str], List[str]]:
    errors = []
    diffs = []
    chart_dir = helm_dir / "charts" / f"{abbrev}-operator"
    checks = [
        ("Role", "namespaced", operator_dir / "deploy" / "rbac.yaml", []),
        (
            "ClusterRole",
            "cluster-wide",
            operator_dir / "deploy" / "cw-rbac.yaml",
            ["watchAllNamespaces=true"],
        ),
    ]
    for kind, mode, operator_path, set_args in checks:
        mode_errors, mode_diffs = check_rbac_mode(
            kind, mode, operator_path, chart_dir, set_args
        )
        errors.extend(mode_errors)
        diffs.extend(mode_diffs)
    return errors, diffs


def operator_container(deployment: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    containers = (
        deployment.get("spec", {})
        .get("template", {})
        .get("spec", {})
        .get("containers", [])
        if deployment
        else []
    )
    return containers[0] if containers else None


def compact(value: Any) -> str:
    return json.dumps(value, sort_keys=True)


def env_value(entry: Dict[str, Any], namespace: Optional[str]) -> str:
    field_path = (entry.get("valueFrom") or {}).get("fieldRef", {}).get("fieldPath")
    if field_path:
        return f"fieldRef:{field_path}"
    if "valueFrom" in entry:
        return compact(entry["valueFrom"])
    value = entry.get("value", "")
    if namespace and value == namespace:
        return "fieldRef:metadata.namespace"
    return value


def env_lines(container: Dict[str, Any], namespace: Optional[str]) -> List[str]:
    entries = sorted(
        (entry for entry in container.get("env", []) if entry.get("name")),
        key=lambda entry: entry["name"],
    )
    return [f"env: {entry['name']}={env_value(entry, namespace)}" for entry in entries]


def port_lines(container: Dict[str, Any]) -> List[str]:
    ports = sorted(
        (entry.get("containerPort"), entry.get("protocol", "TCP"))
        for entry in container.get("ports", [])
    )
    return [f"port: {port}/{protocol}" for port, protocol in ports]


def probe_lines(container: Dict[str, Any]) -> List[str]:
    return [
        f"{probe_name}: {compact(container[probe_name])}"
        for probe_name in ("livenessProbe", "readinessProbe", "startupProbe")
        if container.get(probe_name)
    ]


def volume_type(volume: Optional[Dict[str, Any]]) -> str:
    if not isinstance(volume, dict):
        return "unknown"
    keys = [key for key in volume if key != "name"]
    return ",".join(sorted(keys)) if keys else "unknown"


def mount_lines(pod_spec: Dict[str, Any], container: Dict[str, Any]) -> List[str]:
    volumes_by_name = {
        vol["name"]: vol
        for vol in (pod_spec.get("volumes") or [])
        if isinstance(vol, dict) and vol.get("name")
    }
    mounts = sorted(
        (
            entry.get("mountPath", ""),
            volume_type(volumes_by_name.get(entry.get("name", ""))),
            bool(entry.get("readOnly", False)),
        )
        for entry in (container.get("volumeMounts") or [])
        if isinstance(entry, dict) and entry.get("mountPath")
    )
    return [
        f"volumeMount: {path} (type={vtype}, readOnly={read_only})"
        for path, vtype, read_only in mounts
    ]


def deployment_lines(deployment: Dict[str, Any], container: Dict[str, Any]) -> List[str]:
    pod_spec = deployment.get("spec", {}).get("template", {}).get("spec", {})
    namespace = deployment.get("metadata", {}).get("namespace")
    return [
        f"name: {container.get('name')}",
        f"image: {container.get('image')}",
        f"imagePullPolicy: {container.get('imagePullPolicy')}",
        f"command: {container.get('command') or []}",
        f"args: {container.get('args') or []}",
        *env_lines(container, namespace),
        *port_lines(container),
        *probe_lines(container),
        *mount_lines(pod_spec, container),
        f"resources: {compact(container.get('resources') or {})}",
        f"securityContext: {compact(container.get('securityContext') or {})}",
        f"pod securityContext: {compact(pod_spec.get('securityContext') or {})}",
        f"terminationGracePeriodSeconds: {pod_spec.get('terminationGracePeriodSeconds')}",
    ]


def service_lines(service: Optional[Dict[str, Any]]) -> List[str]:
    if not service:
        return []
    ports = service.get("spec", {}).get("ports", [])
    return [
        f"service port: {port.get('port')} -> {port.get('targetPort')}"
        for port in sorted(ports, key=lambda item: (item.get("port"), str(item.get("targetPort"))))
    ]


def load_deployment_docs(
    mode: str, operator_path: Path, chart_dir: Path, set_args: List[str]
) -> Tuple[Optional[List[Any]], Optional[List[Any]], List[str]]:
    if not operator_path.exists():
        log("Deployment", f"{mode}: operator file is missing")
        return None, None, [f"Missing {mode} operator deployment: {operator_path}"]
    operator_docs = load_yaml_docs(operator_path)
    try:
        helm_docs = render_helm_template(chart_dir, set_args)
    except RuntimeError as exc:
        log("Deployment", f"{mode}: helm template failed: {exc}")
        return None, None, [f"Failed to render Helm chart for {mode} deployment: {exc}"]
    return operator_docs, helm_docs, []


def deployment_summaries(
    mode: str, operator_docs: List[Any], helm_docs: List[Any]
) -> Tuple[Optional[List[str]], Optional[List[str]], List[str]]:
    operator_deployment = first_document(operator_docs, "Deployment")
    helm_deployment = first_document(helm_docs, "Deployment")
    if operator_deployment is None or helm_deployment is None:
        log("Deployment", f"{mode}: Deployment is missing from operator or helm")
        return None, None, [
            f"Deployment ({mode}) is missing from operator repo or rendered Helm chart"
        ]
    operator_spec = operator_container(operator_deployment)
    helm_spec = operator_container(helm_deployment)
    if operator_spec is None or helm_spec is None:
        log("Deployment", f"{mode}: no operator container to compare")
        return None, None, [f"Deployment ({mode}) has no operator container to compare"]
    operator_summary = deployment_lines(operator_deployment, operator_spec) + service_lines(
        first_document(operator_docs, "Service")
    )
    helm_summary = deployment_lines(helm_deployment, helm_spec) + service_lines(
        first_document(helm_docs, "Service")
    )
    return operator_summary, helm_summary, []


def check_deployment_mode(
    mode: str, operator_path: Path, chart_dir: Path, set_args: List[str]
) -> Tuple[List[str], List[str]]:
    helm_args = ",".join(set_args) if set_args else "(defaults)"
    log(
        "Deployment",
        f"{mode}: {operator_path} vs helm template {chart_dir} --set {helm_args}",
    )
    operator_docs, helm_docs, errors = load_deployment_docs(
        mode, operator_path, chart_dir, set_args
    )
    if errors:
        return errors, []
    operator_summary, helm_summary, errors = deployment_summaries(
        mode, operator_docs, helm_docs
    )
    if errors:
        return errors, []
    log_list("Deployment", f"{mode} operator", operator_summary)
    log_list("Deployment", f"{mode} helm", helm_summary)
    if operator_summary == helm_summary:
        log("Deployment", f"{mode}: identical")
        return [], []
    log("Deployment", f"{mode}: differs")
    return (
        [f"Deployment ({mode}) differs between operator repo and rendered Helm chart"],
        [
            unified_diff(
                f"Deployment diff ({mode})",
                f"operator:{operator_path.name}",
                f"helm:rendered-deployment-{mode}",
                operator_summary,
                helm_summary,
            )
        ],
    )


def check_deployment(
    operator_dir: Path, helm_dir: Path, abbrev: str
) -> Tuple[List[str], List[str]]:
    errors = []
    diffs = []
    chart_dir = helm_dir / "charts" / f"{abbrev}-operator"
    checks = [
        ("namespaced", operator_dir / "deploy" / "operator.yaml", []),
        (
            "cluster-wide",
            operator_dir / "deploy" / "cw-operator.yaml",
            ["watchAllNamespaces=true"],
        ),
    ]
    for mode, operator_path, set_args in checks:
        mode_errors, mode_diffs = check_deployment_mode(
            mode, operator_path, chart_dir, set_args
        )
        errors.extend(mode_errors)
        diffs.extend(mode_diffs)
    return errors, diffs


def print_group(name: str) -> None:
    print(f"\n{'=' * 80}")
    print(name)
    print("=" * 80)


def print_section(
    name: str,
    errors: List[str],
    diffs: Optional[List[str]] = None,
    details: Optional[List[str]] = None,
) -> None:
    print(f"\n{name}: {'OK' if not errors else 'MISMATCH'}")
    for detail in details or []:
        print(f"  - {detail}")
    for error in errors:
        print(f"  - {error}")
    for diff in diffs or []:
        print(diff)


def check_charts(helm_dir: Path, abbrev: str, version: str) -> List[str]:
    errors: List[str] = []
    for chart_name in (f"{abbrev}-operator", f"{abbrev}-db"):
        chart_dir = helm_dir / "charts" / chart_name
        chart_yaml = chart_dir / "Chart.yaml"
        log("Charts", f"{chart_name}: {chart_yaml}")
        if not chart_yaml.exists():
            errors.append(f"Missing Chart.yaml in Helm chart '{chart_name}': {chart_yaml}")
            continue
        docs = load_yaml_docs(chart_yaml)
        meta = docs[0] if docs and isinstance(docs[0], dict) else {}
        chart_version = str(meta.get("version") or "")
        app_version = str(meta.get("appVersion") or "")
        if chart_version != version:
            errors.append(
                f"Helm chart '{chart_name}' Chart.yaml version is '{chart_version}', expected '{version}'"
            )
        if app_version and app_version != version:
            errors.append(
                f"Helm chart '{chart_name}' Chart.yaml appVersion is '{app_version}', expected '{version}'"
            )

    db_chart = helm_dir / "charts" / f"{abbrev}-db"
    if db_chart.exists():
        log("Charts", f"rendering {db_chart}")
        try:
            docs = render_helm_template(db_chart)
            if not docs:
                errors.append(f"Helm chart '{abbrev}-db' rendered no Kubernetes manifests")
        except RuntimeError as exc:
            errors.append(f"Failed to render Helm chart '{abbrev}-db': {exc}")

    return errors


def run_pre_release(args: argparse.Namespace) -> int:
    operator_dir = Path(args.operator_repo_dir)
    helm_dir = Path(args.helm_repo_dir)
    db_chart = helm_dir / "charts" / f"{args.abbrev}-db"
    log("confirm-release", f"{args.abbrev} {args.version} (pre)")
    log("confirm-release", f"operator repo: {operator_dir}")
    log("confirm-release", f"helm repo: {helm_dir}")

    crd_errors, crd_diffs = check_crds(operator_dir, helm_dir, args.abbrev)
    chart_errors = check_charts(helm_dir, args.abbrev, args.version)
    image_errors, images = check_images(
        operator_dir / "deploy" / "cr.yaml", db_chart / "values.yaml", args.version
    )
    readme_errors = check_readme_images(
        db_chart / "values.yaml", db_chart / "README.md"
    )

    vs_name = f"operator.{args.version}.{args.abbrev}-operator.json"
    vs_nonprod_errors, vs_nonprod_skip = check_vs_recommended(
        images, Path(args.vs_nonprod_repo_dir) / "sources" / vs_name, "VS main"
    )
    vs_prod_errors, vs_prod_skip = check_vs_recommended(
        images, Path(args.vs_prod_repo_dir) / "sources" / vs_name, "VS prod"
    )
    rbac_errors, rbac_diffs = check_rbac(operator_dir, helm_dir, args.abbrev)
    deployment_errors, deployment_diffs = check_deployment(
        operator_dir, helm_dir, args.abbrev
    )
    lab_errors, lab_details, _, _ = check_bundle_image(
        "perconalab", args.abbrev, args.version
    )

    all_errors = (
        crd_errors
        + chart_errors
        + image_errors
        + readme_errors
        + vs_nonprod_errors
        + vs_prod_errors
        + rbac_errors
        + deployment_errors
        + lab_errors
    )

    print("=" * 80)
    print(f"Confirm release (pre): {args.abbrev} {args.version}")
    print("=" * 80)
    print_group("HELM / OPERATOR")
    print_section("CRDs", crd_errors, crd_diffs)
    print_section("Charts (Chart.yaml & db template)", chart_errors)
    print_section("Images (cr.yaml vs values.yaml)", image_errors)
    print_section("README (values.yaml vs README.md)", readme_errors)
    print_section("RBAC", rbac_errors, rbac_diffs)
    print_section("Deployment", deployment_errors, deployment_diffs)

    print_group("VERSION SERVICE")
    for label, errors, skip_reason in (
        ("Branch (non-prod)", vs_nonprod_errors, vs_nonprod_skip),
        ("Branch (prod)", vs_prod_errors, vs_prod_skip),
    ):
        if skip_reason:
            print(f"\nVersion Service {label}: SKIPPED ({skip_reason})")
        else:
            print_section(f"Version Service {label}", errors)

    print_group("DOCKER HUB")
    print_section("Bundle Images (perconalab)", lab_errors, details=lab_details)

    print_group("RESULT")
    if all_errors:
        print(f"RESULT: OUT OF SYNC ({len(all_errors)} issue(s) found)")
        return 1

    skipped = vs_nonprod_skip or vs_prod_skip
    suffix = " (with skipped checks, see above)" if skipped else ""
    print(f"RESULT: IN SYNC{suffix}")
    return 0


def run_post_release(args: argparse.Namespace) -> int:
    log("confirm-release", f"{args.abbrev} {args.version} (post)")

    release_images, cr_error = fetch_release_cr_images(args.abbrev, args.version)
    vs_dev_endpoint_errors = check_live_vs(
        release_images,
        args.abbrev,
        args.version,
        "development",
        VS_ENDPOINTS["development"],
        cr_error=cr_error,
    )
    vs_prod_endpoint_errors = check_live_vs(
        release_images,
        args.abbrev,
        args.version,
        "production",
        VS_ENDPOINTS["production"],
        cr_error=cr_error,
    )

    op_lab_errors, op_lab_details, op_lab_digest, op_lab_image = check_operator_image(
        "perconalab", args.abbrev, args.version
    )
    op_prod_errors, op_prod_details, op_prod_digest, op_prod_image = check_operator_image(
        "percona", args.abbrev, args.version
    )
    op_digest_errors, op_digest_details, op_digest_skip = check_image_digests(
        op_lab_image, op_lab_digest, op_prod_image, op_prod_digest, "Operator image"
    )
    lab_errors, lab_details, lab_digest, lab_image = check_bundle_image(
        "perconalab", args.abbrev, args.version
    )
    prod_errors, prod_details, prod_digest, prod_image = check_bundle_image(
        "percona", args.abbrev, args.version
    )
    bundle_digest_errors, bundle_digest_details, bundle_digest_skip = check_image_digests(
        lab_image, lab_digest, prod_image, prod_digest, "Bundle image"
    )

    operatorhub_results = [
        (label, *check_operatorhub_bundle(repo, suffix, args.abbrev, args.version))
        for label, repo, suffix in OPERATORHUB_REPOS
    ]
    operator_release_errors, operator_release_details = check_operator_release(
        args.abbrev, args.version
    )
    helm_release_errors, helm_release_details = check_helm_chart_releases(
        args.abbrev, args.version
    )
    post_tag = f"{args.abbrev}-operator-{args.version}"
    git_tag_results = [
        (label, *check_git_tag(repo, post_tag))
        for label, repo in POST_RELEASE_TAG_REPOS
    ]
    docs_errors, docs_details = check_docs_release_notes(args.abbrev, args.version)

    all_errors = (
        vs_dev_endpoint_errors
        + vs_prod_endpoint_errors
        + op_lab_errors
        + op_prod_errors
        + op_digest_errors
        + lab_errors
        + prod_errors
        + bundle_digest_errors
        + [err for _, errs, _ in operatorhub_results for err in errs]
        + operator_release_errors
        + helm_release_errors
        + [err for _, errs, _ in git_tag_results for err in errs]
        + docs_errors
    )

    print("=" * 80)
    print(f"Confirm release (post): {args.abbrev} {args.version}")
    print("=" * 80)

    print_group("VERSION SERVICE")
    print_section("Version Service Endpoint (development)", vs_dev_endpoint_errors)
    print_section("Version Service Endpoint (production)", vs_prod_endpoint_errors)

    print_group("DOCKER HUB")
    print_section("Operator Images (perconalab)", op_lab_errors, details=op_lab_details)
    print_section("Operator Images (percona)", op_prod_errors, details=op_prod_details)
    if op_digest_skip:
        print(f"\nOperator Images (digests): SKIPPED ({op_digest_skip})")
    else:
        print_section(
            "Operator Images (digests)",
            op_digest_errors,
            details=op_digest_details,
        )
    print_section("Bundle Images (perconalab)", lab_errors, details=lab_details)
    print_section("Bundle Images (percona)", prod_errors, details=prod_details)
    if bundle_digest_skip:
        print(f"\nBundle Images (digests): SKIPPED ({bundle_digest_skip})")
    else:
        print_section(
            "Bundle Images (digests)",
            bundle_digest_errors,
            details=bundle_digest_details,
        )

    print_group("OPERATORHUB BUNDLES")
    for label, errors, details in operatorhub_results:
        print_section(f"OperatorHub ({label})", errors, details=details)

    print_group("GITHUB RELEASES")
    print_section(
        "GitHub Release (operator)",
        operator_release_errors,
        details=operator_release_details,
    )
    print_section(
        "GitHub Release (helm charts)",
        helm_release_errors,
        details=helm_release_details,
    )

    print_group("GIT TAGS")
    for label, errors, details in git_tag_results:
        print_section(f"Git Tag ({label})", errors, details=details)

    print_group("DOCUMENTATION")
    print_section("Documentation (release notes)", docs_errors, details=docs_details)

    print_group("RESULT")
    if all_errors:
        print(f"RESULT: OUT OF SYNC ({len(all_errors)} issue(s) found)")
        return 1

    print("RESULT: IN SYNC")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Check an operator release against Helm charts and version service"
    )
    parser.add_argument(
        "--stage",
        choices=("pre", "post"),
        default="pre",
        help="Release stage to verify: pre (default) or post",
    )
    parser.add_argument(
        "abbrev",
        choices=sorted(OPERATOR_REPOSITORIES),
        help="Operator abbreviation: pxc, psmdb, ps, or pg",
    )
    parser.add_argument("version", help="Operator version, for example 1.20.0")
    parser.add_argument("operator_repo_dir", nargs="?")
    parser.add_argument("helm_repo_dir", nargs="?")
    parser.add_argument("vs_nonprod_repo_dir", nargs="?")
    parser.add_argument("vs_prod_repo_dir", nargs="?")
    args = parser.parse_args()

    if args.stage == "post":
        return run_post_release(args)

    missing_dirs = [
        name
        for name in (
            "operator_repo_dir",
            "helm_repo_dir",
            "vs_nonprod_repo_dir",
            "vs_prod_repo_dir",
        )
        if not getattr(args, name)
    ]
    if missing_dirs:
        parser.error(
            f"the following arguments are required for --stage pre: {', '.join(missing_dirs)}"
        )

    return run_pre_release(args)


if __name__ == "__main__":
    sys.exit(main())
