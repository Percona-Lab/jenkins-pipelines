/* groovylint-disable DuplicateStringLiteral, GStringExpressionWithinString, LineLength */
library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/adivinho/jenkins-pipelines.git'
]) _

import groovy.transform.Field

void installCli(String PLATFORM) {
    sh """
        if [ \${CLOUD} = "AWS" ]; then
            free -h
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
                sudo yum -y install unzip
            fi
            curl https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip -o awscliv2.zip
            unzip awscliv2.zip
            sudo ./aws/install || true
       fi
    """
}

void buildStage(String DOCKER_OS, String STAGE_PARAM) {
    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
        sh """
            set -o xtrace
            mkdir -p test
            # GIT_REPO can be either a public (percona-server) or a private (percona-server-private) repository
            if echo "${GIT_REPO}" | grep -q -- '-private'; then
                wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O ps_builder.sh \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/build-ps/percona-server-9.0_builder.sh?ref=${BRANCH}
                # Private repository: clone with the token into the percona-server directory expected by the builder
                sed -i "s|git clone --depth 1 --branch \\\$BRANCH \\\"\\\$REPO\\\"|git clone --depth 1 --branch \\\$BRANCH \$(echo ${GIT_REPO}| sed -re 's|github.com|${TOKEN}@github.com|') percona-server|g" ps_builder.sh
                grep "git clone" ps_builder.sh
            else
                wget \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/build-ps/percona-server-9.0_builder.sh -O ps_builder.sh || curl \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/build-ps/percona-server-9.0_builder.sh -o ps_builder.sh
            fi
            # Use the GitHub mirror instead of git.savannah.gnu.org
            sed -i 's|git.savannah.gnu.org/git|github.com/cgitmirror|g' ps_builder.sh
            grep -n 'github.com/cgitmirror' ps_builder.sh || true
            # Rename *.ddeb debug packages to *.deb right before they are copied to the deb folders
            sed -i 's#^\\( *\\)cp \\\$WORKDIR/\\*\\.deb \\\$WORKDIR/deb\$#\\1for ddeb in \$WORKDIR/*.ddeb; do\\n\\1    [ -e "\${ddeb}" ] || continue\\n\\1    mv -v "\${ddeb}" "\${ddeb%.ddeb}.deb"\\n\\1done\\n&#' ps_builder.sh
            grep -n -B1 -A5 'for ddeb in' ps_builder.sh || true
            export build_dir=\$(pwd -P)
            if [ "$DOCKER_OS" = "none" ]; then
                set -o xtrace
                cd \${build_dir}
                if [ -f ./test/percona-server-9.0.properties ]; then
                    . ./test/percona-server-9.0.properties
                fi
                sudo bash -x ./ps_builder.sh --builddir=\${build_dir}/test --install_deps=1
                SBOM_PARAM=""
                if [ "${ENABLE_SBOM}" = "ON" ]; then SBOM_PARAM="--sbom=1"; fi
                bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}
            else
                SBOM_PARAM=""
                if [ "${ENABLE_SBOM}" = "ON" ]; then SBOM_PARAM="--sbom=1"; fi
                docker run -u root --shm-size=16g --cap-add=SYS_NICE -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
                    set -o xtrace
                    cd \${build_dir}
                    if [ -f ./test/percona-server-9.0.properties ]; then
                        . ./test/percona-server-9.0.properties
                    fi
                    bash -x ./ps_builder.sh --builddir=\${build_dir}/test --install_deps=1
                    bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}"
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
    def aptNodes = ['min-bullseye-x64', 'min-bookworm-x64', 'min-focal-x64', 'min-jammy-x64', 'min-noble-x64', 'min-resolute-x64']
    def yumNodes = ['min-ol-8-x64', 'min-centos-7-x64', 'min-ol-9-x64', 'min-amazon-2-x64']
    try{
        if (aptNodes.contains(nodeName)) {
            if(nodeName == "min-bullseye-x64" || nodeName == "min-bookworm-x64"){            
                sh '''
                    sudo apt-get update
                    sudo apt-get install -y ansible git wget
                '''
            }else if(nodeName == "min-focal-x64" || nodeName == "min-jammy-x64" || nodeName == "min-noble-x64" || nodeName == "min-resolute-x64"){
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
            export client_to_test="ps90"
            export check_warning="\${check_warnings}"
            export install_mysql_shell="\${install_mysql_shell}"
            ansible-playbook \
            --connection=local \
            --inventory 127.0.0.1, \
            --limit 127.0.0.1 \
            ${playbook_path}
        """
    } catch (Exception e) {
        slackNotify("${SLACKNOTIFY}", "#FF0000", "❌ [${JOB_NAME}]: Mini Package Testing for ${nodeName} at ${BRANCH}  FAILED !!!")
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
                       "min-resolute-x64",
                       "min-ol-9-x64"     ]

def package_tests_ps90(def nodes) {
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
        string(defaultValue: 'https://github.com/percona/percona-server.git', description: 'github repository for build', name: 'GIT_REPO')
        string(defaultValue: 'release-9.7.0-1', description: 'Tag/Branch for percona-server repository', name: 'BRANCH')
        string(defaultValue: '1', description: 'RPM version', name: 'RPM_RELEASE')
        string(defaultValue: '1', description: 'DEB version', name: 'DEB_RELEASE')
        choice(
            choices: 'NO\nYES',
            description: 'Enable fipsmode',
            name: 'FIPSMODE')
        choice(
            choices: 'ON\nOFF',
            description: 'Enable SBOM generation',
            name: 'ENABLE_SBOM')
        choice(
            choices: 'NO\nYES',
            description: 'Experimental packages only',
            name: 'EXPERIMENTALMODE')
        choice(
            choices: 'testing\nexperimental\nlabaratory\nrelease',
            description: 'Repo component to push packages to',
            name: 'COMPONENT')
        choice(
            choices: '#releases-ci\n#releases',
            description: 'Channel for notifications',
            name: 'SLACKNOTIFY')
        string(defaultValue: 'https://github.com/percona/percona-docker', description: 'Dockerfiles source repository', name: 'REPO_DOCKER')
        string(defaultValue: 'main', description: 'Tag/Branch for the percona-docker repository', name: 'REPO_DOCKER_BRANCH')
        choice(
            choices: 'NO\nYES',
            description: 'If YES, abort the whole build as soon as any parallel step is aborted or canceled',
            name: 'FAIL_FAST')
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
                installCli("rpm")
                buildStage("ubuntu:jammy", "--get_sources=1")
                sh '''
                   REPO_UPLOAD_PATH=$(grep "UPLOAD" test/percona-server-9.0.properties | cut -d = -f 2 | sed "s:$:${BUILD_NUMBER}:")
                   AWS_STASH_PATH=$(echo ${REPO_UPLOAD_PATH} | sed  "s:UPLOAD/experimental/::")
                   echo ${REPO_UPLOAD_PATH} > uploadPath
                   echo ${AWS_STASH_PATH} > awsUploadPath
                   cat test/percona-server-9.0.properties
                   cat uploadPath
                   cat awsUploadPath
                '''
                script {
                    AWS_STASH_PATH = sh(returnStdout: true, script: "cat awsUploadPath").trim()
                }
                stash includes: 'uploadPath', name: 'uploadPath'
                stash includes: 'test/percona-server-9.0.properties', name: 'properties'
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
                        installCli("rpm")
                        unstash 'properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("centos:7", "--build_src_rpm=1 --enable_fipsmode=1")
                            } else {
                                buildStage("centos:7", "--build_src_rpm=1")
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
                        installCli("rpm")
                        unstash 'properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("ubuntu:jammy", "--build_source_deb=1 --enable_fipsmode=1")
                            } else {
                                buildStage("ubuntu:jammy", "--build_source_deb=1")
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
                    def buildMatrix = {
                        ps90BuildMatrix(
                            cloud: params.CLOUD,
                            awsStashPath: AWS_STASH_PATH,
                            fipsMode: env.FIPSMODE,
                            experimentalMode: env.EXPERIMENTALMODE,
                            onlyStages: params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : [],
                            failFast: params.FAIL_FAST
                        )
                    }
                    if (params.FAIL_FAST == 'YES') {
                        buildMatrix()
                    } else {
                        // Do not fail the whole pipeline if one of the parallel build steps fails:
                        // the remaining steps still finish, this stage is marked as failed,
                        // the build is marked as UNSTABLE and the next stages continue
                        catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
                            buildMatrix()
                        }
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
                installCli("rpm")
                unstash 'properties'

                script {
                    def rpmStages = [
                        'Oracle Linux 8', 'Oracle Linux 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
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
                        'Debian Bookworm(12)', 'Debian Trixie(13)',
                        'Ubuntu Jammy(22.04) ARM', 'Ubuntu Noble(24.04) ARM', 'Ubuntu Resolute(26.04) ARM',
                        'Debian Bookworm(12) ARM', 'Debian Trixie(13) ARM'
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
                    if (env.EXPERIMENTALMODE == 'NO' && (!requestedStages || requestedStages.any { tarballStages.contains(it) })) {
                        uploadTarballfromAWS(params.CLOUD, "tarball/", AWS_STASH_PATH, 'binary')
                    }
                }
            }
        }
        stage('Sign packages') {
            steps {
                script {
                    def rpmStages = [
                        'Oracle Linux 8', 'Oracle Linux 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
                        'Oracle Linux 10', 'Oracle Linux 10 ARM', 'Amazon Linux 2023', 'Amazon Linux 2023 ARM'
                    ]
                    def debStages = [
                        'Ubuntu Jammy(22.04)', 'Ubuntu Noble(24.04)', 'Ubuntu Resolute(26.04)',
                        'Debian Bookworm(12)', 'Debian Trixie(13)',
                        'Ubuntu Jammy(22.04) ARM', 'Ubuntu Noble(24.04) ARM', 'Ubuntu Resolute(26.04) ARM',
                        'Debian Bookworm(12) ARM', 'Debian Trixie(13) ARM'
                    ]
                    def requestedStages = params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                    if (env.EXPERIMENTALMODE == 'NO' && (!requestedStages || requestedStages.any { rpmStages.contains(it) })) {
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
                    MYSQL_VERSION_MAJOR = BRANCH.replaceAll(/^release-/, '').tokenize('.')[0]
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
                    echo "MYSQL_VERSION_MAJOR=${MYSQL_VERSION_MAJOR}, MYSQL_VERSION_MINOR=${MYSQL_VERSION_MINOR}"
                    // sync packages
                    if ("${MYSQL_VERSION_MAJOR}" == "26") {
                        sync2ProdAutoBuild(params.CLOUD, "ps-26x-innovation", COMPONENT)
                    } else if (env.FIPSMODE == 'YES') {
                        if ("${MYSQL_VERSION_MINOR}" == "7") {
                            sync2PrivateProdAutoBuild(params.CLOUD, "ps-97-pro", COMPONENT)
                        } else {
                            sync2PrivateProdAutoBuild(params.CLOUD, "ps-9x-innovation-pro", COMPONENT)
                        }
                    } else {
                        if ("${MYSQL_VERSION_MINOR}" == "7") {
                            sync2ProdAutoBuild(params.CLOUD, "ps-97-lts", COMPONENT)
                        } else {
                            sync2ProdAutoBuild(params.CLOUD, "ps-9x-innovation", COMPONENT)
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
            // Skipped in experimental mode: the RPMs the docker images are built from are not published
            when {
                beforeAgent true
                expression { env.EXPERIMENTALMODE != 'YES' }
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
                if (env.FIPSMODE == 'YES') {
                    slackNotify("${SLACKNOTIFY}", "#00FF00", "✅ [${JOB_NAME}]: PRO build has been finished successfully for ${BRANCH} - [${BUILD_URL}]")
                } else {
                    slackNotify("${SLACKNOTIFY}", "#00FF00", "✅ [${JOB_NAME}]: build has been finished successfully for ${BRANCH} - [${BUILD_URL}]")
                }
            }
            slackNotify("${SLACKNOTIFY}", "#00FF00", "🧪 [${JOB_NAME}]: Triggering Builds for Package Testing for ${BRANCH} - [${BUILD_URL}]")
            unstash 'properties'
            script {
                currentBuild.description = "Built on ${BRANCH}; path to packages: ${COMPONENT}/${AWS_STASH_PATH}"
            }
            deleteDir()
        }
        failure {
            slackNotify("${SLACKNOTIFY}", "#FF0000", "❌ [${JOB_NAME}]: build failed for ${BRANCH} - [${BUILD_URL}]")
            script {
                currentBuild.description = "Built on ${BRANCH}"
            }
            deleteDir()
        }
        unstable {
            slackNotify("${SLACKNOTIFY}", "#FFFF00", "⚠️ [${JOB_NAME}]: build finished with warnings (unstable) for ${BRANCH} - [${BUILD_URL}]")
            script {
                currentBuild.description = "Built on ${BRANCH}"
            }
            deleteDir()
        }
        aborted {
            slackNotify("${SLACKNOTIFY}", "#FF0000", "🛑 [${JOB_NAME}]: build aborted for ${BRANCH} - [${BUILD_URL}]")
            script {
                currentBuild.description = "Built on ${BRANCH}"
            }
            deleteDir()
        }
        always {
            sh '''
                sudo rm -rf ./*
            '''
            deleteDir()
        }
    }
}
