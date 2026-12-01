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

// Curl is not piped into jq. A 404 would otherwise leave jq with empty input and
// exit 0, and the blank version is later treated as the GitHub latest release.
String resolveRke2ChannelVersion(String channel) {
    withEnv(["RKE2_CHANNEL=${channel}"]) {
        return sh(
            script: '''
                version=
                attempt=1
                while [ "$attempt" -le 3 ]; do
                    body=$(curl -fsSL --connect-timeout 15 --max-time 60 https://update.rke2.io/v1-release/channels) || body=
                    if [ -n "$body" ]; then
                        version=$(printf '%s' "$body" | jq -r --arg channel "$RKE2_CHANNEL" '.data[] | select(.id == $channel) | .latest') || version=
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
    def parts = version.tokenize('.')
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
