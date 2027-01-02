/* groovylint-disable DuplicateStringLiteral, GStringExpressionWithinString, LineLength */
library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/adivinho/jenkins-pipelines.git'
]) _

import groovy.transform.Field

void installCli() {
    sh """
        free -h
        set -o xtrace
        if [ -d aws ]; then
            rm -rf aws
        fi
        cat /etc/os-release
        if command -v apt-get > /dev/null 2>&1; then
            sudo apt-get update
            sudo apt-get -y install wget curl unzip
        elif command -v yum > /dev/null 2>&1; then
            export RHVER=\$(rpm --eval %rhel)
            if [ \${RHVER} = "7" ]; then
                sudo sed -i 's/mirrorlist/#mirrorlist/g' /etc/yum.repos.d/CentOS-* || true
                sudo sed -i 's|#\\s*baseurl=http://mirror.centos.org|baseurl=http://vault.centos.org|g' /etc/yum.repos.d/CentOS-* || true
                if [ -e "/etc/yum.repos.d/CentOS-SCLo-scl.repo" ]; then
                    cat /etc/yum.repos.d/CentOS-SCLo-scl.repo
                fi
            fi
            sudo yum -y install unzip
        fi
        curl https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip -o awscliv2.zip
        unzip awscliv2.zip
        sudo ./aws/install || true
    """
}

// Debian Bullseye repositories are archived: point apt to snapshot.debian.org.
// This block is inserted into ps_builder.sh right before the first "apt-get update".
void writeBullseyeSnapshotBlock() {
    writeFile file: 'bullseye_snapshot_block.sh', text: '''export DIST="$(. /etc/os-release && echo "$VERSION_CODENAME")"
if [ "${DIST}" == "bullseye" ]; then
            sed -i -E '/bullseye(-security|-updates)?[[:space:]]/d' /etc/apt/sources.list
cat <<'EOF' | tee -a /etc/apt/sources.list
deb [check-valid-until=no] http://snapshot.debian.org/archive/debian/20260830T000000Z/ bullseye main
deb [check-valid-until=no] http://snapshot.debian.org/archive/debian/20260830T000000Z/ bullseye-updates main
deb [check-valid-until=no] http://snapshot.debian.org/archive/debian-security/20260830T000000Z/ bullseye-security main
EOF
fi
'''
}

void buildStage(String DOCKER_OS, String STAGE_PARAM) {
    writeBullseyeSnapshotBlock()
    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
      sh """
          set -o xtrace
          mkdir -p test
          # GIT_REPO can be either a public (percona-server) or a private (percona-server-private) repository
          if echo "${GIT_REPO}" | grep -q -- '-private'; then
              IS_PRIVATE_REPO=1
          else
              IS_PRIVATE_REPO=0
          fi
          if [ \${FIPSMODE} = "YES" ]; then
              if [ \${IS_PRIVATE_REPO} = 1 ]; then
                  wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${BRANCH}
              else
                  curl -s -O \$(echo \${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/\${BRANCH}/MYSQL_VERSION
              fi
              MYSQL_VERSION_MINOR=\$(grep MYSQL_VERSION_MINOR MYSQL_VERSION | awk -F= '{print \$2}')
              if [ \${MYSQL_VERSION_MINOR} = "0" ]; then
                  PRO_BRANCH="8.0"
              elif [ \${MYSQL_VERSION_MINOR} = "4" ]; then
                  PRO_BRANCH="8.4"
              else
                  PRO_BRANCH="trunk"
              fi
              curl -L -H "Authorization: Bearer \${TOKEN}" \
                      -H "Accept: application/vnd.github.v3.raw" \
                      -o ps_builder.sh \
                      "https://api.github.com/repos/percona/percona-server-private-build/contents/build-ps/percona-server-8.0_builder.sh?ref=\${PRO_BRANCH}"
              sed -i 's|percona-server-server/usr|percona-server-server-pro/usr|g' ps_builder.sh
              sed -i 's|dbg-package=percona-server-dbg|dbg-package=percona-server-pro-dbg|g' ps_builder.sh
          else
              if [ \${IS_PRIVATE_REPO} = 1 ]; then
                  wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O ps_builder.sh \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/build-ps/percona-server-8.0_builder.sh?ref=${BRANCH}
              else
                  wget \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/build-ps/percona-server-8.0_builder.sh -O ps_builder.sh || curl \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/build-ps/percona-server-8.0_builder.sh -o ps_builder.sh
              fi
          fi
          if [ \${IS_PRIVATE_REPO} = 1 ]; then
              # Private repository: clone with the token into the percona-server directory expected by the builder
              sed -i "s|git clone --depth 1 --branch \\\$BRANCH \\\"\\\$REPO\\\"|git clone --depth 1 --branch \\\$BRANCH \$(echo ${GIT_REPO}| sed -re 's|github.com|${TOKEN}@github.com|') percona-server|g" ps_builder.sh
              grep "git clone" ps_builder.sh
          fi
          # Insert the Debian Bullseye snapshot block right before the first "apt-get update"
          awk 'FNR==NR { block = block \$0 "\\n"; next } !done && /apt-get update/ { printf "%s", block; done = 1 } { print }' bullseye_snapshot_block.sh ps_builder.sh > ps_builder.sh.tmp && mv ps_builder.sh.tmp ps_builder.sh
          grep -n -B1 -A10 'export DIST=' ps_builder.sh
          ls -la
          export build_dir=\$(pwd -P)
          if [ "$DOCKER_OS" = "none" ]; then
              set -o xtrace
              cd \${build_dir}
              if [ \${FIPSMODE} = "YES" ]; then
                  git clone --depth 1 --branch \${PRO_BRANCH} https://x-access-token:${TOKEN}@github.com/percona/percona-server-private-build.git percona-server-private-build
                  mv -f \${build_dir}/percona-server-private-build/build-ps \${build_dir}/test/.
              fi
              if [ -f ./test/percona-server-8.0.properties ]; then
                  . ./test/percona-server-8.0.properties
              fi
              sudo bash -x ./ps_builder.sh --builddir=\${build_dir}/test --install_deps=1
              SBOM_PARAM=""
              if [ "${ENABLE_SBOM}" = "ON" ]; then SBOM_PARAM="--sbom=1"; fi
              if [ ${BUILD_TOKUDB_TOKUBACKUP} = "ON" ]; then
                  bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --build_tokudb_tokubackup=1 --perconaft_branch=${PERCONAFT_BRANCH} --tokubackup_branch=${TOKUBACKUP_BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}
              else
                  bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --perconaft_branch=${PERCONAFT_BRANCH} --tokubackup_branch=${TOKUBACKUP_BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}
              fi
          else
              docker run -u root --shm-size=16g --cap-add=SYS_NICE -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
                  set -o xtrace
                  cd \${build_dir}
                  if [ \${FIPSMODE} = "YES" ]; then
                      git clone --depth 1 --branch \${PRO_BRANCH} https://x-access-token:${TOKEN}@github.com/percona/percona-server-private-build.git percona-server-private-build
                      mv -f \${build_dir}/percona-server-private-build/build-ps \${build_dir}/test/.
                  fi
                  if [ -f ./test/percona-server-8.0.properties ]; then
                      . ./test/percona-server-8.0.properties
                  fi
                  bash -x ./ps_builder.sh --builddir=\${build_dir}/test --install_deps=1
                  SBOM_PARAM=""
                  if [ \"${ENABLE_SBOM}\" = \"ON\" ]; then SBOM_PARAM=\"--sbom=1\"; fi
                  if [ ${BUILD_TOKUDB_TOKUBACKUP} = \"ON\" ]; then
                      bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --build_tokudb_tokubackup=1 --perconaft_branch=${PERCONAFT_BRANCH} --tokubackup_branch=${TOKUBACKUP_BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}
                  else
                      bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --perconaft_branch=${PERCONAFT_BRANCH} --tokubackup_branch=${TOKUBACKUP_BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}
                  fi"
          fi
      """
    }
}

void cleanUpWS() {
    sh """
        sudo rm -rf ./*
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
        slackNotify("${SLACKNOTIFY}", "#FF0000", "❌ [${JOB_NAME}]: Server Provision for Mini Package Testing for ${nodeName} at ${BRANCH}  FAILED !!")
    }

}

def runPlaybook(def nodeName) {
    script {
            env.PS_RELEASE = sh(returnStdout: true, script: "echo ${BRANCH} | sed 's/release-//g'").trim()
            echo "PS_RELEASE : ${env.PS_RELEASE}"
            env.PS_VERSION_SHORT_KEY=  sh(script: """echo ${PS_RELEASE} | awk -F'.' '{print \$1 \".\" \$2}'""", returnStdout: true).trim()
            echo "Version is : ${env.PS_VERSION_SHORT_KEY}"
            env.PS_VERSION_SHORT = "PS${env.PS_VERSION_SHORT_KEY.replace('.', '')}"
            echo "Value is : ${env.PS_VERSION_SHORT}"
            echo "Using PS_VERSION_SHORT in another function: ${env.PS_VERSION_SHORT}"
            def playbook
            if (env.PS_VERSION_SHORT == 'PS80') {
                playbook = "ps_80.yml"
            } else {
                playbook = "ps_84.yml"
            }
            def client_to_test = PS_VERSION_SHORT
            def playbook_path = "package-testing/playbooks/${playbook}"
            sh '''
                set -xe
                git clone --depth 1 https://github.com/Percona-QA/package-testing
            '''
            def exitCode = sh(
                script: """
                    set -xe
                    export install_repo="\${install_repo}"
                    export client_to_test="ps80"
                    export check_warning="\${check_warnings}"
                    export install_mysql_shell="${env.INSTALL_MYSQL_SHELL}"
                    ansible-playbook \
                        --connection=local \
                        --inventory 127.0.0.1, \
                        --limit 127.0.0.1 \
                        ${playbook_path}
                """,
                returnStatus: true
            )
            if (exitCode != 0) {
                error "Ansible playbook failed on ${nodeName} with exit code ${exitCode}"
            }
        }
    }
def minitestNodes = [  "min-bullseye-x64",
                       "min-bookworm-x64",
                       "min-ol-8-x64",
                       "min-amazon-2-x64",
                       "min-jammy-x64",
                       "min-noble-x64",
                       "min-ol-9-x64" ,  
                         ]

def package_tests_ps80(def nodes) {
    def stepsForParallel = [:]
    for (int i = 0; i < nodes.size(); i++) {
        def nodeName = nodes[i]
        stepsForParallel[nodeName] = {
            stage("Minitest run on ${nodeName}") {
                node(nodeName) {
                        installDependencies(nodeName)
                        runPlaybook(nodeName)
                }
            }
        }
    }
    parallel stepsForParallel
}
def docker_test() {
    def stepsForParallel = [:] 
        stepsForParallel['Run for ARM64'] = {
            node('docker-32gb-aarch64') {
                stage("Docker tests for ARM64") {
                    script{
                        sh '''
                            echo "running test for ARM"
                            export DOCKER_PLATFORM=linux/arm64
                            # disable THP on the host for TokuDB
                            echo "echo never > /sys/kernel/mm/transparent_hugepage/enabled" > disable_thp.sh
                            echo "echo never > /sys/kernel/mm/transparent_hugepage/defrag" >> disable_thp.sh
                            chmod +x disable_thp.sh
                            sudo ./disable_thp.sh
                            # run test
                            export PATH=${PATH}:~/.local/bin
                            sudo yum install -y python3 python3-pip
                            rm -rf package-testing
                            git clone https://github.com/Percona-QA/package-testing.git --depth 1
                            cd package-testing/docker-image-tests/ps-arm
                            pip3 install --user -r requirements.txt
                            export PS_VERSION="${PS_RELEASE}-arm64"
                            export PS_REVISION="${PS_REVISION}"
                            export DOCKER_ACC="${DOCKER_ACC}"
                            echo "printing variables: \$DOCKER_ACC , \$PS_VERSION , \$PS_REVISION "
                            ./run.sh
                        '''
                    }
                }
                stage('Docker image version check for ARM64'){
                    script{
                        sh '''
                            export PS_VERSION="${PS_RELEASE}-arm64"
                            fetched_docker_version=$(docker run -i --rm -e MYSQL_ROOT_PASSWORD=asdasd ${DOCKER_ACC}/percona-server:${PS_VERSION} \
                                bash -c "mysql --version" | awk '{print $3}')
                            echo "fetching docker version: \$fetched_docker_version"
                            if [[ "$PS_RELEASE" == "$fetched_docker_version" ]]; then 
                                echo "Run succesfully for arm"
                            else 
                                echo "Failed for arm"
                            fi
                        '''
                    }
                }
                stage('Run trivy analyzer ARM64') {
                    script{
                        sh """
                            sudo yum install -y curl wget git
                        """
                        installTrivy(method: 'binary', junitTpl: true)
                        sh """
                            /usr/local/bin/trivy image --format template --template @junit.tpl  -o trivy-hight-junit.xml \
                            --timeout 10m0s --ignore-unfixed --exit-code 1 --severity HIGH,CRITICAL ${DOCKER_ACC}/percona-server:${PS_RELEASE}-arm64 || true
                            echo "Ran succesfully for arm"
                        """
                    }
                }
            }
        }
        stepsForParallel['Run for AMD'] = {
            node ( 'docker' ) {
                stage("Docker image version check for AMD") {
                    script {
                         sh '''
                                echo "running the test for AMD" 
                                # disable THP on the host for TokuDB
                                echo "echo never > /sys/kernel/mm/transparent_hugepage/enabled" > disable_thp.sh
                                echo "echo never > /sys/kernel/mm/transparent_hugepage/defrag" >> disable_thp.sh
                                chmod +x disable_thp.sh
                                sudo ./disable_thp.sh
                                # run test
                                export PATH=${PATH}:~/.local/bin
                                sudo yum install -y python3 python3-pip
                                rm -rf package-testing
                                git clone https://github.com/Percona-QA/package-testing.git --depth 1
                                cd package-testing/docker-image-tests/ps
                                pip3 install --user -r requirements.txt
                                export PS_VERSION="${PS_RELEASE}-amd64"
                                export PS_REVISION="${PS_REVISION}"
                                export DOCKER_ACC="${DOCKER_ACC}"
                                echo "printing variables: \$DOCKER_ACC , \$PS_VERSION , \$PS_REVISION "
                                ./run.sh
                            ''' 
                        }
                    } 
                stage ("Docker image version check for amd64") {
                    script{
                        sh '''
                            export PS_VERSION="${PS_RELEASE}-amd64"
                            fetched_docker_version=$(docker run -i --rm -e MYSQL_ROOT_PASSWORD=asdasd ${DOCKER_ACC}/percona-server:${PS_VERSION} \
                                bash -c "mysql --version" | awk '{print $3}')
                            echo "fetching docker version: \$fetched_docker_version"
                            if [[ "$PS_RELEASE" == "$fetched_docker_version" ]]; then 
                                echo "Run succesfully for amd"
                            else 
                                echo "Failed for amd"
                            fi 
                        '''
                    }
                }
                stage ('Run trivy analyzer for AMD') {
                    script {
                        sh """
                            sudo yum install -y curl wget git
                        """
                        installTrivy(method: 'binary', junitTpl: true)
                        sh """
                            /usr/local/bin/trivy image --format template --template @junit.tpl  -o trivy-hight-junit.xml \
                            --timeout 10m0s --ignore-unfixed --exit-code 1 --severity HIGH,CRITICAL ${DOCKER_ACC}/percona-server:${PS_RELEASE}-amd64 || true
                            echo "ran succesfully for amd docker trivy"
                        """        
                    }
                }
            }  
        }
    parallel stepsForParallel
}

@Field def mini_test_error = "False"
def AWS_STASH_PATH
def product_to_test = ''
def install_repo = 'testing'
def action_to_test = 'install'
def check_warnings = 'yes'
def install_mysql_shell = 'no'
def BRANCH_NAME = env.BRANCH ?: "release-8.4.13-14"
def PS_RELEASE = BRANCH_NAME.replaceAll("release-", "")
def PS_VERSION_SHORT_KEY = PS_RELEASE.tokenize('.').take(2).join('.')
def PS_VERSION_SHORT = "PS${PS_VERSION_SHORT_KEY.replace('.', '')}"
def DOCKER_ACC = "perconalab"
product_to_test = (PS_VERSION_SHORT == 'PS84') ? 'ps_84' : 'ps_80'
env.PS_RELEASE = PS_RELEASE
env.PS_VERSION_SHORT_KEY = PS_VERSION_SHORT_KEY
env.PS_VERSION_SHORT = PS_VERSION_SHORT
env.DOCKER_ACC = DOCKER_ACC
env.product_to_test = product_to_test

void notifyBuildSuccess() {
    if (env.FIPSMODE == 'YES') {
        slackNotify("${SLACKNOTIFY}", "#00FF00", "✅ 🔒 [${JOB_NAME}]: PRO -> build finished successfully for ${BRANCH} - [${BUILD_URL}]")
    } else {
        slackNotify("${SLACKNOTIFY}", "#00FF00", "✅ [${JOB_NAME}]: build finished successfully for ${BRANCH} - [${BUILD_URL}]")
    }
}

pipeline {
    agent {
        label params.CLOUD == 'Hetzner' ? 'docker-x64-min' : 'docker-32gb'
    }
    environment {
        INSTALL_MYSQL_SHELL = "${params.install_mysql_shell ?: 'no'}"
        // TokuDB/TokuBackup sources: fixed values, not shown on the job parameter list
        PERCONAFT_REPO    = '0'
        PERCONAFT_BRANCH  = 'Percona-Server-8.0.27-18'
        TOKUBACKUP_REPO   = '0'
        TOKUBACKUP_BRANCH = 'Percona-Server-8.0.27-18'
    }
parameters {
    choice(
         choices: [ 'Hetzner','AWS' ],
         description: 'Cloud infra for build',
         name: 'CLOUD' )
        string(defaultValue: 'https://github.com/percona/percona-server.git', description: 'github repository for build', name: 'GIT_REPO')
        string(defaultValue: 'release-8.4.13-14', description: 'Tag/Branch for percona-server repository', name: 'BRANCH')
        string(defaultValue: '1', description: 'RPM version', name: 'RPM_RELEASE')
        string(defaultValue: '1', description: 'DEB version', name: 'DEB_RELEASE')
        choice(
            choices: 'OFF\nON',
            description: 'The TokuDB storage is no longer supported since 8.0.28',
            name: 'BUILD_TOKUDB_TOKUBACKUP')
        choice(
            choices: 'NO\nYES',
            description: 'Enable fipsmode',
            name: 'FIPSMODE')
        choice(
            choices: 'OFF\nON',
            description: 'Enable SBOM generation',
            name: 'ENABLE_SBOM')
        choice(
            choices: 'testing\nlaboratory\nexperimental\nrelease',
            description: 'Repo component to push packages to',
            name: 'COMPONENT')
        choice(
            choices: '#releases-ci\n#releases',
            description: 'Channel for notifications',
            name: 'SLACKNOTIFY')
        string(defaultValue: 'https://github.com/percona/percona-docker', description: 'Dockerfiles source repository', name: 'REPO_DOCKER')
        string(defaultValue: 'main', description: 'Tag/Branch for the percona-docker repository', name: 'REPO_DOCKER_BRANCH')
        string(
            defaultValue: '',
            description: 'Comma-separated list of build stages to run (e.g. "Oracle Linux 9,Oracle Linux 9 ARM"). Leave empty to run all stages.',
            name: 'BUILD_STAGES')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps ()
    }
    stages {
        stage('Create PS source tarball') {
            agent {
                label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
            }
            steps {
                slackNotify("${SLACKNOTIFY}", "#00FF00", "🚀 [${JOB_NAME}]: starting build for ${BRANCH} - [${BUILD_URL}]")
                cleanUpWS()
                installCli()
                script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("ubuntu:focal", "--get_sources=1 --enable_fipsmode=1")
                            } else {
                                buildStage("ubuntu:focal", "--get_sources=1")
                            }
                       }
                sh '''
                   REPO_UPLOAD_PATH=$(grep "UPLOAD" test/percona-server-8.0.properties | cut -d = -f 2 | sed "s:$:${BUILD_NUMBER}:")
                   AWS_STASH_PATH=$(echo ${REPO_UPLOAD_PATH} | sed  "s:UPLOAD/experimental/::")
                   echo ${REPO_UPLOAD_PATH} > uploadPath
                   echo ${AWS_STASH_PATH} > awsUploadPath
                   cat test/percona-server-8.0.properties
                   cat uploadPath
                   cat awsUploadPath
                '''
                script {
                    AWS_STASH_PATH = sh(returnStdout: true, script: "cat awsUploadPath").trim()
                }
                script {
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
                        sh """
                            if echo "${GIT_REPO}" | grep -q -- '-private'; then
                                wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${BRANCH}
                            else
                                curl -s \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/MYSQL_VERSION -o MYSQL_VERSION
                            fi
                        """
                    }
                    env.MYSQL_VERSION_MAJOR = sh(returnStdout: true, script: "grep '^MYSQL_VERSION_MAJOR=' MYSQL_VERSION | cut -d= -f2").trim()
                    env.MYSQL_VERSION_MINOR = sh(returnStdout: true, script: "grep '^MYSQL_VERSION_MINOR=' MYSQL_VERSION | cut -d= -f2").trim()
                    echo "Detected Percona Server version: ${env.MYSQL_VERSION_MAJOR}.${env.MYSQL_VERSION_MINOR}"
                }
                stash includes: 'uploadPath', name: 'uploadPath'
                stash includes: 'test/percona-server-8.0.properties', name: 'properties'
                pushArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                uploadTarballfromAWS(params.CLOUD, "source_tarball/", AWS_STASH_PATH, 'source')
            }
        } 
        stage('Build PS generic source packages') {
            parallel {
                stage('Build PS generic source rpm') {
                    agent {
                        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
                    }
                    steps {
                        cleanUpWS()
                        installCli()
                        unstash 'properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("oraclelinux:8", "--build_src_rpm=1 --enable_fipsmode=1")
                            } else {
                                buildStage("oraclelinux:8", "--build_src_rpm=1")
                            }
                        }

                        pushArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                        uploadRPMfromAWS(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    }
                }
                stage('Build PS generic source deb') {
                    agent {
                        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
                    }
                    steps {
                        cleanUpWS()
                        installCli()
                        unstash 'properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("ubuntu:focal", "--build_source_deb=1 --enable_fipsmode=1")
                            } else {
                                buildStage("ubuntu:focal", "--build_source_deb=1")
                            }
                        }

                        pushArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                        uploadDEBfromAWS(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                    }
                }
            }  //parallel
        } // stage
        stage('Build PS RPMs/DEBs/Binary tarballs') {
            steps {
                script {
                    // Do not fail the whole pipeline if one of the parallel build steps fails:
                    // the remaining steps still finish, this stage is marked as failed,
                    // the build is marked as UNSTABLE and the next stages continue
                    catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
                        psBuildMatrix(
                            cloud: params.CLOUD,
                            awsStashPath: AWS_STASH_PATH,
                            fipsMode: env.FIPSMODE,
                            onlyStages: params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                        )
                    }
                }
            }
        }
        stage('Upload packages and tarballs from S3') {
            agent {
                label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
            }
            steps {
                cleanUpWS()
                installCli()
                unstash 'properties'

                script {
                    def rpmStages = [
                        'Oracle Linux 8', 'Centos 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
                        'Oracle Linux 10', 'Oracle Linux 10 ARM', 'Amazon Linux 2023', 'Amazon Linux 2023 ARM'
                    ]
                    def requestedStages = params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                    if (!requestedStages || requestedStages.any { rpmStages.contains(it) }) {
                        uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    }
                }
                script {
                    def debStages = [
                        'Ubuntu Jammy(22.04)', 'Ubuntu Noble(24.04)', 'Ubuntu Resolute(26.04)',
                        'Debian Bullseye(11)', 'Debian Bookworm(12)', 'Debian Trixie(13)',
                        'Ubuntu Jammy(22.04) ARM', 'Ubuntu Noble(24.04) ARM', 'Ubuntu Resolute(26.04) ARM',
                        'Debian Bullseye(11) ARM', 'Debian Bookworm(12) ARM', 'Debian Trixie(13) ARM'
                    ]
                    def requestedStages = params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                    if (!requestedStages || requestedStages.any { debStages.contains(it) }) {
                        uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                    }
                }
                script {
                    def tarballStages = [
                        'Oracle Linux 8 binary tarball', 'Oracle Linux 8 debug tarball',
                        'Oracle Linux 9 tarball', 'Oracle Linux 9 debug tarball', 'Oracle Linux 9 tarball ARM',
                        'Ubuntu Jammy(22.04) tarball', 'Ubuntu Jammy(22.04) debug tarball', 'Ubuntu Jammy(22.04) tarball ARM'
                    ]
                    def requestedStages = params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                    if (!requestedStages || requestedStages.any { tarballStages.contains(it) }) {
                        uploadTarballfromAWS(params.CLOUD, "tarball/", AWS_STASH_PATH, 'binary')
                    }
                }
            }
        }

        stage('Sign packages') {
            steps {
                script {
                    def rpmStages = [
                        'Oracle Linux 8', 'Centos 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
                        'Oracle Linux 10', 'Oracle Linux 10 ARM', 'Amazon Linux 2023', 'Amazon Linux 2023 ARM'
                    ]
                    def debStages = [
                        'Ubuntu Jammy(22.04)', 'Ubuntu Noble(24.04)', 'Ubuntu Resolute(26.04)',
                        'Debian Bullseye(11)', 'Debian Bookworm(12)', 'Debian Trixie(13)',
                        'Ubuntu Jammy(22.04) ARM', 'Ubuntu Noble(24.04) ARM', 'Ubuntu Resolute(26.04) ARM',
                        'Debian Bullseye(11) ARM', 'Debian Bookworm(12) ARM', 'Debian Trixie(13) ARM'
                    ]
                    def requestedStages = params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                    if (!requestedStages || requestedStages.any { rpmStages.contains(it) }) {
                        signRPM()
                    }
                    if (!requestedStages || requestedStages.any { debStages.contains(it) }) {
                        signDEB()
                    }
                }
            }
        }
        stage('Push to public repository') {
            steps {
                unstash 'properties'
                script {
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
                        sh """
                            if echo "${GIT_REPO}" | grep -q -- '-private'; then
                                wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${BRANCH}
                            else
                                curl -s \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/MYSQL_VERSION -o MYSQL_VERSION
                            fi
                        """
                    }
                    MYSQL_VERSION_MINOR = sh(returnStdout: true, script: ''' cat MYSQL_VERSION | grep MYSQL_VERSION_MINOR | awk -F= '{print $2}' ''').trim()
                    PS_MAJOR_RELEASE = sh(returnStdout: true, script: ''' echo ${BRANCH} | sed "s/release-//g" | sed "s/\\.//g" | awk '{print substr($0, 0, 2)}' ''').trim()
                    // sync packages
                    if ("${MYSQL_VERSION_MINOR}" == "0") {
                        if (env.FIPSMODE == 'YES') {
                            sync2PrivateProdAutoBuild(params.CLOUD, "ps-80-pro", COMPONENT)
                        } else {
                            sync2ProdAutoBuild(params.CLOUD, "ps-80", COMPONENT)
                        }
                    } else {
                        if (env.FIPSMODE == 'YES') {
                            if ("${MYSQL_VERSION_MINOR}" == "4") {
                                sync2PrivateProdAutoBuild(params.CLOUD, "ps-84-pro", COMPONENT)
                            } else {
                                sync2PrivateProdAutoBuild(params.CLOUD, "ps-8x-innovation-pro", COMPONENT)
                            }
                        } else {
                            if ("${MYSQL_VERSION_MINOR}" == "4") {
                                sync2ProdAutoBuild(params.CLOUD, "ps-84-lts", COMPONENT)
                            } else {
                                sync2ProdAutoBuild(params.CLOUD, "ps-8x-innovation", COMPONENT)
                            }
                        }
                    }
                }
            }
        }
        stage('Push Tarballs to TESTING download area') {
            when {
                expression { !params.BUILD_STAGES || params.BUILD_STAGES.split(',').any { it.trim().toLowerCase().contains('tarball') } }
            }
            steps {
                script {
                    try {
                        if (env.FIPSMODE == 'YES') {
                            uploadTarballToDownloadsTesting(params.CLOUD, "ps-gated", "${BRANCH}")
                        } else {
                            uploadTarballToDownloadsTesting(params.CLOUD, "ps", "${BRANCH}")
                        }
                    }
                    catch (err) {
                        echo "Caught: ${err}"
                        currentBuild.result = 'UNSTABLE'
                    }
                }
            }
        }
        stage('Build docker containers') {
            when {
                expression { env.FIPSMODE == 'NO' }
            }
            agent {
                label 'launcher-x64'
            }
            steps {
                sleep time: 20, unit: 'MINUTES'
                script {
                    build job: 'hetzner-ps8.0-docker-build',
                          parameters: [
                              string(name: 'CLOUD', value: 'Hetzner'),
                              string(name: 'ORGANIZATION', value: 'perconalab'),
                              string(name: 'REPO_DOCKER', value: "${REPO_DOCKER}"),
                              string(name: 'REPO_DOCKER_BRANCH', value: "${REPO_DOCKER_BRANCH}"),
                              string(name: 'BRANCH', value: "${BRANCH}"),
                              string(name: 'RPM_RELEASE', value: '1'),
                              string(name: 'FIPSMODE', value: 'NO'),
                              string(name: 'COMPONENT', value: "${COMPONENT}"),
                              booleanParam(name: 'RUN_FAST', value: true)
                          ],
                          wait: false
                }
            }
        } 
    } 
    post {
        success {
            script {
                notifyBuildSuccess()
                unstash 'properties'
                // Extract PS_REVISION from properties file
                def PS_REVISION = ''
                if (fileExists('test/percona-server-8.0.properties')) {
                    PS_REVISION = sh(returnStdout: true, script: "grep REVISION test/percona-server-8.0.properties | awk -F '=' '{ print\$2 }'").trim()
                    echo "PS_REVISION extracted: ${PS_REVISION}"
                    env.PS_REVISION = PS_REVISION
                } else {
                    error "Properties file not found: test/percona-server-8.0.properties"
                }
                if (params.BRANCH.startsWith('release-')) MinitestPostSucess(
                    product_to_test: product_to_test,
                    PS_RELEASE: PS_RELEASE,
                    PS_VERSION_SHORT: PS_VERSION_SHORT,
                    PS_VERSION_SHORT_KEY: PS_VERSION_SHORT_KEY,
                    // Debian 11 packages exist for 8.0 only
                    minitestNodes: env.MYSQL_VERSION_MINOR == '0' ? minitestNodes : minitestNodes - 'min-bullseye-x64',
                    SLACKNOTIFY: SLACKNOTIFY,
                    BRANCH: BRANCH,
                    DOCKER_ACC: DOCKER_ACC,
                    packageTestsClosure: { nodes -> package_tests_ps80(nodes) },
                    dockerTestClosure: { -> docker_test() }
                )
            }
        }

        failure {
            deleteDir()
        }

        always {
            sh 'sudo rm -rf ./*'
            script {
                if (env.FIPSMODE == 'YES') {
                    currentBuild.description = "Pro -> Build on ${BRANCH}"
                } else {
                    currentBuild.description = "Build on ${BRANCH}"
                }
            }
            deleteDir()
        }
    }
}
