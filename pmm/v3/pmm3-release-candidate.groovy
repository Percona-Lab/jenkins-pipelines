library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

library changelog: false, identifier: 'v3lib@master', retriever: modernSCM(
  scm: [$class: 'GitSCMSource', remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'],
  libraryPath: 'pmm/v3/'
)

def pmm_submodules() {
    return [
        "pmm",
        "grafana",
        "mysqld_exporter",
        "node_exporter",
        "postgres_exporter",
        "proxysql_exporter",
        "rds_exporter",
        "azure_metrics_exporter",
        "pmm-dump"
        // percona-toolkit is excluded: it tracks a shared, long-lived branch of its
        // own (e.g. pmm-3.9.0) rather than a per-RC branch, so the RC pipeline must
        // not create/delete branches for it.
    ]
}

void deleteReleaseBranches(String VERSION) {

    pmm_submodules().each { submodule ->
        println "Deleting Release branch for : $submodule"
        deleteBranch(submodule, 'pmm-' + VERSION)
    }
    withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
        sh '''
            set -o errexit
            set -o xtrace

            # Configure git to push using ssh
            export GIT_SSH_COMMAND="/usr/bin/ssh -i ${SSHKEY} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"

            git push origin --delete ${RELEASE_BRANCH}
        '''
    }
}

void setupReleaseBranches(String VERSION) {
    git branch: SUBMODULES_GIT_BRANCH, credentialsId: 'GitHub SSH Key', poll: false, url: 'git@github.com:Percona-Lab/pmm-submodules'
    sh '''
        git config --global user.email "noreply@percona.com"
        git config --global user.name "PMM Jenkins"

        git branch ${RELEASE_BRANCH}
        git checkout ${RELEASE_BRANCH}
    '''
    pmm_submodules().each { submodule ->
        println "Preparing Release branch for Submodule: $submodule"
        createBranch(submodule, 'pmm-' + VERSION)
    }
    withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
        sh '''
            set -o errexit
            set -o xtrace

            # Configure git to push using ssh
            export GIT_SSH_COMMAND="/usr/bin/ssh -i ${SSHKEY} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"

            git commit -a -m "Prepare Release Branch Submodules"
            git branch
            git push --set-upstream origin ${RELEASE_BRANCH}
        '''
    }
}

void createBranch(String SUBMODULE, String BRANCH) {
    withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
        sh '''
            set -o errexit
            set -o xtrace

            # Configure git to push using ssh
            export GIT_SSH_COMMAND="/usr/bin/ssh -i ${SSHKEY} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
            export SUBMODULE=''' + SUBMODULE + '''
            export BRANCH=''' + BRANCH + '''
            export submodule_url=\$(git config --file=.gitmodules submodule.${SUBMODULE}.url)
            export submodule_branch=\$(git config --file=.gitmodules submodule.${SUBMODULE}.branch)
            export ssh_submodule_url=\$(echo $submodule_url | sed "s^https://github.com/^git@github.com:^g")
            git config --file=.gitmodules submodule.${SUBMODULE}.branch ${BRANCH}
            cd /tmp/
            export submodule_branch_exist=\$(git ls-remote --heads ${submodule_url} ${BRANCH} | wc -l)
            if [[ ${submodule_branch_exist} != 1 ]]; then
                git clone --branch ${submodule_branch} ${ssh_submodule_url}
                cd ${SUBMODULE}
                git branch ${BRANCH}
                git checkout ${BRANCH}
                git push --set-upstream origin ${BRANCH}
            fi
        '''
    }
}

void deleteBranch(String SUBMODULE, String BRANCH) {
    withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
        sh '''
            set -o errexit
            set -o xtrace

            # Configure git to push using ssh
            export GIT_SSH_COMMAND="/usr/bin/ssh -i ${SSHKEY} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
            export SUBMODULE=''' + SUBMODULE + '''
            export BRANCH=''' + BRANCH + '''
            export submodule_url=$(git config --file=.gitmodules submodule.${SUBMODULE}.url)
            export submodule_branch=\$(git config --file=.gitmodules submodule.${SUBMODULE}.branch)
            export ssh_submodule_url=\$(echo $submodule_url | sed "s^https://github.com/^git@github.com:^g")
            cd /tmp/
            export submodule_branch_exist=\$(git ls-remote --heads ${submodule_url} ${submodule_branch} | wc -l)
            if [[ ${submodule_branch_exist} != 0 ]]; then
                git clone --branch ${submodule_branch} ${ssh_submodule_url}
                cd ${SUBMODULE}
                git push origin --delete ${submodule_branch}
            fi
        '''
    }
}

String DEFAULT_BRANCH = 'main'

pipeline {
    agent {
        label 'agent-amd64-ondemand'
    }
    parameters {
        string(
            defaultValue: DEFAULT_BRANCH,
            description: 'Prepare Submodules from pmm-submodules branch',
            name: 'SUBMODULES_GIT_BRANCH'
        )
        choice(
            choices: ['no', 'yes'],
            description: 'Recreate Release branches, Option to be used only to recreate release branches',
            name: 'REMOVE_RELEASE_BRANCH'
        )
        string(
            defaultValue: '#pmm-internal',
            description: 'Slack channel to send notifications to',
            name: 'NOTIFICATION_CHANNEL'
        )
    }
    options {
        buildDiscarder(logRotator(numToKeepStr: '30'))
        skipStagesAfterUnstable()
    }
    stages {
        stage('Update API descriptors') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == 'no' }
            }
            steps {
                script {
                    env.TARGET_BRANCH = params.SUBMODULES_GIT_BRANCH

                    git branch: env.TARGET_BRANCH, credentialsId: 'GitHub SSH Key', poll: false, url: 'git@github.com:percona/pmm'

                    withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
                        sh '''
                            set -ex

                            # Configure git to push using ssh
                            git config --global user.email "noreply@percona.com"
                            git config --global user.name "PMM Jenkins"
                            export GIT_SSH_COMMAND="/usr/bin/ssh -i ${SSHKEY} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"

                            docker run --rm -v $PWD/.:/pmm public.ecr.aws/e7j3v3n0/rpmbuild:3 sh -c '
                                cd /pmm
                                make init
                                make -C api descriptors
                            '

                            API_DESCRIPTOR=$(git diff --text | grep -q 'descriptor\\.bin' && echo "CHANGED" || echo "NOT_CHANGED")
                            if [[ $API_DESCRIPTOR == "CHANGED" ]]; then
                                git commit -a -m "chore(rc): update descriptors"
                                git show
                                git push origin ${TARGET_BRANCH}
                            fi
                            echo "${API_DESCRIPTOR}" > descriptor_status.txt
                        '''
                    }

                    env.API_DESCRIPTOR = sh(script: 'cat descriptor_status.txt', returnStdout: true).trim()

                    deleteDir()
                }
            }
        }
        stage('Rewind Submodules') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == 'no' && params.SUBMODULES_GIT_BRANCH == DEFAULT_BRANCH && env.API_DESCRIPTOR == 'CHANGED' }
            }
            steps {
                build job: 'pmm3-submodules-rewind', propagate: false, wait: true
            }
        }
        stage('Get version') {
            steps {
                script {
                    git branch: env.SUBMODULES_GIT_BRANCH,
                        credentialsId: 'GitHub SSH Key',
                        poll: false,
                        url: 'git@github.com:Percona-Lab/pmm-submodules'
                    env.VERSION = sh(returnStdout: true, script: "cat VERSION").trim()
                    env.RELEASE_BRANCH = 'pmm-' + VERSION
                }
            }
        }
        stage('Remove Release branches for submodules') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == "yes" && env.SUBMODULES_GIT_BRANCH != DEFAULT_BRANCH }
            }
            steps {
                deleteReleaseBranches(env.SUBMODULES_GIT_BRANCH)
                script {
                    currentBuild.description = "Release branches were deleted: ${env.SUBMODULES_GIT_BRANCH}"
                    currentBuild.result = 'UNSTABLE'
                }
            }
        }
        stage('Check if Release Branch Exists') {
            steps {
                deleteDir()
                script {
                    currentBuild.description = "$VERSION"
                    slackSend botUser: true,
                        channel: env.NOTIFICATION_CHANNEL,
                        color: '#0000FF',
                        message: "[${JOB_NAME}]: New PMM ${VERSION} RC build has started. \nYou can check progress at: ${BUILD_URL}"
                    env.EXIST = sh (
                        script: 'git ls-remote --heads https://github.com/Percona-Lab/pmm-submodules pmm-\${VERSION} | wc -l',
                        returnStdout: true
                    ).trim()
                }
            }
        }
        stage('Prepare release notes') {
            when {
                expression { env.EXIST.toInteger() == 0 && env.REMOVE_RELEASE_BRANCH == 'no' && params.SUBMODULES_GIT_BRANCH == DEFAULT_BRANCH }
            }
            steps {
                // Turns release-notes/next.md into ${VERSION}.md on main, so the release branch is cut with it.
                dir('release-notes') {
                    git branch: 'main', credentialsId: 'GitHub SSH Key', poll: false, url: 'git@github.com:percona/pmm'
                    withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
                        sh '''
                            set -ex
                            export GIT_SSH_COMMAND="/usr/bin/ssh -i ${SSHKEY} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
                            git config user.email "noreply@percona.com"
                            git config user.name "PMM Jenkins"
                            notes=documentation/docs/release-notes
                            # A rerun after a dry run finds the page already there.
                            if [ ! -f "${notes}/${VERSION}.md" ]; then
                                sed "s/{{VERSION}}/${VERSION}/g" "${notes}/next.md" > "${notes}/${VERSION}.md"
                                cp documentation/resources/release-notes-template.md "${notes}/next.md"
                                sed -i "/^# Release notes$/a - [Percona Monitoring and Management ${VERSION}](${VERSION}.md)" "${notes}/index.md"
                                awk -v v="${VERSION}" '{ print } index($0, "- Release notes index: release-notes/index.md") { print sprintf("      - %cPMM %s%c: release-notes/%s.md", 34, v, 34, v) }' \
                                    documentation/mkdocs-base.yml > mkdocs-base.yml.new
                                mv mkdocs-base.yml.new documentation/mkdocs-base.yml
                                git add documentation
                                git commit -m "chore(rc): PMM ${VERSION} release notes"
                                git push origin main
                            elif ! cmp -s "${notes}/next.md" documentation/resources/release-notes-template.md; then
                                # The cut takes all of main, so entries merged since the first cut ship in this one.
                                echo "${VERSION}.md exists but next.md has entries: this cut ships them, move them to ${VERSION}.md"
                                exit 1
                            fi
                        '''
                    }
                    deleteDir()
                }
            }
        }
        stage('Create Release branches') {
            when {
                expression { env.EXIST.toInteger() == 0 }
            }
            steps {
                setupReleaseBranches(VERSION)
            }
        }
        stage('Rewind Release Submodule') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == "no"}
            }
            steps {
                script {
                    def rewindSubmodule = build job: 'pmm3-rewind-submodules-fb', propagate: false, parameters: [
                        string(name: 'GIT_BRANCH', value: RELEASE_BRANCH)
                    ]
                }
            }
        }
        stage('Start PMM Extensions RC') {
            when {
                // An RC built from a test branch is not a release candidate of Extensions.
                expression { env.REMOVE_RELEASE_BRANCH == 'no' && (params.SUBMODULES_GIT_BRANCH == DEFAULT_BRANCH || params.SUBMODULES_GIT_BRANCH == env.RELEASE_BRANCH) }
            }
            steps {
                script {
                    env.EXTENSIONS_RC = startExtensionsRelease('rc', env.VERSION)
                    echo "PMM Extensions: ${env.EXTENSIONS_RC}"
                }
            }
        }
        stage('Run Server & Client RC Autobuilds') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == "no"}
            }
            parallel {
                stage('Start PMM3 Server Autobuild') {
                    steps {
                        script {
                            def pmmServer = build job: 'pmm3-server-autobuild', parameters: [
                                string(name: 'GIT_BRANCH', value: RELEASE_BRANCH),
                                string(name: 'DESTINATION', value: 'testing'),
                                booleanParam(name: 'USE_ONDEMAND', value: true)
                            ]
                            env.PMM_SERVER_IMAGE = pmmServer.buildVariables.TIMESTAMP_TAG
                        }
                    }
                }
                stage('Start PMM3 Client Autobuild') {
                    steps {
                        script {
                            def pmmClient = build job: 'pmm3-client-autobuild', parameters: [
                                string(name: 'GIT_BRANCH', value: RELEASE_BRANCH),
                                string(name: 'DESTINATION', value: 'testing'),
                                booleanParam(name: 'USE_ONDEMAND', value: true)
                            ]
                            env.TARBALL_AMD64_URL = pmmClient.buildVariables.TARBALL_AMD64_URL
                            env.TARBALL_ARM64_URL = pmmClient.buildVariables.TARBALL_ARM64_URL

                            env.TARBALL_AMD64_DYNAMIC_OL8_URL = pmmClient.buildVariables.TARBALL_AMD64_DYNAMIC_OL8_URL
                            env.TARBALL_AMD64_DYNAMIC_OL9_URL = pmmClient.buildVariables.TARBALL_AMD64_DYNAMIC_OL9_URL
                        }
                    }
                }
            }
        }
        stage('Start AMI RC Build') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == "no"}
            }
            steps {
                script {
                    def pmmAMI = build job: 'pmm3-ami', parameters: [
                        string(name: 'PMM_BRANCH', value: "pmm-${VERSION}"),
                        string(name: 'PMM_SERVER_IMAGE', value: "docker.io/${PMM_SERVER_IMAGE}"),
                        string(name: 'RELEASE_CANDIDATE', value: "yes"),
                        booleanParam(name: 'USE_ONDEMAND', value: true)
                    ]
                    env.AMI_ID = pmmAMI.buildVariables.AMI_ID
                }
            }
        }
        stage('Scan image for vulnerabilities') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == "no"}
            }
            steps {
                script {
                    def imageScan = build job: 'pmm3-image-scanning', propagate: false, parameters: [
                        string(name: 'PMM_CLIENT_IMAGE', value: "perconalab/pmm-client:${VERSION}-rc"),
                        string(name: 'PMM_SERVER_IMAGE', value: "perconalab/pmm-server:${VERSION}-rc"),
                        booleanParam(name: 'USE_ONDEMAND', value: true),
                        booleanParam(name: 'REQUIRE_MULTIARCH', value: true)
                    ]

                    env.SCAN_REPORT_URL = ""
                    if (imageScan.result == 'SUCCESS') {
                        // Copy Trivy reports for both server and client
                        copyArtifacts filter: 'trivy-*-report-*.*', projectName: 'pmm3-image-scanning'
                        sh '''
                            for report in trivy-*-report-*.*; do
                                [ -e "${report}" ] || continue
                                mv "${report}" "${report%.*}-${VERSION}-rc.${report##*.}"
                            done
                        '''
                        archiveArtifacts artifacts: "trivy-*-report-*-${VERSION}-rc.*"
                        env.SCAN_REPORT_URL = "${BUILD_URL}artifact/"
                    }
                }
            }
        }
        stage('Queue RC tests') {
            when {
                expression { env.REMOVE_RELEASE_BRANCH == 'no' }
            }
            steps {
                script {
                    try {
                        build job: 'pmm3-nightly-orchestrator', wait: false, propagate: false, parameters: [
                                string(name: 'DOCKER_VERSION', value: "perconalab/pmm-server:${env.VERSION}-rc"),
                                string(name: 'CLIENT_VERSION', value: 'pmm3-rc'),
                                string(name: 'AMI_ID', value: env.AMI_ID.trim()),
                                string(name: 'PMM_CLIENT_TARBALL', value: env.TARBALL_AMD64_URL.trim()),
                                string(name: 'PMM_CLIENT_TARBALL_ARM64', value: env.TARBALL_ARM64_URL.trim()),
                                string(name: 'PMM_CLIENT_TARBALL_OL8', value: env.TARBALL_AMD64_DYNAMIC_OL8_URL.trim()),
                                string(name: 'PMM_CLIENT_TARBALL_OL9', value: env.TARBALL_AMD64_DYNAMIC_OL9_URL.trim()),
                                booleanParam(name: 'USE_ONDEMAND', value: true),
                                // The same branches that fire rc-built: other RCs must not move the release's steps.
                                booleanParam(name: 'NOTIFY_RELEASE_ROUTINE', value: params.SUBMODULES_GIT_BRANCH == DEFAULT_BRANCH ||
                                    params.SUBMODULES_GIT_BRANCH ==~ /pmm-\d+\.\d+\.\d+/),
                                string(name: 'RC_BUILD_URL', value: env.BUILD_URL),
                            ]
                        echo "[rc-tests] Release Candidate testing queued for ${env.VERSION}."
                    } catch (Throwable e) {
                        echo "[rc-tests] Could not queue pmm3-nightly-orchestrator: ${e.message}"
                    }
                }
            }
        }
    }
    post {
        success {
            slackSend botUser: true,
                      channel: env.NOTIFICATION_CHANNEL,
                      color: '#00FF00',
                      message: """[${JOB_NAME}]: New PMM ${VERSION} RC build is out :rocket:
Server: perconalab/pmm-server:${VERSION}-rc
Client: perconalab/pmm-client:${VERSION}-rc
AMI: ${env.AMI_ID}
Tarball AMD64: ${env.TARBALL_AMD64_URL}
Tarball ARM64: ${env.TARBALL_ARM64_URL}
Tarball AMD64 (GSSAPI) OL8: ${env.TARBALL_AMD64_DYNAMIC_OL8_URL}
Tarball AMD64 (GSSAPI) OL9: ${env.TARBALL_AMD64_DYNAMIC_OL9_URL}
CVE Scan Reports: ${env.SCAN_REPORT_URL}
Extensions: ${env.EXTENSIONS_RC ?: 'skipped, this is not an RC of the release line'}
                      """
            script {
                // Only an RC of the real release line gets the RC message: main, or a rebuild from its release branch.
                if (params.SUBMODULES_GIT_BRANCH == DEFAULT_BRANCH || params.SUBMODULES_GIT_BRANCH ==~ /pmm-\d+\.\d+\.\d+/) {
                    fireReleaseRoutine('rc-built', env.VERSION)
                }
            }
        }
        failure {
            slackSend botUser: true, channel: env.NOTIFICATION_CHANNEL, color: '#FF0000', message: "[${JOB_NAME}]: PMM ${env.VERSION ?: 'unknown'} RC build failed :fire: \nBuild URL: ${BUILD_URL}"
        }
    }
}
