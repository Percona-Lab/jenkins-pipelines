/* groovylint-disable DuplicateStringLiteral, GStringExpressionWithinString, LineLength */
library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

import groovy.transform.Field

void installCli(String PLATFORM) {
    sh """
        if [ \${CLOUD} = "AWS" ]; then
            set -o xtrace
            if [ -d aws ]; then
                rm -rf aws
            fi
            if [ ${PLATFORM} = "deb" ]; then
                sudo apt-get update
                sudo apt-get -y install wget curl unzip
            elif [ ${PLATFORM} = "rpm" ]; then
                export RHVER=\$(rpm --eval %rhel)
                if [ \${RHVER} = "7" ]; then
                    sudo sed -i 's/mirrorlist/#mirrorlist/g' /etc/yum.repos.d/CentOS-* || true
                    sudo sed -i 's|#\\s*baseurl=http://mirror.centos.org|baseurl=http://vault.centos.org|g' /etc/yum.repos.d/CentOS-* || true
                    if [ -e "/etc/yum.repos.d/CentOS-SCLo-scl.repo" ]; then
                        cat /etc/yum.repos.d/CentOS-SCLo-scl.repo
                    fi
                fi
                sudo yum -y install wget curl unzip
            fi
            curl https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip -o awscliv2.zip
            unzip awscliv2.zip
            sudo ./aws/install || true
       fi
    """
}

void cleanUpWS() {
    sh """
        sudo rm -rf ./*
    """
}

void installSbomTools() {
    sh """
        set -e
        ORAS_VERSION=1.2.3

        if ! command -v syft >/dev/null 2>&1; then
            for i in 1 2 3; do
                curl -fsSL https://raw.githubusercontent.com/anchore/syft/main/install.sh \
                    | sudo sh -s -- -b /usr/local/bin && break
                sleep 10
            done
            command -v syft >/dev/null || { echo "ERROR: syft install failed" >&2; exit 1; }
        fi

        if ! command -v oras >/dev/null 2>&1; then
            UNAME=\$(uname -m)
            case "\$UNAME" in
                x86_64)         ORAS_ARCH=amd64 ;;
                aarch64|arm64)  ORAS_ARCH=arm64 ;;
                *) echo "ERROR: unsupported arch \$UNAME for oras" >&2; exit 1 ;;
            esac
            for i in 1 2 3; do
                curl -fsSL "https://github.com/oras-project/oras/releases/download/v\${ORAS_VERSION}/oras_\${ORAS_VERSION}_linux_\${ORAS_ARCH}.tar.gz" \
                        -o /tmp/oras.tar.gz \
                    && sudo tar -xzf /tmp/oras.tar.gz -C /usr/local/bin oras \
                    && rm -f /tmp/oras.tar.gz && break
                sleep 10
            done
            command -v oras >/dev/null || { echo "ERROR: oras install failed" >&2; exit 1; }
        fi

        if ! command -v jq >/dev/null 2>&1; then
            if command -v apt-get >/dev/null 2>&1; then
                sudo apt-get update && sudo apt-get install -y jq
            elif command -v dnf >/dev/null 2>&1; then
                sudo dnf install -y jq
            elif command -v yum >/dev/null 2>&1; then
                sudo yum install -y jq
            else
                echo "ERROR: no supported package manager for jq" >&2; exit 1
            fi
        fi

        syft version | head -1
        oras version | head -1
        jq --version
    """
}

def installDependencies(def nodeName) {
    def aptNodes = ['min-bullseye-x64', 'min-bookworm-x64', 'min-focal-x64', 'min-jammy-x64', 'min-noble-x64']
    def yumNodes = ['min-ol-8-x64', 'min-centos-7-x64', 'min-ol-9-x64', 'min-amazon-2-x64']
    try{
        if (aptNodes.contains(nodeName)) {
            if(nodeName == "min-bullseye-x64" || nodeName == "min-bookworm-x64"){            
                sh '''
                    sudo apt-get update
                    sudo apt-get install -y ansible git wget
                '''
            }else if(nodeName == "min-focal-x64" || nodeName == "min-jammy-x64" || nodeName == "min-noble-x64"){
                sh '''
                    sudo apt-get update
                    sudo apt-get install -y software-properties-common
                    sudo apt-add-repository --yes --update ppa:ansible/ansible
                    sudo apt-get install -y ansible git wget
                '''
            }else {
                error "Node Not Listed in APT"
            }
        } else if (yumNodes.contains(nodeName)) {

            if(nodeName == "min-centos-7-x64" || nodeName == "min-ol-9-x64"){            
                sh '''
                    sudo yum install -y epel-release
                    sudo yum -y update
                    sudo yum install -y ansible git wget tar
                '''
            }else if(nodeName == "min-ol-8-x64"){
                sh '''
                    sudo yum install -y epel-release
                    sudo yum -y update
                    sudo yum install -y ansible-2.9.27 git wget tar
                '''
            }else if(nodeName == "min-amazon-2-x64"){
                sh '''
                    sudo amazon-linux-extras install epel
                    sudo yum -y update
                    sudo yum install -y ansible git wget
                '''
            }
            else {
                error "Node Not Listed in YUM"
            }
        } else {
            echo "Unexpected node name: ${nodeName}"
        }
    } catch (Exception e) {
        slackNotify("${SLACKNOTIFY}", "#FF0000", "[${JOB_NAME}]: Server Provision for Mini Package Testing for ${nodeName} at ${BRANCH}  FAILED !!")
    }

}

def runPlaybook(def nodeName) {

    try {
        def playbook = "ps_lts_innovation.yml"
        def playbook_path = "package-testing/playbooks/${playbook}"

        sh '''
            set -xe
            git clone --depth 1 https://github.com/Percona-QA/package-testing
        '''
        sh """
            set -xe
            export install_repo="\${install_repo}"
            export client_to_test="ps80"
            export check_warning="\${check_warnings}"
            export install_mysql_shell="\${install_mysql_shell}"
            ansible-playbook \
            --connection=local \
            --inventory 127.0.0.1, \
            --limit 127.0.0.1 \
            ${playbook_path}
        """
    } catch (Exception e) {
        slackNotify("${SLACKNOTIFY}", "#FF0000", "[${JOB_NAME}]: Mini Package Testing for ${nodeName} at ${BRANCH}  FAILED !!!")
        mini_test_error="True"
    }
}

def minitestNodes = [  "min-bullseye-x64",
                       "min-bookworm-x64",
                       "min-centos-7-x64",
                       "min-ol-8-x64",
                       "min-focal-x64",
                       "min-amazon-2-x64",
                       "min-jammy-x64",
                       "min-noble-x64",
                       "min-ol-9-x64"     ]

@Field def mini_test_error = "False"
def AWS_STASH_PATH
def PS8_RELEASE_VERSION
def product_to_test = 'innovation-lts'
def install_repo = 'testing'
def action_to_test = 'install'
def check_warnings = 'yes'
def install_mysql_shell = 'no'

pipeline {
    agent {
        label params.CLOUD == 'Hetzner' ? 'docker-x64-min' : 'docker'
    }
parameters {
        choice(
            choices: [ 'Hetzner','AWS' ],
            description: 'Cloud infra for build',
            name: 'CLOUD' )
        choice(
            choices: 'perconalab\npercona',
            description: 'Organization on hub.docker.com',
            name: 'ORGANIZATION')
        string(defaultValue: 'https://github.com/percona/percona-docker', description: 'Dockerfiles source', name: 'REPO_DOCKER')
        string(defaultValue: 'main', description: 'Tag/Branch for percona-docker repository', name: 'REPO_DOCKER_BRANCH')
        string(defaultValue: 'release-8.0.43-34', description: 'release Tag/Branch for percona-servers repository or a ps version in format 8.0.43-34', name: 'BRANCH')
        string(
            defaultValue: '1',
            description: 'RPM release value',
            name: 'RPM_RELEASE')
        choice(
            choices: 'percona\nmysql',
            description: 'Which mysql-shell version should be used in images',
            name: 'MYSQLSHELL')
        choice(
            choices: 'testing\nexperimental\nrelease',
            description: 'Repository component used to retrieve packages',
            name: 'COMPONENT')
        choice(
            choices: '#releases-ci\n#releases',
            description: 'Channel for notifications',
            name: 'SLACKNOTIFY')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps ()
    }
    stages {

        stage('Build docker containers') {
            agent {
                label 'launcher-x64'
            }
            steps {
                script {
                        withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
                        sh '''
                            if [ "${MYSQLSHELL}" = "percona" ]; then
                                Dockerfile="Dockerfile"
                            else
                                Dockerfile="Dockerfile-mysqlsh-upstream"
                            fi

                            if echo "${BRANCH}" | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+$'; then
                                PS_RELEASE=$(echo ${BRANCH} | sed 's/release-//g')
                                PS_MAJOR_RELEASE=$(echo ${BRANCH} | sed "s/release-//g" | sed "s/\\.//g" | awk '{print substr($0, 0, 2)}')
                                if [ ${PS_MAJOR_RELEASE} != "80" ]; then
                                    MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 6)}' | sed 's/-//g')
                                else
                                    MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 7)}' | sed 's/-//g')
                                fi
                            else
                                TMP=$(mktemp)
                                curl -fsSL "https://github.com/percona/percona-server/raw/refs/heads/${BRANCH}/MYSQL_VERSION" -o "${TMP}"
                                VER_MAJOR=$(awk -F= '/^MYSQL_VERSION_MAJOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                VER_MINOR=$(awk -F= '/^MYSQL_VERSION_MINOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                VER_PATCH=$(awk -F= '/^MYSQL_VERSION_PATCH/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                VER_EXTRA=$(awk -F= '/^MYSQL_VERSION_EXTRA/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                rm -f "${TMP}"
                                PS_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}${VER_EXTRA}"
                                PS_MAJOR_RELEASE="${VER_MAJOR}${VER_MINOR}"
                                MYSQL_SHELL_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}"
                            fi
                            # MySQL Shell version is pinned for 8.4.* and 9.7.* PS releases
                            case "${PS_RELEASE}" in
                                8.4.*)
                                    MYSQL_SHELL_RELEASE="26.10.0.1"
                                    ;;
                                9.7.*)
                                    MYSQL_SHELL_RELEASE="26.10.0.1"
                                    ;;
                            esac
                            MYSQL_ROUTER_RELEASE=${PS_RELEASE}

                            sudo apt-get install -y apt-transport-https ca-certificates curl gnupg-agent software-properties-common
                            sudo apt-get -y install apparmor
                            sudo aa-status
                            sudo systemctl stop apparmor
                            sudo systemctl disable apparmor
                            sudo apt-get install -y docker-ce docker-ce-cli containerd.io
                            export DOCKER_CLI_EXPERIMENTAL=enabled
                            sudo mkdir -p /usr/libexec/docker/cli-plugins/
                            sudo curl -L https://github.com/docker/buildx/releases/download/v0.37.2/buildx-v0.37.2.linux-amd64 -o /usr/libexec/docker/cli-plugins/docker-buildx
                            sudo chmod +x /usr/libexec/docker/cli-plugins/docker-buildx
                            sudo systemctl restart docker
                            sudo apt-get install -y qemu-system binfmt-support qemu-user-static
                            sudo qemu-system-x86_64 --version
                            sudo lscpu | grep -q 'sse4_2' && grep -q 'popcnt' /proc/cpuinfo && echo "Supports x86-64-v2" || echo "Does NOT support x86-64-v2"
                            sudo docker run --rm --privileged multiarch/qemu-user-static --reset -p yes
                            rm -rf percona-docker
                            git clone $(echo ${REPO_DOCKER} | sed -e "s|https://github.com/|https://x-access-token:${TOKEN}@github.com/|")
                            cd percona-docker
                            git checkout ${REPO_DOCKER_BRANCH}

                            case ${PS_MAJOR_RELEASE} in
                                80) cd percona-server-8.0 ;;
                                84) cd percona-server-8.4 ;;
                                *) cd percona-server-9.x ;;
                            esac

                            sed -i "s/ENV PS_VERSION.*/ENV PS_VERSION ${PS_RELEASE}.${RPM_RELEASE}/g" ${Dockerfile}
                            sed -i "s/ENV PS_TELEMETRY_VERSION.*/ENV PS_TELEMETRY_VERSION ${PS_RELEASE}-1/g" ${Dockerfile}
                            sed -i "s/ENV MYSQL_SHELL_VERSION.*/ENV MYSQL_SHELL_VERSION ${MYSQL_SHELL_RELEASE}-1/g" ${Dockerfile}
                            sed -i "s/ENV PS_REPO .*/ENV PS_REPO ${COMPONENT}/g" ${Dockerfile}
                            sed -i "s/ENV PS_VERSION.*/ENV PS_VERSION ${PS_RELEASE}.${RPM_RELEASE}/g" ${Dockerfile}.aarch64
                            sed -i "s/ENV PS_TELEMETRY_VERSION.*/ENV PS_TELEMETRY_VERSION ${PS_RELEASE}-1/g" ${Dockerfile}.aarch64
                            sed -i "s/ENV MYSQL_SHELL_VERSION.*/ENV MYSQL_SHELL_VERSION ${MYSQL_SHELL_RELEASE}-1/g" ${Dockerfile}.aarch64
                            sed -i "s/ENV PS_REPO .*/ENV PS_REPO testing/g" ${Dockerfile}.aarch64
                            sed -i "s/^\\s*percona-release enable mysql-shell/#&/" ${Dockerfile}
                            sed -i "s/^\\s*percona-release enable mysql-shell/#&/" ${Dockerfile}.aarch64
                            sudo docker --version

                            if [ ${COMPONENT} = "experimental" ]; then
                                FR_BUILD="-fr"
                            else
                                FR_BUILD=""
                            fi

                            if [ ${ORGANIZATION} != "percona" ]; then
                                sudo docker builder prune -af
                                sudo docker build --provenance=false -t perconalab/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64 --progress plain --platform="linux/amd64" -f ${Dockerfile} .
                                sudo docker buildx build --provenance=false --platform linux/arm64 -t perconalab/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64 --load -f ${Dockerfile}.aarch64 .
                            else
                                sudo docker pull perconalab/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64
                                sudo docker tag perconalab/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64 percona/percona-server:${PS_RELEASE}.${RPM_RELEASE}-amd64
                                sudo docker pull perconalab/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64
                                sudo docker tag perconalab/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64 percona/percona-server:${PS_RELEASE}.${RPM_RELEASE}-arm64
                            fi

                            cd ../mysql-router
                            sed -i "s/ENV ROUTE_VERSION.*/ENV ROUTE_VERSION ${PS_RELEASE}.${RPM_RELEASE}/g" Dockerfile
                            sed -i "s/ENV MYSQL_SHELL_VERSION.*/ENV MYSQL_SHELL_VERSION ${MYSQL_SHELL_RELEASE}-1/g" Dockerfile
                            sed -i "s/^\\s*percona-release enable mysql-shell experimental;/#&/" Dockerfile

                            case ${PS_MAJOR_RELEASE} in
                                80) echo "no sed command is required" ;;
                                84) sed -i "s/percona-release enable ps-80 testing/percona-release enable ps-84-lts ${COMPONENT}/g" Dockerfile ;;
                                97) sed -i "s/percona-release enable ps-80 testing/percona-release enable ps-97-lts ${COMPONENT}/g" Dockerfile ;;
                                *) sed -i "s/percona-release enable ps-80 testing/percona-release enable ps-9x-innovation ${COMPONENT}/g" Dockerfile ;;
                            esac

                            if [ ${ORGANIZATION} != "percona" ]; then
                                sudo docker build --provenance=false -t perconalab/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64 --platform="linux/amd64" .
                                sudo docker build --provenance=false -t perconalab/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64 --platform="linux/arm64" .
                            else
                                sudo docker pull perconalab/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64
                                sudo docker tag perconalab/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64 percona/percona-mysql-router:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64
                                sudo docker pull perconalab/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64
                                sudo docker tag perconalab/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64 percona/percona-mysql-router:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64
                            fi

                            sudo docker images
                        '''
                        }
                        withCredentials([
                        usernamePassword(credentialsId: 'hub.docker.com',
                        passwordVariable: 'PASS',
                        usernameVariable: 'USER'
                        )]) {
                        sh '''
                            echo "${PASS}" | sudo docker login -u "${USER}" --password-stdin
                            if echo "${BRANCH}" | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+$'; then
                                PS_RELEASE=$(echo ${BRANCH} | sed 's/release-//g')
                                PS_MAJOR_RELEASE=$(echo ${BRANCH} | sed "s/release-//g" | sed "s/\\.//g" | awk '{print substr($0, 0, 2)}')
                                if [ ${PS_MAJOR_RELEASE} != "80" ]; then
                                    MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 6)}' | sed 's/-//g')
                                else
                                    MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 7)}' | sed 's/-//g')
                                fi
                            else
                                TMP=$(mktemp)
                                curl -fsSL "https://github.com/percona/percona-server/raw/refs/heads/${BRANCH}/MYSQL_VERSION" -o "${TMP}"
                                VER_MAJOR=$(awk -F= '/^MYSQL_VERSION_MAJOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                VER_MINOR=$(awk -F= '/^MYSQL_VERSION_MINOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                VER_PATCH=$(awk -F= '/^MYSQL_VERSION_PATCH/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                VER_EXTRA=$(awk -F= '/^MYSQL_VERSION_EXTRA/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                                rm -f "${TMP}"
                                PS_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}${VER_EXTRA}"
                                PS_MAJOR_RELEASE="${VER_MAJOR}${VER_MINOR}"
                                MYSQL_SHELL_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}"
                            fi
                            MYSQL_ROUTER_RELEASE=${PS_RELEASE}
                            if [ ${COMPONENT} = "experimental" ]; then
                                FR_BUILD="-fr"
                            else
                                FR_BUILD=""
                            fi
                            sudo docker tag ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64 ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}-amd64
                            sudo docker push ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64
                            sudo docker push ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}-amd64
                            sudo docker tag ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64 ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}-arm64
                            sudo docker push ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64
                            sudo docker push ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}-arm64
                            sudo docker tag ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64 ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}-amd64
                            sudo docker push ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64
                            sudo docker push ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}-amd64
                            sudo docker tag ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64 ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}-arm64
                            sudo docker push ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64
                            sudo docker push ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}-arm64
                       '''
                       }
                       sh '''
                           if echo "${BRANCH}" | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+$'; then
                               PS_RELEASE=$(echo ${BRANCH} | sed 's/release-//g')
                               PS_MAJOR_RELEASE=$(echo ${BRANCH} | sed "s/release-//g" | sed "s/\\.//g" | awk '{print substr($0, 0, 2)}')
                               if [ ${PS_MAJOR_RELEASE} != "80" ]; then
                                   MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 6)}' | sed 's/-//g')
                               else
                                   MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 7)}' | sed 's/-//g')
                               fi
                           else
                               TMP=$(mktemp)
                               curl -fsSL "https://github.com/percona/percona-server/raw/refs/heads/${BRANCH}/MYSQL_VERSION" -o "${TMP}"
                               VER_MAJOR=$(awk -F= '/^MYSQL_VERSION_MAJOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               VER_MINOR=$(awk -F= '/^MYSQL_VERSION_MINOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               VER_PATCH=$(awk -F= '/^MYSQL_VERSION_PATCH/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               VER_EXTRA=$(awk -F= '/^MYSQL_VERSION_EXTRA/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               rm -f "${TMP}"
                               PS_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}${VER_EXTRA}"
                               PS_MAJOR_RELEASE="${VER_MAJOR}${VER_MINOR}"
                               MYSQL_SHELL_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}"
                           fi
                           MYSQL_ROUTER_RELEASE=${PS_RELEASE}
                           if [ ${COMPONENT} = "experimental" ]; then
                               FR_BUILD="-fr"
                           else
                               FR_BUILD=""
                           fi
                           sudo docker manifest create --amend ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE} \
                               ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64 \
                               ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64
                           sudo docker manifest annotate ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE} ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64 --os linux --arch arm64 --variant v8
                           sudo docker manifest annotate ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE} ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64 --os linux --arch amd64
                           sudo docker manifest inspect ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker manifest create --amend ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE} \
                               ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64 \
                               ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64
                           sudo docker manifest annotate ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE} ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-arm64 --os linux --arch arm64 --variant v8
                           sudo docker manifest annotate ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE} ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}-amd64 --os linux --arch amd64
                           sudo docker manifest inspect ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${MYSQL_ROUTER_RELEASE}.${RPM_RELEASE}
                       '''
                       withCredentials([
                       usernamePassword(credentialsId: 'hub.docker.com',
                       passwordVariable: 'PASS',
                       usernameVariable: 'USER'
                       )]) {
                       sh '''
                           if echo "${BRANCH}" | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+$'; then
                               PS_RELEASE=$(echo ${BRANCH} | sed 's/release-//g')
                               PS_MAJOR_RELEASE=$(echo ${BRANCH} | sed "s/release-//g" | awk -F'.' '{print $1"."$2}')
                               PS_MAJOR_FULL_RELEASE=$(echo ${BRANCH} | sed "s/release-//g" | sed "s/-.*//g")
                               if [ ${PS_MAJOR_RELEASE} != "8.0" ]; then
                                   MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 6)}' | sed 's/-//g')
                               else
                                   MYSQL_SHELL_RELEASE=$(echo ${BRANCH} | sed 's/release-//g' | awk '{print substr($0, 0, 7)}' | sed 's/-//g')
                               fi
                           else
                               TMP=$(mktemp)
                               curl -fsSL "https://github.com/percona/percona-server/raw/refs/heads/${BRANCH}/MYSQL_VERSION" -o "${TMP}"
                               VER_MAJOR=$(awk -F= '/^MYSQL_VERSION_MAJOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               VER_MINOR=$(awk -F= '/^MYSQL_VERSION_MINOR/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               VER_PATCH=$(awk -F= '/^MYSQL_VERSION_PATCH/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               VER_EXTRA=$(awk -F= '/^MYSQL_VERSION_EXTRA/{gsub(/[ \\r\\t]/,"",$2); print $2}' "${TMP}")
                               rm -f "${TMP}"
                               PS_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}${VER_EXTRA}"
                               PS_MAJOR_RELEASE="${VER_MAJOR}.${VER_MINOR}"
                               PS_MAJOR_FULL_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}"
                               MYSQL_SHELL_RELEASE="${VER_MAJOR}.${VER_MINOR}.${VER_PATCH}"
                           fi
                           MYSQL_ROUTER_RELEASE=${PS_RELEASE}
                           if [ ${COMPONENT} = "experimental" ]; then
                               FR_BUILD="-fr"
                           else
                               FR_BUILD=""
                           fi
                           echo "${PASS}" | sudo docker login -u "${USER}" --password-stdin
                           sudo docker manifest push ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE} ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_MAJOR_FULL_RELEASE} ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_MAJOR_RELEASE} ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker manifest push ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE} ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_MAJOR_FULL_RELEASE} ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_MAJOR_RELEASE} ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           if [ ${PS_MAJOR_RELEASE} = "8.4" ]; then
                               sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-server${FR_BUILD}:latest ${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                               sudo docker buildx imagetools create -t ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:latest ${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}
                           fi
                       '''
                       }
                }
            }
        }
        stage('Attach SBOMs') {
            agent {
                label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
            }
            when {
                expression {
                    // Container-image SBOM generation/attach only applies to
                    // PS releases newer than 9.7
                    def rel = sh(returnStdout: true, script: """
                        if echo '${BRANCH}' | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+\$'; then
                            echo '${BRANCH}' | sed 's/release-//g'
                        else
                            TMP=\$(mktemp)
                            curl -fsSL "https://github.com/percona/percona-server/raw/refs/heads/${BRANCH}/MYSQL_VERSION" -o "\${TMP}"
                            VER_MAJOR=\$(awk -F= '/^MYSQL_VERSION_MAJOR/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            VER_MINOR=\$(awk -F= '/^MYSQL_VERSION_MINOR/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            VER_PATCH=\$(awk -F= '/^MYSQL_VERSION_PATCH/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            VER_EXTRA=\$(awk -F= '/^MYSQL_VERSION_EXTRA/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            rm -f "\${TMP}"
                            echo "\${VER_MAJOR}.\${VER_MINOR}.\${VER_PATCH}\${VER_EXTRA}"
                        fi
                    """).trim()

                    env.PS_RELEASE = rel
                    def (majorStr, minorStr) = rel.tokenize('.')[0..1]
                    int major = majorStr as int
                    int minor = minorStr as int

                    return (major > 9) || (major == 9 && minor >= 7)
                }
            }
            steps {
                script {
                    installSbomTools()

                    def FR_BUILD = (params.COMPONENT == 'experimental') ? '-fr' : ''
                    def RPM_RELEASE = params.RPM_RELEASE
                    def PS_RELEASE = env.PS_RELEASE
                    def ORGANIZATION = params.ORGANIZATION

                    def images = [
                        'percona-server': "${ORGANIZATION}/percona-server${FR_BUILD}"
                    ]

                    withCredentials([usernamePassword(credentialsId: 'hub.docker.com',
                                                      passwordVariable: 'PASS',
                                                      usernameVariable: 'USER')]) {
                        sh 'echo "${PASS}" | sudo docker login -u "${USER}" --password-stdin'
                        sh 'echo "${PASS}" | oras login -u "${USER}" --password-stdin docker.io'

                        images.each { name, repo ->
                            sh """
                                set -e
                                MANIFEST_TAG="${repo}:${PS_RELEASE}.${RPM_RELEASE}"
                                ORAS_REF="docker.io/${repo}"
                                INSPECT=\$(oras manifest fetch "\${ORAS_REF}:${PS_RELEASE}.${RPM_RELEASE}")

                                for ARCH in amd64 arm64; do
                                    DIGEST=\$(echo "\${INSPECT}" \
                                        | jq -r --arg a "\${ARCH}" '.manifests[] | select(.platform.architecture==\$a) | .digest')
                                    [ -n "\${DIGEST}" ] || { echo "ERROR: failed to resolve \${ARCH} digest for ${name}" >&2; exit 1; }

                                    SBOM_FILE="${name}-${PS_RELEASE}.${RPM_RELEASE}-\${ARCH}.cdx.json"
                                    PURL="pkg:oci/${name}@\${DIGEST}?repository_url=${repo}"

                                    echo "Generating CycloneDX 1.6 SBOM for ${name} (\${ARCH})..."
                                    syft scan "registry:\${MANIFEST_TAG}-\${ARCH}" \
                                        --source-name "${name}" \
                                        --source-version "${PS_RELEASE}" \
                                        -o "cyclonedx-json@1.6=\${SBOM_FILE}"

                                    jq --arg purl "\${PURL}" --arg ver "${PS_RELEASE}" '.metadata.component = {
                                        "bom-ref": \$purl,
                                        "type": "application",
                                        "name": "${name}",
                                        "version": \$ver,
                                        "purl": \$purl
                                    }' "\${SBOM_FILE}" > "\${SBOM_FILE}.tmp" && mv "\${SBOM_FILE}.tmp" "\${SBOM_FILE}"

                                    COMPONENT_COUNT=\$(jq '.components | length' "\${SBOM_FILE}")
                                    [ "\${COMPONENT_COUNT}" -ge 10 ] || { echo "ERROR: ${name}/\${ARCH} SBOM has only \${COMPONENT_COUNT} components" >&2; exit 1; }

                                    oras attach --artifact-type application/vnd.cyclonedx+json \
                                        "\${ORAS_REF}@\${DIGEST}" "\${SBOM_FILE}"

                                    echo "SBOM attached for ${name} (\${ARCH}):"
                                    oras discover --format tree "\${ORAS_REF}@\${DIGEST}"
                                done
                            """
                        }
                    }

                    archiveArtifacts artifacts: '*.cdx.json', allowEmptyArchive: false, fingerprint: true
                }
            }
        }
    stage('Check by Trivy') {
        agent {
           label params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'min-focal-x64'
        }
        environment {
            TRIVY_LOG = "trivy-high-junit.xml"
        }
        steps {
            script {
                try {
                    // 🔹 Install Trivy if not present
                    installTrivy(method: 'apt')

                // 🔹 Define the image tags
                    def PS_RELEASE = sh(returnStdout: true, script: """
                        if echo '${BRANCH}' | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+\$'; then
                            echo '${BRANCH}' | sed 's/release-//g'
                        else
                            TMP=\$(mktemp)
                            curl -fsSL "https://github.com/percona/percona-server/raw/refs/heads/${BRANCH}/MYSQL_VERSION" -o "\${TMP}"
                            VER_MAJOR=\$(awk -F= '/^MYSQL_VERSION_MAJOR/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            VER_MINOR=\$(awk -F= '/^MYSQL_VERSION_MINOR/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            VER_PATCH=\$(awk -F= '/^MYSQL_VERSION_PATCH/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            VER_EXTRA=\$(awk -F= '/^MYSQL_VERSION_EXTRA/{gsub(/[ \\r\\t]/,"",\$2); print \$2}' "\${TMP}")
                            rm -f "\${TMP}"
                            echo "\${VER_MAJOR}.\${VER_MINOR}.\${VER_PATCH}\${VER_EXTRA}"
                        fi
                    """).trim()
                    env.GIT_COMMIT_ID = sh(returnStdout: true, script: """
                        if echo '${BRANCH}' | grep -Eq '^release-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+\$'; then
                            echo ''
                        else
                            git ls-remote https://github.com/percona/percona-server.git "refs/heads/${BRANCH}" | cut -f1
                        fi
                    """).trim()
                    def FR_BUILD = (env.COMPONENT in ['experimental']) ? '-fr' : ''
                    def imageList = [
                        "${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64",
                        "${ORGANIZATION}/percona-server${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64",
                        "${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-amd64",
                        "${ORGANIZATION}/percona-mysql-router${FR_BUILD}:${PS_RELEASE}.${RPM_RELEASE}-arm64"
                    ]
                    env.TRIVY_IMAGES = imageList.join(', ')

                // 🔹 Scan images and store logs
                    imageList.each { image ->
                        echo "🔍 Scanning ${image}..."
                        def result = sh(script: """
                            sudo trivy image --quiet \
                                      --format table \
                                      --timeout 10m0s \
                                      --ignore-unfixed \
                                      --exit-code 1 \
                                      --scanners vuln \
                                      --severity HIGH,CRITICAL ${image}
                        """, returnStatus: true)
                        echo "Actual Trivy exit code: ${result}"

                    // 🟡 Mark build as unstable if vulnerabilities are found
                        if (result != 0) {
                            sh """
                            sudo trivy image --quiet \
                                         --format table \
                                         --timeout 10m0s \
                                         --ignore-unfixed \
                                         --exit-code 0 \
                                         --scanners vuln \
                                         --severity HIGH,CRITICAL ${image} | tee -a ${TRIVY_LOG}
                            """
                            unstable "⚠️ Trivy detected vulnerabilities in ${image}. See ${TRIVY_LOG} for details."
                        } else {
                            echo "✅ No critical vulnerabilities found in ${image}."
                        }
                    }
                } catch (Exception e) {
                    unstable "⚠️ Trivy scan failed: ${e.message}"
                } // try
            } // script
          } // steps
        } // stage
        stage('Get PS build info') {
            agent {
                label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
            }
            when {
                // Same condition as 'Run docker tests on ps80'
                expression {
                    params.COMPONENT != 'experimental' && params.BRANCH ==~ /^release-\d+\.\d+\.\d+-\d+$/
                }
            }
            steps {
                script {
                    // test-ps-docker-image compares `mysqld --version` with the expected version and revision.
                    // The revision is read from the pushed image and checked against the head of BRANCH.
                    env.PS_TEST_VERSION = params.BRANCH.replaceFirst(/^release-/, '')
                    env.PS_TEST_REVISION = getImageRevision(
                        image: "${params.ORGANIZATION}/percona-server:${env.PS_TEST_VERSION}-amd64",
                        binary: 'mysqld',
                        gitRef: params.BRANCH,
                        gitRepos: ['https://github.com/percona/percona-server.git',
                                   'https://github.com/percona/percona-server-private.git'])
                    echo "PS tests: version ${env.PS_TEST_VERSION}, revision ${env.PS_TEST_REVISION}"
                }
            }
            post {
                always {
                    deleteDir()
                }
            }
        } // stage
        stage('Run docker tests on ps80') {
            agent {
                label 'launcher-x64'
            }
            when {
                // Only release builds are tested: branch builds (trunk, 8.4, 9.7) have no matching
                // PRODUCT_TO_TEST for every line (e.g. trunk) and -fr (experimental) images are not
                // covered by test-ps-docker-image.
                expression {
                    params.COMPONENT != 'experimental' && params.BRANCH ==~ /^release-\d+\.\d+\.\d+-\d+$/
                }
            }
            options {
                timeout(time: 30, unit: 'MINUTES')
            }
            steps {
                script {
                    // PRODUCT_TO_TEST selects the PS line (e.g. PS84), the version and revision of the
                    // image built here are passed as overrides, so VERSIONS is not used for them.
                    def ps = params.BRANCH.replaceFirst(/^release-/, '').tokenize('.')
                    String product = "PS${ps[0]}${ps[1]}".toString()
                    if (!(product in ['PS80', 'PS84', 'PS97'])) {
                        // other 9.x releases are Innovation releases
                        product = (ps[0] == '9') ? 'PS_INN_LTS' : ''
                    }
                    if (!product) {
                        error "No test-ps-docker-image PRODUCT_TO_TEST matches PS ${ps[0]}.${ps[1]}"
                    }
                    runRemoteJob(server: 'https://ps80.cd.percona.com',
                                 job: 'test-ps-docker-image',
                                 credentialsId: 'JNKPERCONA_PS80_TOKEN',
                                 parameters: [
                                     DOCKER_ACC: params.ORGANIZATION,
                                     PRODUCT_TO_TEST: product,
                                     PS_VERSION_OVERRIDE: env.PS_TEST_VERSION,
                                     PS_REVISION_OVERRIDE: env.PS_TEST_REVISION
                                 ])
                }
            }
            post {
                always {
                    deleteDir()
                }
            }
        } // stage
    }
    post {
        success {
            script {
                def slackChannel = (env.BRANCH in ['trunk', '9.7', '8.4']) ? '#mysql_operators' : env.SLACKNOTIFY
                if (slackChannel) {
                    slackNotify(slackChannel, "#00FF00", "✅ ${ORGANIZATION == 'perconalab' ? '🧪 ' : '🦾 '}[${JOB_NAME}]: (${ORGANIZATION}) Docker build has been finished successfully for ${BRANCH} - [${BUILD_URL}]\nImages: ${env.TRIVY_IMAGES ?: 'N/A'}${env.GIT_COMMIT_ID ? '\nCommit: ' + env.GIT_COMMIT_ID : ''}${env.REMOTE_BUILD_URL ? '\nTests: ' + env.REMOTE_BUILD_URL : ''}")
                }
            }
            deleteDir()
        }
        unstable {
            script {
                def slackChannel = (env.BRANCH in ['trunk', '9.7', '8.4']) ? '#mysql_operators' : env.SLACKNOTIFY
                if (slackChannel) {
                    slackNotify(slackChannel, "#FFFF00", "⚠️ ${ORGANIZATION == 'perconalab' ? '🧪 ' : '🦾 '}[${JOB_NAME}]: (${ORGANIZATION}) Docker build finished with warnings (Trivy) for ${BRANCH} - [${BUILD_URL}]\nImages: ${env.TRIVY_IMAGES ?: 'N/A'}${env.GIT_COMMIT_ID ? '\nCommit: ' + env.GIT_COMMIT_ID : ''}${env.REMOTE_BUILD_URL ? '\nTests: ' + env.REMOTE_BUILD_URL : ''}")
                }
            }
            deleteDir()
        }
        failure {
            slackNotify("${SLACKNOTIFY}", "#FF0000", "❌ ${ORGANIZATION == 'perconalab' ? '🧪 ' : '🦾 '}[${JOB_NAME}]: (${ORGANIZATION}) Docker build failed for ${BRANCH} - [${BUILD_URL}]${env.REMOTE_BUILD_URL ? '\nTests: ' + env.REMOTE_BUILD_URL : ''}")
            deleteDir()
        }
        always {
            sh '''
                sudo rm -rf ./*
            '''
            script {
                currentBuild.description = "Built on ${BRANCH} for ${ORGANIZATION} organization${env.REMOTE_BUILD_URL ? ", tests: ${env.REMOTE_BUILD_URL}" : ""}"
            }
            deleteDir()
        }
    }
}
