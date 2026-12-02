void install(Map config = [:]) {
    withEnv([
        "YQ_VERSION=${config.yqVersion ?: ''}",
        "JQ_VERSION=${config.jqVersion ?: ''}",
        "HELM_VERSION=${config.helmVersion ?: ''}",
        "KUBECTL_VERSION=${config.kubectlVersion ?: ''}"
    ]) {
        sh '''
            set -euo pipefail

            latest() {
                local repo="$1"
                curl -fsSL -o /dev/null -w '%{url_effective}' "https://github.com/${repo}/releases/latest" \
                    | awk -F/ '{print $NF}'
            }

            install_if_missing() {
                local bin="$1"
                local repo="$2"
                local url_template="$3"

                if command -v "$bin" >/dev/null 2>&1; then
                    echo "$bin already installed: $($bin --version 2>/dev/null || $bin version)"
                    return
                fi

                local version_var="$(echo "$bin" | tr '[:lower:]' '[:upper:]')_VERSION"
                local version="${!version_var:-$(latest "$repo")}"

                echo "Installing $bin=${version}..."
                local url
                url="${url_template/__VERSION__/$version}"

                sudo curl -fsSL "$url" -o "/usr/local/bin/$bin"
                sudo chmod +x "/usr/local/bin/$bin"
            }

            install_if_missing \
                yq \
                mikefarah/yq \
                "https://github.com/mikefarah/yq/releases/download/__VERSION__/yq_linux_amd64"

            install_if_missing \
                jq \
                jqlang/jq \
                "https://github.com/jqlang/jq/releases/download/__VERSION__/jq-linux64"

            if command -v helm >/dev/null 2>&1; then
                echo "helm already installed: $(helm version --short)"
            else
                HELM_VERSION="${HELM_VERSION:-$(latest helm/helm)}"
                echo "Installing helm=${HELM_VERSION}..."
                curl -fsSL "https://get.helm.sh/helm-${HELM_VERSION}-linux-amd64.tar.gz" |
                    sudo tar -C /usr/local/bin --strip-components 1 -xzf - linux-amd64/helm
            fi

            if command -v kubectl >/dev/null 2>&1; then
                echo "kubectl already installed: $(kubectl version --client 2>/dev/null || true)"
            else
                KUBECTL_VERSION="${KUBECTL_VERSION:-$(latest kubernetes/kubernetes)}"
                echo "Installing kubectl=${KUBECTL_VERSION}..."
                sudo curl -fsSL \
                    "https://dl.k8s.io/release/${KUBECTL_VERSION}/bin/linux/amd64/kubectl" \
                    -o /usr/local/bin/kubectl
                sudo chmod +x /usr/local/bin/kubectl
            fi

            if command -v aws >/dev/null 2>&1; then
                echo "aws already installed: $(aws --version)"
            else
                case "$(uname -m)" in
                    aarch64|arm64) AWS_ARCH=aarch64 ;;
                    *)             AWS_ARCH=x86_64 ;;
                esac
                echo "Installing aws CLI v2..."
                AWS_TMP="$(mktemp -d)"
                curl -fsSL "https://awscli.amazonaws.com/awscli-exe-linux-${AWS_ARCH}.zip" -o "$AWS_TMP/awscliv2.zip"
                unzip -q "$AWS_TMP/awscliv2.zip" -d "$AWS_TMP"
                sudo "$AWS_TMP/aws/install" --update
                rm -rf "$AWS_TMP"
            fi

            yq --version
            jq --version
            helm version
            kubectl version --client
            aws --version
        '''
    }
}

void installUv() {
    sh '''
        set -euo pipefail
        export PATH="$HOME/.local/bin:$PATH"
        if command -v uv >/dev/null 2>&1; then
            echo "uv already installed: $(uv --version)"
        else
            curl -LsSf https://astral.sh/uv/install.sh | sh
            export PATH="$HOME/.local/bin:$PATH"
        fi
        uv --version
    '''
}

void syncPythonDeps(String sourceDir = 'source') {
    sh """
        set -euo pipefail
        export PATH="\$HOME/.local/bin:\$PATH"
        cd ${sourceDir}
        uv sync --locked
    """
}

void installGoogleCLI() {
    sh '''
        sudo cp cloud/common/files/google-cloud-sdk.repo /etc/yum.repos.d/google-cloud-sdk.repo
        sudo yum install -y google-cloud-cli google-cloud-cli-gke-gcloud-auth-plugin
        command -v gsutil
        gsutil version -l | head -n1
    '''
}

void installPxcTools() {
    sh '''
        # install cfssl for PXC operator tests
        sudo curl -fsSL https://github.com/cloudflare/cfssl/releases/download/v1.6.5/cfssl_1.6.5_linux_amd64 -o /usr/local/bin/cfssl
        sudo curl -fsSL https://github.com/cloudflare/cfssl/releases/download/v1.6.5/cfssljson_1.6.5_linux_amd64 -o /usr/local/bin/cfssljson
        sudo chmod +x /usr/local/bin/cfssl /usr/local/bin/cfssljson

        sudo yum install -y https://repo.percona.com/yum/percona-release-latest.noarch.rpm || true
        sudo percona-release enable pxb-84-lts
        sudo yum install -y percona-xtrabackup-84
    '''
}

void installKuttl(String version = '0.27.0') {
    sh """
        export PATH="\${KREW_ROOT:-\$HOME/.krew}/bin:\$PATH"
        command -v kubectl-krew >/dev/null || {
            curl -fsSL https://github.com/kubernetes-sigs/krew/releases/latest/download/krew-linux_amd64.tar.gz | tar -xzf -
            ./krew-linux_amd64 install krew
        }

        command -v kubectl-assert >/dev/null || kubectl krew install assert

        dir="\$(mktemp -d)"
        git clone -q https://github.com/kubernetes-sigs/krew-index.git "\$dir"
        commit=\$(git -C "\$dir" log -S"v${version}" --format='%H' -- plugins/kuttl.yaml | tail -1)
        rm -rf "\$dir"

        kubectl krew install --manifest-url "https://raw.githubusercontent.com/kubernetes-sigs/krew-index/\$commit/plugins/kuttl.yaml"
        kubectl kuttl --version
    """
}

void installOpenshiftClient(String platformVersion) {
    withEnv(["PLATFORM_VER=${platformVersion}"]) {
        sh '''
            curl -s -L https://mirror.openshift.com/pub/openshift-v4/clients/ocp/$PLATFORM_VER/openshift-client-linux.tar.gz | sudo tar -C /usr/local/bin -xzf - oc
            curl -s -L https://mirror.openshift.com/pub/openshift-v4/clients/ocp/$PLATFORM_VER/openshift-install-linux.tar.gz | sudo tar -C /usr/local/bin -xzf - openshift-install
        '''
    }
}

void installEksctl() {
    sh '''
        curl -sL https://github.com/eksctl-io/eksctl/releases/latest/download/eksctl_$(uname -s)_amd64.tar.gz | sudo tar -C /usr/local/bin -xzf - && sudo chmod +x /usr/local/bin/eksctl
    '''
}

void installDoctl() {
    sh '''
        client_version=$(curl -s https://api.github.com/repos/digitalocean/doctl/releases/latest | grep '"tag_name":' | cut -d '"' -f4 | sed 's/^v//')
        curl -sL "https://github.com/digitalocean/doctl/releases/download/v$client_version/doctl-$client_version-linux-amd64.tar.gz" | tar -xz && sudo mv doctl /usr/local/bin
        doctl version
    '''
}

void installMinikube() {
    sh '''
        sudo curl -sLo /usr/local/bin/minikube https://storage.googleapis.com/minikube/releases/latest/minikube-linux-amd64
        sudo chmod +x /usr/local/bin/minikube
        minikube version
    '''
}

void installAzureCLI() {
    sh '''
        if ! command -v az &>/dev/null; then
            if [ "$JENKINS_AGENT" = "AWS" ]; then
                curl -s -L https://azurecliprod.blob.core.windows.net/install.py -o install.py
                printf "/usr/azure-cli\\n/usr/bin" | sudo python3 install.py
                sudo /usr/azure-cli/bin/python -m pip install "urllib3<2.0.0" > /dev/null
            else
                echo "Installing Azure CLI for Hetzner instances..."
                sudo rpm --import https://packages.microsoft.com/keys/microsoft.asc
                sudo cp cloud/common/files/azure-cli.repo /etc/yum.repos.d/azure-cli.repo
                sudo dnf install azure-cli -y
            fi
        fi
    '''
}

void installTrivy(String version = '0.76.0') {
    withEnv(["TRIVY_VERSION=${version}"]) {
        sh '''
            set -eu
            case "$(uname -m)" in
                aarch64|arm64) TRIVY_ARCH=ARM64 ;;
                x86_64|amd64)  TRIVY_ARCH=64bit ;;
                *) echo "Unsupported architecture: $(uname -m)"; exit 1 ;;
            esac

            [ "$(trivy --version 2>/dev/null | sed -n 's/.*Version: \\([0-9.]*\\).*/\\1/p')" = "$TRIVY_VERSION" ] && exit 0

            archive="trivy_${TRIVY_VERSION}_Linux-${TRIVY_ARCH}.tar.gz"
            url="https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_VERSION}"

            curl -fsSLO "$url/$archive"
            curl -fsSL "$url/trivy_${TRIVY_VERSION}_checksums.txt" | grep " $archive\$" | sha256sum -c -
            sudo tar -xzf "$archive" -C /usr/local/bin trivy
            rm -f "$archive"
            trivy --version
        '''
    }
}

void installExecutorDependencies(String testExecutorType) {
    switch (testExecutorType) {
        case 'kuttl':
            installKuttl()
            break

        case 'make':
            installUv()
            syncPythonDeps()
            break
    }
}

// Callers pass the platform name (gke/aks); the old provider names (gcloud/azure) are still accepted.
Boolean needsGoogleAuth(String operator, String provider) {
    return provider in ['gke', 'gcloud', 'rancher'] || operator == 'psmdb' || operator == 'pxc'
}

Boolean needsAzureCli(String operator, String provider) {
    return provider in ['aks', 'azure'] || operator == 'psmdb' || operator == 'pxc'
}

void installClusterProviderTools(String provider, String platformVersion) {
    if (provider == 'eks') {
        installEksctl()
        return
    }

    if (provider == 'doks') {
        installDoctl()
        return
    }

    if (provider == 'minikube') {
        installMinikube()
        return
    }

    if (provider == 'openshift') {
        installOpenshiftClient(platformVersion ?: 'latest')
    }
}

void installProviderDependencies(Map libraries, String operator, String provider, String platformVersion = '') {
    // PSMDB and PXC require Google and Azure CLIs on every provider.
    // Rancher uses Google CLI because clusters run on GCE.

    if (operator == 'pxc') {
        installPxcTools()
    }

    if (needsGoogleAuth(operator, provider)) {
        installGoogleCLI()
        libraries.credentials.activateGoogleCredentials()
    }

    if (needsAzureCli(operator, provider)) {
        installAzureCLI()
        libraries.credentials.activateAzureCredentials()
    }

    installClusterProviderTools(provider, platformVersion)
}

void retryDependencyInstallation(Closure installation) {
    int maxAttempts = 3

    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
        try {
            installation()
            return
        } catch (Exception error) {
            if (attempt == maxAttempts) {
                throw error
            }

            echo "Dependency installation failed on attempt ${attempt}/${maxAttempts}. Retrying in 10 seconds..."
            sleep(time: 10, unit: 'SECONDS')
        }
    }
}

void prepareNode(Map libraries, String testExecutorType, String operator, String provider, String platformVersion = '') {
    retryDependencyInstallation {
        install()
        installExecutorDependencies(testExecutorType)
        installProviderDependencies(libraries, operator, provider, platformVersion)
    }
}

return this
