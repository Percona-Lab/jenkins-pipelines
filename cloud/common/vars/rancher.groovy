String cluster(Map clusterCfg) {
    def clusterName = clusterCfg.clusterName
    def clusterSuffix = clusterCfg.clusterSuffix
    if (!clusterName || !clusterSuffix) {
        error('Set correct cluster name and suffix')
    }

    return "${clusterName}-${clusterSuffix}"
}

void createCluster(Map clusterCfg, Map libraries) {
    def prefix = cluster(clusterCfg)
    def envVars = [
        "PREFIX=${prefix}",
        "ZONE=${clusterCfg.zone ?: 'us-central1-a'}",
        "WORKER_COUNT=${clusterCfg.workerCount}",
        "MACHINE_TYPE=${clusterCfg.machineType}",
        'BOOT_DISK_SIZE=100GB',
        "IMAGE_FAMILY=${clusterCfg.platformArch == 'arm64' ? 'rocky-linux-9-optimized-gcp-arm64' : 'rocky-linux-9-optimized-gcp'}",
        'IMAGE_PROJECT=rocky-linux-cloud',
        'SOURCE_RANGES=0.0.0.0/0',
        'OWNER=jenkins',
        "PRODUCT=${clusterCfg.product}",
        "DELETE_AFTER_HOURS=${clusterCfg.deleteAfterHours ?: '6'}",
        "RANCHER_VERSION=${clusterCfg.rancherVersion ?: 'latest'}",
        "CERT_MANAGER_VERSION=${clusterCfg.certManagerVersion ?: 'latest'}",
        "INSTALL_RKE2_CHANNEL=${clusterCfg.platformChannel ?: 'stable'}",
        "INSTALL_RKE2_VERSION=${clusterCfg.platformVersion ?: 'latest'}",
        "KUBECONFIG=${clusterCfg.kubeconfig}"
    ]

    withEnv(envVars) {
        timeout(time: 60, unit: 'MINUTES') {
            libraries.helpers.retryCommand(
                command: '''
                    set -euo pipefail
                    python3 cloud/scripts/create_rancher.py "$PREFIX" --save-kubeconfig true
                ''',
                afterCommand: '''
                    # Wait for API server to be fully ready
                    for i in $(seq 1 60); do
                        if kubectl cluster-info >/dev/null 2>&1 && kubectl get nodes >/dev/null 2>&1; then
                            echo "Cluster API server is ready"
                            break
                        fi
                        echo "Waiting for cluster API server... ($i/60)"
                        sleep 10
                    done
                    
                    kubectl get nodes
                ''',
                cleanupFunction: {
                    shutdownCluster(clusterCfg, libraries)
                },
                maxRetries: 3,
                delaySeconds: 5
            )
        }
    }
}

// libraries is unused here; optional so older callers with a single argument keep working.
void shutdownCluster(Map clusterCfg, Map libraries = [:]) {
    withEnv([
        "PREFIX=${cluster(clusterCfg)}",
        "ZONE=${clusterCfg.zone ?: clusterCfg.region ?: 'us-central1-a'}",
        "KUBECONFIG=${ clusterCfg.kubeconfig}"
    ]) {
        sh '''
            set -euo pipefail

            python3 cloud/scripts/destroy_rancher.py "$PREFIX"
        '''
    }
}

String resolveRke2ChannelVersion(String channel) {
    withEnv(["RKE2_CHANNEL=${channel}"]) {
        return sh(
            script: '''
                version=
                attempt=1
                while [ "$attempt" -le 3 ]; do
                    case "$RKE2_CHANNEL" in
                        stable|latest)
                            url="https://api.github.com/repos/rancher/rke2/releases/latest"
                            jq_filter='.tag_name // empty'
                            ;;
                        testing)
                            url="https://api.github.com/repos/rancher/rke2/releases?per_page=100"
                            jq_filter='[.[] | select(.prerelease == true and (.tag_name | contains("+rke2")))] | .[0].tag_name // empty'
                            ;;
                        *)
                            url="https://api.github.com/repos/rancher/rke2/releases?per_page=100"
                            jq_filter='[.[] | select(.prerelease == false and (.tag_name | startswith($channel + ".") and contains("+rke2")))] | .[0].tag_name // empty'
                            ;;
                    esac
                    body=$(curl -fsSL --connect-timeout 15 --max-time 60 -H "Accept: application/vnd.github+json" "$url") || body=
                    if [ -n "$body" ]; then
                        version=$(printf '%s' "$body" | jq -r --arg channel "$RKE2_CHANNEL" "$jq_filter") || version=
                    else
                        version=
                    fi
                    case "$version" in
                        v[0-9]*+rke2*)
                            printf '%s\n' "$version"
                            exit 0
                            ;;
                    esac
                    echo "RKE2 channel ${RKE2_CHANNEL} lookup failed (attempt ${attempt}/3): ${version:-<empty>}" >&2
                    if [ "$attempt" -lt 3 ]; then
                        sleep 5
                    fi
                    attempt=$((attempt + 1))
                done
                echo "Failed to resolve RKE2 channel ${RKE2_CHANNEL}" >&2
                exit 1
            ''',
            returnStdout: true
        ).trim()
    }
}

String getLatestPlatformVersion(String location, String channel, Map libraries) {
    return resolveRke2ChannelVersion(channel)
}

String getPlatformVersion(String version, Map libraries) {
    if (version ==~ /^v\d+\.\d+\.\d+(?:-[\w.-]+)?\+rke2r\d+$/) {
        return version
    }
    def parts = version.replaceFirst(/^v/, '').tokenize('.')
    def channel = "v${parts[0]}.${parts[1]}"
    return resolveRke2ChannelVersion(channel)
}

String getMachineType(String arch) {
    switch (arch) {
        case 'amd64':
            return 'n1-standard-4'
        case 'arm64':
            return 't2a-standard-4'
        default:
            error("Architecture ${arch} is not supported for Rancher")
    }
}

return this
