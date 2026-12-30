library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

def devVersion = httpRequest("https://raw.githubusercontent.com/Percona-Lab/pmm-submodules/main/VERSION").content.trim()

properties([
    buildDiscarder(logRotator(numToKeepStr: '30')),
    parameters([
        string(defaultValue: 'main', description: 'Tag/Branch of percona/pmm to take testing/ from', name: 'GIT_BRANCH', trim: true),
        string(defaultValue: 'perconalab/pmm-server:3-dev-latest', description: 'PMM Server docker container version (image-name:version-tag)', name: 'DOCKER_VERSION', trim: true),
        choice(choices: ['amd64', 'arm64'], description: 'Architecture of the PMM server staging VM', name: 'SERVER_ARCH'),
        string(defaultValue: devVersion, description: 'Version the client is expected to report, e.g. 3.10.0. Defaults to the dev version, matching the DOCKER_VERSION default above.', name: 'PMM_VERSION', trim: true),
        string(defaultValue: 'pmm3-client_integration', description: 'Name of the playbook, e.g. pmm3-client_integration', name: 'TESTS', trim: true),
        choice(choices: ['experimental', 'testing', 'release'], description: 'Enable repo for client nodes', name: 'INSTALL_REPO'),
        string(defaultValue: '', description: 'PMM Client tarball link or FB-code', name: 'TARBALL'),
        string(defaultValue: 'PMM3testuser!', description: 'Password for the pmm server admin user', name: 'ADMIN_PASSWORD'),
        string(defaultValue: '--help', description: 'Flag for pmm framework', name: 'CLIENTS'),
        choice(choices: ['auto', 'push', 'pull'], description: 'Metrics mode for the client', name: 'METRICS_MODE'),
        booleanParam(defaultValue: false, description: 'Use on-demand instances instead of spot', name: 'USE_ONDEMAND'),
    ]),
])

def onDemand(String label) {
    return params.USE_ONDEMAND ? "${label}-ondemand" : label
}

def setupRhel() {
    sh '''
        sudo dnf install -y epel-release
        sudo dnf -y update
        sudo dnf install -y ansible-core git wget dpkg
    '''
}

def setupRhel10() {
    sh '''
        sudo dnf config-manager --set-enabled crb
        sudo dnf clean all && dnf makecache
        sudo dnf -y install https://dl.fedoraproject.org/pub/epel/epel-release-latest-10.noarch.rpm
        sudo dnf -y update
        sudo dnf install -y ansible-core git wget
    '''
}

def setupDebian() {
    sh '''
        sudo apt-get install -y dirmngr gnupg2
        echo "deb http://ppa.launchpad.net/ansible/ansible/ubuntu trusty main" | sudo tee -a /etc/apt/sources.list > /dev/null
        sudo apt-key adv --keyserver keyserver.ubuntu.com --recv-keys 93C4A3FD7BB9C367
        sudo apt update -y
        sudo apt-get install -y ansible git wget
    '''
}

def setupTrixie() {
    sh '''
        set -e
        sudo apt-get update -y
        sudo apt-get install -y gpg wget dirmngr gnupg2 git ansible
    '''
}

def setupUbuntu() {
    sh '''
        sudo apt update -y
        sudo apt install -y software-properties-common
        # apt-add-repository resolves the PPA through api.launchpad.net and retries
        # nothing itself: one truncated read there failed three concurrent builds.
        for attempt in 1 2 3 4 5; do
            if sudo apt-add-repository --yes --update ppa:ansible/ansible; then
                break
            fi
            if [ "$attempt" = 5 ]; then
                echo "apt-add-repository ppa:ansible/ansible failed after 5 attempts" >&2
                exit 1
            fi
            sleep $(( attempt * 15 ))
        done
        sudo apt-get install -y ansible git wget
    '''
}

def runPlaybook() {
    deleteDir()
    checkout poll: false, scm: [
        $class: 'GitSCM',
        branches: [[name: params.GIT_BRANCH]],
        userRemoteConfigs: [[url: 'https://github.com/percona/pmm.git']],
        extensions: [[$class: 'CloneOption', shallow: true, depth: 1]],
    ]
    sh """
        export install_repo=${params.INSTALL_REPO}
        export TARBALL_LINK=${params.TARBALL}
        ls testing/package/
        ansible-playbook \
        -vvvvv \
        --connection=local \
        --inventory 127.0.0.1, \
        --limit 127.0.0.1 testing/package/${params.TESTS}.yml
    """
}

// `family` selects the setup steps by name. A Closure parameter would be a
// MethodClosure here, which the CPS interpreter cannot serialize.
def osStage(String name, String label, String family) {
    return {
        stage(name) {
            node(onDemand(label)) {
                timeout(time: 90, unit: 'MINUTES') {
                    if (family == 'rhel') {
                        setupRhel()
                    } else if (family == 'rhel10') {
                        setupRhel10()
                    } else if (family == 'ubuntu') {
                        setupUbuntu()
                    } else if (family == 'debian') {
                        setupDebian()
                    } else if (family == 'trixie') {
                        setupTrixie()
                    } else {
                        error("unknown setup family: ${family}")
                    }
                    runPlaybook()
                }
            }
        }
    }
}

timestamps {
    def vmName
    def vmIp
    def pmmUrl

    try {
        stage('Start staging server') {
            def stagingJob = build job: 'pmm3-aws-staging-start', parameters: [
                string(name: 'DOCKER_VERSION',       value: params.DOCKER_VERSION),
                string(name: 'SERVER_ARCH',          value: params.SERVER_ARCH),
                string(name: 'CLIENT_VERSION',       value: '3-dev-latest'),
                string(name: 'DOCKER_ENV_VARIABLE',  value: '-e PMM_ENABLE_TELEMETRY=0 -e PMM_DATA_RETENTION=48h -e PMM_PERCONA_PLATFORM_ADDRESS=https://check-dev.percona.com:443 -e PMM_ENABLE_NOMAD=1'),
                string(name: 'CLIENTS',              value: params.CLIENTS),
                string(name: 'ADMIN_PASSWORD',       value: params.ADMIN_PASSWORD),
                string(name: 'NOTIFY',               value: 'false'),
                string(name: 'DAYS',                 value: '1'),
                booleanParam(name: 'USE_ONDEMAND',   value: params.USE_ONDEMAND),
            ]
            vmIp = stagingJob.buildVariables.IP
            vmName = stagingJob.buildVariables.VM_NAME
            env.PMM_SERVER_IP = vmIp
            env.ADMIN_PASSWORD = stagingJob.buildVariables.ADMIN_PASSWORD
            pmmUrl = "https://admin:${params.ADMIN_PASSWORD}@${vmIp}"
            currentBuild.description = "${params.TESTS} on ${params.SERVER_ARCH} — server ${vmIp}"
            echo "staging server ${vmName} at ${vmIp} (${stagingJob.absoluteUrl})"
        }

        stage('Point server at itself') {
            node(onDemand('min-noble-x64')) {
                try {
                    sh """
                        curl -k --location --request PUT "https://${vmIp}/v1/server/settings" \
                        --header 'Content-Type: application/json' \
                        --user admin:${params.ADMIN_PASSWORD} \
                        --data '{"pmm_public_address": "${vmIp}"}'
                    """
                } finally {
                    deleteDir()
                }
            }
        }

        stage('Package tests') {
            parallel([
                'Oracle Linux 8'   : osStage('Oracle Linux 8', 'min-ol-8-arm64', 'rhel'),
                'Oracle Linux 9'   : osStage('Oracle Linux 9', 'min-ol-9-arm64', 'rhel'),
                'Almalinux 10'     : osStage('Almalinux 10', 'min-alma-10-arm64', 'rhel10'),
                'Ubuntu 22.04'     : osStage('Ubuntu 22.04', 'min-jammy-arm64', 'ubuntu'),
                'Ubuntu 24.04'     : osStage('Ubuntu 24.04', 'min-noble-arm64', 'ubuntu'),
                'Ubuntu 26.04'     : osStage('Ubuntu 26.04', 'min-resolute-arm64', 'ubuntu'),
                'Debian 12'        : osStage('Debian 12', 'min-bookworm-arm64', 'debian'),
                'Debian 13'        : osStage('Debian 13', 'min-trixie-arm64', 'trixie'),
            ])
        }
    } finally {
        stage('Teardown') {
            if (vmName) {
                node(onDemand('min-noble-x64')) {
                    try {
                        sh "curl --insecure ${pmmUrl}/logs.zip --output logs.zip || true"
                        archiveArtifacts artifacts: 'logs.zip', allowEmptyArchive: true
                    } finally {
                        deleteDir()
                    }
                }
                build job: 'aws-staging-stop', wait: true, propagate: false, parameters: [
                    booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND),
                    string(name: 'VM', value: vmName),
                ]
            }
        }
    }
}
