#!/usr/bin/env python3

import re
import argparse
import requests
from datetime import datetime
from packaging.version import parse as parse_version
from concurrent.futures import ThreadPoolExecutor, as_completed
from urllib.parse import urljoin

PMM_CLIENT = "2.44.1-1"
PMM_SERVER = "2.44.1"
PG_MAJOR_VERSIONS = ["14", "15", "16", "17", "18", "19"]
PG_COMMUNITY_MAJOR_VERSIONS = PG_MAJOR_VERSIONS

MONTH_MAP = {
    "jan": 1,
    "feb": 2,
    "mar": 3,
    "apr": 4,
    "may": 5,
    "jun": 6,
    "jul": 7,
    "aug": 8,
    "sep": 9,
    "oct": 10,
    "nov": 11,
    "dec": 12,
}

_session = requests.Session()


def fetch_parallel(tasks):
    results = {}
    with ThreadPoolExecutor(max_workers=12) as ex:
        futures = {ex.submit(fn, *args): key for key, (fn, *args) in tasks.items()}
        for f in as_completed(futures):
            try:
                results[futures[f]] = f.result()
            except Exception as e:
                print(f"Error fetching {futures[f]}: {e}")
                results[futures[f]] = None
    return results


UPGRADE_TAG_RE = re.compile(r"^\d+\.\d+(?:-\d+\.\d+)+-\d+$")


def fetch_pg_upgrade_tag():
    resp = _session.get(
        "https://registry.hub.docker.com/v2/repositories/"
        "percona/percona-distribution-postgresql-upgrade/tags",
        params={"page_size": 100},
    )
    resp.raise_for_status()
    tags = [t["name"] for t in resp.json()["results"] if UPGRADE_TAG_RE.match(t["name"])]
    if not tags:
        return None
    return max(tags, key=lambda t: [int(p) for p in t.replace("-", ".").split(".")])


# rc sorts below a later numeric Percona release: 9.7.1-1.1 > 9.7.1-rc1.1 > 9.7.1
_XTRABACKUP_RC_RE = re.compile(r"^(\d+(?:\.\d+)*)-rc(\d+)(?:\.(\d+))?$")


def _parse_docker_tag(name, allow_rc=False):
    normalized = name.lstrip("v")
    if allow_rc and (match := _XTRABACKUP_RC_RE.match(normalized)):
        base, rc_num, image_rev = match.groups()
        parts = [base, "0", rc_num]
        if image_rev is not None:
            parts.append(image_rev)
        return parse_version(".".join(parts))
    return parse_version(normalized.replace("-", "."))


def fetch_dockerhub_tag(repo, prefix=None, allow_rc=False):
    params = {"page_size": 100}
    if prefix:
        params["name"] = str(prefix)

    resp = _session.get(
        f"https://registry.hub.docker.com/v2/repositories/{repo}/tags",
        params=params,
    )
    resp.raise_for_status()
    versions = []
    for tag in resp.json().get("results", []):
        name = tag["name"]
        if prefix and not name.startswith(f"{prefix}."):
            continue
        try:
            parsed = _parse_docker_tag(name, allow_rc=allow_rc)
            if not parsed.is_prerelease:
                versions.append((parsed, name))
        except Exception:
            continue
    return max(versions)[1] if versions else None


def fetch_rc_pxb_tag(repo, prefix=None):
    return fetch_dockerhub_tag(repo, prefix, allow_rc=True)


def fetch_ps_binlog_server_tag(release):
    """Latest ${release}-binlog-server-* tag on percona/percona-server-mysql-operator."""
    prefix = f"{release}-binlog-server-"
    resp = _session.get(
        "https://registry.hub.docker.com/v2/repositories/"
        "percona/percona-server-mysql-operator/tags",
        params={"page_size": 100, "name": prefix},
    )
    resp.raise_for_status()
    versions = []
    for tag in resp.json().get("results", []):
        name = tag["name"]
        if not name.startswith(prefix):
            continue
        try:
            parsed = _parse_docker_tag(name[len(prefix) :])
            if not parsed.is_prerelease:
                versions.append((parsed, name))
        except Exception:
            continue
    return max(versions)[1] if versions else None


def fetch_community_dockerhub_tags(repo, name=None):
    params = {"page_size": 100}
    if name:
        params["name"] = str(name)

    resp = _session.get(
        f"https://registry.hub.docker.com/v2/repositories/{repo}/tags",
        params=params,
    )
    resp.raise_for_status()
    return [tag["name"] for tag in resp.json().get("results", [])]


COMMUNITY_PG_RE = re.compile(
    r"^postgresql(?P<ver>\d+(?:\.\d+)*(?:-\d+)?)-community-ubi(?P<ubi>[89])$"
)
COMMUNITY_PGBOUNCER_RE = re.compile(r"^pgbouncer(?P<ver>.+)-community$")
COMMUNITY_PGBACKREST_RE = re.compile(r"^pgbackrest(?P<ver>.+)-community$")
COMMUNITY_UPGRADE_RE = re.compile(
    r"^upgrade(?P<ver>.+)-community-ubi(?P<ubi>[89])$"
)


def _community_version_key(ver):
    return parse_version(ver.replace("-", "."))


def _pick_latest_tag(candidates):
    """candidates: iterable of (version_str, tag_name)."""
    return max(candidates, key=lambda item: _community_version_key(item[0]))[1]


def index_community_tags(tags):
    pg = {}
    pgbouncer = []
    pgbackrest = []
    upgrade = {}
    for tag in tags:
        if match := COMMUNITY_PG_RE.match(tag):
            major = match.group("ver").split(".", 1)[0].split("-", 1)[0]
            pg.setdefault((major, match.group("ubi")), []).append(
                (match.group("ver"), tag)
            )
        elif match := COMMUNITY_PGBOUNCER_RE.match(tag):
            pgbouncer.append((match.group("ver"), tag))
        elif match := COMMUNITY_PGBACKREST_RE.match(tag):
            pgbackrest.append((match.group("ver"), tag))
        elif match := COMMUNITY_UPGRADE_RE.match(tag):
            upgrade.setdefault(match.group("ubi"), []).append((match.group("ver"), tag))
    return pg, pgbouncer, pgbackrest, upgrade


def fetch_pg_community_images():
    """Map IMAGE_* names to latest community tags on percona/percona-postgresql-operator.

    Examples from Hub:
      postgresql14.24-1-community-ubi8
      postgresql19-1-community-ubi9
      pgbouncer1.25.2-43-community
      pgbackrest2.59.1-1-community
      upgrade18.6-17.11-16.15-15.19-14.24-1-community-ubi9
    """
    pg, pgbouncer, pgbackrest, upgrade = index_community_tags(
        fetch_community_dockerhub_tags(
            "percona/percona-postgresql-operator", name="community"
        )
    )
    images = {
        f"POSTGRESQL{major}_UBI{ubi}_COMMUNITY": _pick_latest_tag(cands)
        for (major, ubi), cands in pg.items()
    }
    if pgbouncer:
        images["PGBOUNCER_COMMUNITY"] = _pick_latest_tag(pgbouncer)
    if pgbackrest:
        images["PGBACKREST_COMMUNITY"] = _pick_latest_tag(pgbackrest)
    for ubi, cands in upgrade.items():
        images[f"UPGRADE_UBI{ubi}_COMMUNITY"] = _pick_latest_tag(cands)
    return images


def format_image_line(name, repo, tag, namespace="percona"):
    return f"IMAGE_{name}={namespace}/{repo}:{tag}"


def append_image_line(lines, name, repo, tag):
    if tag:
        lines.append(format_image_line(name, repo, tag))


def append_official_and_ubi_variants(lines, name, repo, tag):
    append_image_line(lines, name, repo, tag)
    for ubi in ("8", "10"):
        append_image_line(
            lines, f"{name}_UBI{ubi}", repo, f"{tag}-ubi{ubi}" if tag else None
        )


def build_pg_community_image_lines(community, major):
    repo = "percona-postgresql-operator"
    lines = []
    for ubi in ("8", "9"):
        name = f"POSTGRESQL{major}_UBI{ubi}_COMMUNITY"
        tag = community.get(name)
        if tag:
            lines.append(format_image_line(name, repo, tag))
    return lines


def build_pg_shared_community_image_lines(community):
    repo = "percona-postgresql-operator"
    lines = []
    for name in ("PGBOUNCER_COMMUNITY", "PGBACKREST_COMMUNITY"):
        tag = community.get(name)
        if tag:
            lines.append(format_image_line(name, repo, tag))
    return lines


def build_pg_upgrade_community_image_lines(community):
    repo = "percona-postgresql-operator"
    lines = []
    for ubi in ("8", "9"):
        name = f"UPGRADE_UBI{ubi}_COMMUNITY"
        tag = community.get(name)
        if tag:
            lines.append(format_image_line(name, repo, tag))
    return lines


def build_pg_image_lines(operator_version, versions, pmm3):
    community = versions.pop("community", {}) or {}
    lines = [
        format_image_line("OPERATOR", "percona-postgresql-operator", operator_version)
    ]

    for major in PG_MAJOR_VERSIONS:
        pg_tag = versions.get(major)
        lines.append("")
        append_official_and_ubi_variants(
            lines, f"POSTGRESQL{major}", "percona-distribution-postgresql", pg_tag
        )
        lines.extend(build_pg_community_image_lines(community, major))
        append_image_line(
            lines,
            f"PGBOUNCER{major}",
            "percona-pgbouncer",
            versions.get("pgbouncer"),
        )
        append_official_and_ubi_variants(
            lines,
            f"POSTGIS{major}",
            "percona-distribution-postgresql-with-postgis",
            versions.get(f"postgis{major}"),
        )
        append_image_line(
            lines,
            f"BACKREST{major}",
            "percona-pgbackrest",
            versions.get("pgbackrest"),
        )

    for major in PG_COMMUNITY_MAJOR_VERSIONS:
        if major not in PG_MAJOR_VERSIONS:
            lines.append("")
            lines.extend(build_pg_community_image_lines(community, major))

    lines.append("")
    lines.extend(build_pg_shared_community_image_lines(community))
    lines.append("")
    append_official_and_ubi_variants(
        lines,
        "UPGRADE",
        "percona-distribution-postgresql-upgrade",
        versions.get("upgrade"),
    )
    lines.extend(build_pg_upgrade_community_image_lines(community))
    lines.append("")
    append_image_line(lines, "LOGCOLLECTOR", "fluentbit", versions.get("logcollector"))
    logcollector = versions.get("logcollector")
    append_image_line(
        lines,
        "LOGCOLLECTOR_UBI10",
        "fluentbit",
        f"{logcollector}-ubi10" if logcollector else None,
    )
    lines.append("")
    append_image_line(lines, "PMM_CLIENT", "pmm-client", pmm3)
    append_image_line(lines, "PMM_SERVER", "pmm-server", pmm3)
    lines.append("")
    return lines


def get_image_tasks(op):
    D = fetch_dockerhub_tag
    return {
        "psmdb": {
            "8.3": (D, "percona/percona-server-mongodb", "8.3"),
            "8.0": (D, "percona/percona-server-mongodb", "8.0"),
            "7.0": (D, "percona/percona-server-mongodb", "7.0"),
            "backup": (D, "percona/percona-backup-mongodb", "2"),
            "logcollector": (D, "percona/fluentbit"),
            "pmm3": (D, "percona/pmm-client", "3"),
            "search": (D, "percona/percona-search-mongodb"),
            "clustersync": (D, "percona/percona-clustersync-mongodb"),
        },
        "pxc": {
            "8.4": (D, "percona/percona-xtradb-cluster", "8.4"),
            "8.0": (D, "percona/percona-xtradb-cluster", "8.0"),
            "5.7": (D, "percona/percona-xtradb-cluster", "5.7"),
            "backup84": (D, "percona/percona-xtrabackup", "8.4"),
            "backup80": (D, "percona/percona-xtrabackup", "8.0"),
            "backup57": (D, "percona/percona-xtrabackup", "2.4"),
            "haproxy": (D, "percona/haproxy"),
            "proxysql": (D, "percona/proxysql2"),
            "proxysql3": (D, "percona/proxysql3"),
            "logcollector": (D, "percona/fluentbit"),
            "pmm3": (D, "percona/pmm-client", "3"),
        },
        "pg": {
            "19": (D, "percona/percona-distribution-postgresql", "19"),
            "18": (D, "percona/percona-distribution-postgresql", "18"),
            "17": (D, "percona/percona-distribution-postgresql", "17"),
            "16": (D, "percona/percona-distribution-postgresql", "16"),
            "15": (D, "percona/percona-distribution-postgresql", "15"),
            "14": (D, "percona/percona-distribution-postgresql", "14"),
            "postgis19": (
                D,
                "percona/percona-distribution-postgresql-with-postgis",
                "19",
            ),
            "postgis18": (
                D,
                "percona/percona-distribution-postgresql-with-postgis",
                "18",
            ),
            "postgis17": (
                D,
                "percona/percona-distribution-postgresql-with-postgis",
                "17",
            ),
            "postgis16": (
                D,
                "percona/percona-distribution-postgresql-with-postgis",
                "16",
            ),
            "postgis15": (
                D,
                "percona/percona-distribution-postgresql-with-postgis",
                "15",
            ),
            "postgis14": (
                D,
                "percona/percona-distribution-postgresql-with-postgis",
                "14",
            ),
            "pgbackrest": (D, "percona/percona-pgbackrest"),
            "pgbouncer": (D, "percona/percona-pgbouncer"),
            "upgrade": (fetch_pg_upgrade_tag,),
            "community": (fetch_pg_community_images,),
            "logcollector": (D, "percona/fluentbit"),
            "pmm3": (D, "percona/pmm-client", "3"),
        },
        "ps": {
            "9.7": (D, "percona/percona-server", "9.7"),
            "8.4": (D, "percona/percona-server", "8.4"),
            "8.0": (D, "percona/percona-server", "8.0"),
            "backup97": (fetch_rc_pxb_tag, "percona/percona-xtrabackup", "9.7"),
            "backup84": (D, "percona/percona-xtrabackup", "8.4"),
            "backup80": (D, "percona/percona-xtrabackup", "8.0"),
            "orchestrator": (D, "percona/percona-orchestrator"),
            "haproxy": (D, "percona/haproxy", "2"),
            "toolkit": (D, "percona/percona-toolkit"),
            "logcollector": (D, "percona/fluentbit"),
            "pmm3": (D, "percona/pmm-client", "3"),
        },
    }.get(op, {})


def build_standard_image_lines(op, operator_version, versions, pmm3):
    image_defs = {
        "psmdb": [
            ("OPERATOR", "percona-server-mongodb-operator", operator_version),
            ("MONGOD83", "percona-server-mongodb", versions.get("8.3")),
            ("MONGOD80", "percona-server-mongodb", versions.get("8.0")),
            ("MONGOD70", "percona-server-mongodb", versions.get("7.0")),
            ("BACKUP", "percona-backup-mongodb", versions.get("backup")),
            ("PMM_CLIENT", "pmm-client", pmm3),
            ("PMM_SERVER", "pmm-server", pmm3),
            ("LOGCOLLECTOR", "fluentbit", versions.get("logcollector")),
            ("SEARCH", "percona-search-mongodb", versions.get("search")),
            ("CLUSTERSYNC", "percona-clustersync-mongodb", versions.get("clustersync")),
        ],
        "pxc": [
            ("OPERATOR", "percona-xtradb-cluster-operator", operator_version),
            ("PXC84", "percona-xtradb-cluster", versions.get("8.4")),
            ("PXC80", "percona-xtradb-cluster", versions.get("8.0")),
            ("PXC57", "percona-xtradb-cluster", versions.get("5.7")),
            ("BACKUP84", "percona-xtrabackup", versions.get("backup84")),
            ("BACKUP80", "percona-xtrabackup", versions.get("backup80")),
            ("BACKUP57", "percona-xtrabackup", versions.get("backup57")),
            ("PROXY", "proxysql2", versions.get("proxysql")),
            ("PROXY3", "proxysql3", versions.get("proxysql3")),
            ("HAPROXY", "haproxy", versions.get("haproxy")),
            ("LOGCOLLECTOR", "fluentbit", versions.get("logcollector")),
            ("PMM_CLIENT", "pmm-client", PMM_CLIENT),
            ("PMM_SERVER", "pmm-server", PMM_SERVER),
            ("PMM3_CLIENT", "pmm-client", pmm3),
            ("PMM3_SERVER", "pmm-server", pmm3),
        ],
        "ps": [
            ("OPERATOR", "percona-server-mysql-operator", operator_version),
            ("MYSQL97", "percona-server", versions.get("9.7")),
            ("BACKUP97", "percona-xtrabackup", versions.get("backup97")),
            (
                "ROUTER97",
                "percona-mysql-router",
                versions.get("9.7", "").split("-")[0] or None,
            ),
            ("MYSQL84", "percona-server", versions.get("8.4")),
            ("BACKUP84", "percona-xtrabackup", versions.get("backup84")),
            (
                "ROUTER84",
                "percona-mysql-router",
                versions.get("8.4", "").split("-")[0] or None,
            ),
            ("MYSQL80", "percona-server", versions.get("8.0")),
            ("BACKUP80", "percona-xtrabackup", versions.get("backup80")),
            (
                "ROUTER80",
                "percona-mysql-router",
                versions.get("8.0", "").split("-")[0] or None,
            ),
            ("HAPROXY", "haproxy", versions.get("haproxy")),
            ("ORCHESTRATOR", "percona-orchestrator", versions.get("orchestrator")),
            ("TOOLKIT", "percona-toolkit", versions.get("toolkit")),
            (
                "BINLOG_SERVER",
                "percona-server-mysql-operator",
                versions.get("binlog_server"),
            ),
            ("LOG_COLLECTOR", "fluentbit", versions.get("logcollector")),
            ("PMM_CLIENT", "pmm-client", pmm3),
            ("PMM_SERVER", "pmm-server", pmm3),
        ],
    }.get(op, [])

    return [format_image_line(name, repo, tag) for name, repo, tag in image_defs if tag]


def get_image_lines(op, ver):
    tasks = get_image_tasks(op)
    if op == "ps":
        tasks["binlog_server"] = (fetch_ps_binlog_server_tag, ver)
    versions = fetch_parallel(tasks)
    pmm3 = versions.pop("pmm3", None)
    if op == "pg":
        return build_pg_image_lines(ver, versions, pmm3)
    return build_standard_image_lines(op, ver, versions, pmm3)


def sort_vers(vers, rev=True):
    return sorted(vers, key=lambda x: [int(p) for p in x.split(".")], reverse=rev)


def filter_active(data, today):
    return [
        i["cycle"]
        for i in data
        if isinstance(i.get("eol"), str)
        and datetime.strptime(i["eol"], "%Y-%m-%d").date() >= today
    ]


def get_eks():
    resp = _session.get("https://endoflife.date/api/amazon-eks.json", timeout=10)
    resp.raise_for_status()
    return sort_vers(filter_active(resp.json(), datetime.now().date()))


def get_gke():
    """Return [MAX, MIN] Stable-channel minor versions from the current versions table."""
    resp = _session.get(
        "https://docs.cloud.google.com/kubernetes-engine/docs/release-notes",
        timeout=15,
    )
    resp.raise_for_status()
    # Columns: Rapid | Regular | Stable | Extended | No Channel
    match = re.search(
        r"Available minor versions</td>\s*"
        r"<td>\d+\.\d+ to \d+\.\d+</td>\s*"  # Rapid
        r"<td>\d+\.\d+ to \d+\.\d+</td>\s*"  # Regular
        r"<td>(\d+\.\d+) to (\d+\.\d+)</td>",  # Stable
        resp.text,
        re.IGNORECASE,
    )
    if not match:
        return None
    return sort_vers([match.group(1), match.group(2)])


RANCHER_MATRIX_HREF_RE = re.compile(
    r'href=["\']([^"\']*rancher-v(\d+)-(\d+)-(\d+))["\']', re.IGNORECASE
)
TABLE_ROW_RE = re.compile(r"<tr[^>]*>(.*?)</tr>", re.DOTALL | re.IGNORECASE)
TABLE_CELL_RE = re.compile(r"<t[dh][^>]*>(.*?)</t[dh]>", re.DOTALL | re.IGNORECASE)
CELL_VERSION_RE = re.compile(r"v?([\d.]+)")


def table_cells(row):
    return [re.sub(r"<[^>]+>", "", cell).strip() for cell in TABLE_CELL_RE.findall(row)]


def version_from_cell(cell):
    match = CELL_VERSION_RE.search(cell)
    return match.group(1) if match else None


def parse_rke2_versions(html):
    for row in TABLE_ROW_RE.findall(html):
        cells = table_cells(row)
        if cells and cells[0].upper() == "RKE2":
            return [version for cell in cells[1:3] if (version := version_from_cell(cell))]
    return []


def rancher_matrix_links(base_url, html):
    return [
        (tuple(map(int, version)), urljoin(base_url, href))
        for href, *version in RANCHER_MATRIX_HREF_RE.findall(html)
    ]


def fetch_url(url, timeout=30, attempts=3):
    last_error = None
    for attempt in range(1, attempts + 1):
        try:
            resp = _session.get(url, timeout=timeout)
            resp.raise_for_status()
            return resp
        except requests.RequestException as exc:
            last_error = exc
            if attempt < attempts:
                print(f"Retrying {url} ({attempt}/{attempts}): {exc}")
    raise last_error


RANCHER_CHARTS_INDEX_URL = "https://releases.rancher.com/server-charts/stable/index.yaml"
CHART_VERSION_RE = re.compile(r"^\s+version:\s*(\d+\.\d+\.\d+)\s*$", re.MULTILINE)


def fetch_rancher_chart_versions():
    resp = fetch_url(RANCHER_CHARTS_INDEX_URL)
    return {
        tuple(map(int, version.split(".")))
        for version in CHART_VERSION_RE.findall(resp.text)
    }


def fetch_rancher_matrix_html(base_url):
    landing_resp = fetch_url(base_url)
    links = rancher_matrix_links(base_url, landing_resp.text)
    if not links:
        return landing_resp.text
    chart_versions = fetch_rancher_chart_versions()
    matching = [link for link in links if link[0] in chart_versions]
    if not matching:
        raise ValueError("No Rancher version found in both support matrix and Helm chart index")
    _, matrix_url = max(matching)
    return fetch_url(matrix_url).text


def fetch_cert_manager_version():
    cert_resp = _session.get(
        "https://api.github.com/repos/cert-manager/cert-manager/releases/latest",
        timeout=10,
    )
    cert_resp.raise_for_status()
    return cert_resp.json().get("tag_name", "").lstrip("v") or None


def get_rancher():
    base_url = (
        "https://www.suse.com/suse-rancher/support-matrix/all-supported-versions/"
    )
    html = fetch_rancher_matrix_html(base_url)
    ver = re.search(r"Rancher Manager v([\d.]+)", html)
    rke2_versions = parse_rke2_versions(html)
    cert_manager = fetch_cert_manager_version()
    if not ver or len(rke2_versions) != 2 or not cert_manager:
        raise ValueError("Incomplete Rancher support matrix response")
    return {
        "rancher": ver.group(1),
        "rke2_min": rke2_versions[0],
        "rke2_max": rke2_versions[1],
        "cert_manager": cert_manager,
    }


AKS_VERSION_ROW_RE = re.compile(
    r"<tr[^>]*>.*?<td>(\d+\.\d+)</td>.*?<td>([^<]+)</td>.*?<td>([^<]+)</td>.*?<td>([^<]+)</td>.*?<td>([^<]+)</td>.*?</tr>",
    re.DOTALL,
)


def missing_aks_date(value):
    return not value or value == "-"


def aks_date_parts(value):
    return value.replace(",", "").split()


def aks_ga_month(parts):
    return int(parts[-1]), MONTH_MAP.get(parts[0][:3], 0)


def aks_eol_date(parts):
    day = int(parts[1]) if len(parts) == 3 else 28
    return datetime(
        int(parts[-1]), MONTH_MAP.get(parts[0][:3], 1), min(day, 28)
    ).date()


def aks_version_is_supported(ga, eol, today):
    ga = ga.strip().lower()
    eol = eol.strip().lower()
    if missing_aks_date(ga) or missing_aks_date(eol):
        return False
    if aks_ga_month(aks_date_parts(ga)) > (today.year, today.month):
        return False
    return aks_eol_date(aks_date_parts(eol)) >= today


def parse_aks_versions(html, today):
    versions = []
    for ver, _, _, ga, eol in AKS_VERSION_ROW_RE.findall(html):
        try:
            if aks_version_is_supported(ga, eol, today):
                versions.append(ver)
        except Exception:
            continue
    return sort_vers(list(set(versions))) if versions else None


def get_aks_from_docs(today):
    resp = _session.get(
        "https://learn.microsoft.com/en-us/azure/aks/supported-kubernetes-versions?tabs=azure-cli",
        timeout=15,
    )
    resp.raise_for_status()
    return parse_aks_versions(resp.text, today)


def get_aks_from_eol(today):
    resp = _session.get(
        "https://endoflife.date/api/azure-kubernetes-service.json", timeout=10
    )
    resp.raise_for_status()
    return sort_vers(filter_active(resp.json(), today))


def get_aks():
    today = datetime.now().date()
    try:
        if versions := get_aks_from_docs(today):
            return versions
    except Exception:
        pass
    return get_aks_from_eol(today)


MINIKUBE_DEFAULT_K8S_RE = re.compile(
    r"default:\s*v?(\d+\.\d+\.\d+)", re.IGNORECASE
)
MINIKUBE_K8S_RE = re.compile(
    r"Kubernetes(?: version)? v?(\d+\.\d+(?:\.\d+)?)", re.IGNORECASE
)


def kubernetes_version_from_minikube_notes(body: str):
    if match := MINIKUBE_DEFAULT_K8S_RE.search(body):
        return match.group(1)
    if match := MINIKUBE_K8S_RE.search(body):
        version = match.group(1)
        return version if version.count(".") == 2 else f"{version}.0"
    return None


def get_minikube():
    resp = _session.get(
        "https://api.github.com/repos/kubernetes/minikube/releases/latest", timeout=10
    )
    resp.raise_for_status()
    return kubernetes_version_from_minikube_notes(resp.json().get("body", ""))


def get_openshift():
    base_url = "https://mirror.openshift.com/pub/openshift-v4/amd64/clients/ocp"
    try:
        latest_resp = _session.get(f"{base_url}/stable/release.txt", timeout=10)
        latest_resp.raise_for_status()
    except Exception:
        return None, None

    latest_match = re.search(
        r"^Name:\s*(\d+\.\d+\.\d+)\s*$", latest_resp.text, re.MULTILINE
    )
    if not latest_match:
        return None, None
    latest_patch = latest_match.group(1)

    min_patch = None
    try:
        eol_resp = _session.get(
            "https://endoflife.date/api/red-hat-openshift.json", timeout=10
        )
        eol_resp.raise_for_status()
        active_minors = filter_active(eol_resp.json(), datetime.now().date())
        if active_minors:
            min_minor = min(active_minors, key=lambda x: [int(p) for p in x.split(".")])
            min_resp = _session.get(
                f"{base_url}/stable-{min_minor}/release.txt", timeout=10
            )
            min_resp.raise_for_status()
            min_match = re.search(
                r"^Name:\s*(\d+\.\d+\.\d+)\s*$", min_resp.text, re.MULTILINE
            )
            if min_match:
                min_patch = min_match.group(1)
    except Exception:
        min_patch = None

    return min_patch, latest_patch


K8S_VERSION_FETCHERS = {
    "GKE": ("gke", get_gke),
    "EKS": ("eks", get_eks),
    "AKS": ("aks", get_aks),
    "OPENSHIFT": ("os", get_openshift),
    "MINIKUBE": ("mk", get_minikube),
    "RANCHER": ("rancher", get_rancher),
}


def get_supported_platforms(operator):
    platforms = ["GKE", "EKS", "OPENSHIFT", "MINIKUBE"]
    if operator != "ps":
        platforms.insert(2, "AKS")
    if operator in {"ps", "psmdb", "pg"}:
        platforms.append("RANCHER")
    return platforms


def fetch_platform_versions(platforms):
    tasks = {
        key: (fetcher,)
        for platform in platforms
        for key, fetcher in [K8S_VERSION_FETCHERS[platform]]
    }
    return fetch_parallel(tasks)


def min_max_version_lines(prefix, versions):
    return [f"{prefix}_MIN={versions[-1]}", f"{prefix}_MAX={versions[0]}"]


def cloud_k8s_lines(platforms, results):
    lines = []
    for platform in ("GKE", "EKS", "AKS"):
        if platform not in platforms:
            continue
        key, _ = K8S_VERSION_FETCHERS[platform]
        versions = results.get(key)
        if versions:
            lines.extend(min_max_version_lines(platform, versions))
    return lines


def rancher_k8s_lines(results):
    rancher = results.get("rancher")
    if not rancher:
        raise RuntimeError(
            "Could not resolve required Rancher versions "
            "(SUSE support matrix fetch failed; see error above)"
        )
    return [
        f"RKE2_MIN={rancher['rke2_min']}",
        f"RKE2_MAX={rancher['rke2_max']}",
        f"RANCHER={rancher['rancher']}",
        f"CERT_MANAGER={rancher['cert_manager']}",
    ]


def openshift_k8s_lines(results):
    versions = results.get("os")
    if not versions or not versions[0] or not versions[1]:
        return []
    return [f"OPENSHIFT_MIN={versions[0]}", f"OPENSHIFT_MAX={versions[1]}"]


def minikube_k8s_lines(operator, results):
    version = results.get("mk")
    if not version:
        print("Warning: could not resolve Minikube Kubernetes version")
        return []
    key = "MINIKUBE_MAX" if operator in {"ps", "pg"} else "MINIKUBE_REL"
    return [f"{key}={version}"]


def get_k8s_lines(operator):
    platforms = get_supported_platforms(operator)
    results = fetch_platform_versions(platforms)
    lines = cloud_k8s_lines(platforms, results)
    if "RANCHER" in platforms:
        lines.extend(rancher_k8s_lines(results))
    if "OPENSHIFT" in platforms:
        lines.extend(openshift_k8s_lines(results))
    if "MINIKUBE" in platforms:
        lines.extend(minikube_k8s_lines(operator, results))
    return lines


def main():
    parser = argparse.ArgumentParser(
        description="Generate version info for Percona Operators"
    )
    parser.add_argument("operator", choices=["psmdb", "pxc", "ps", "pg"])
    parser.add_argument("version")
    args = parser.parse_args()

    print(f"Fetching versions for {args.operator} {args.version}...")
    lines = get_image_lines(args.operator, args.version) + get_k8s_lines(args.operator)
    file_name = f"release_versions.txt"
    with open(file_name, "w") as f:
        f.write("\n".join(lines) + "\n")
    print(f"Written to {file_name}")


if __name__ == "__main__":
    main()
