library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

// hetzner-valkey-wolfi: release of the three Wolfi images of one Valkey series from percona-valkey-wolfi
// (series/<SERIES>/), in three steps:
//   1. Build agent: RELEASE=1 make all (packages and images built twice for the reproducibility check, the image,
//      bundle and upgrade suites, the CVE gate, cosign signing), then jenkins/scripts/publish.sh pushes every image
//      as <tag>-wolfi to docker.io/perconalab (digests unchanged, signatures and SBOM attestations verified there)
//      and jenkins/scripts/scan-published.sh runs trivy on the pushed digests: any finding at TRIVY_SEVERITY that
//      the series' VEX documents do not cover fails the build.
//   2. Approval, holding no agent: a person confirms the release to percona (APPROVERS, APPROVAL_HOURS).
//   3. jenkins/scripts/promote.sh copies the same digests under the same tags from perconalab to docker.io/percona,
//      verifying the signatures on both sides. Nothing is rebuilt.
// AUTO_RELOCK (started by hetzner-valkey-wolfi-cve-watch when a published image has a finding with a fixed Wolfi
// package): re-resolves the lock files; when they changed, jenkins/scripts/relock-pr.sh pushes them as branch
// auto/relock-<series>-<stamp> plus tag relock-<series>-<stamp>, opens a PR, and a release build of that tag is queued.
// That build also runs jenkins/scripts/verify-relock.sh before the approval: no finding a relock removes may be left.
// The repo's jenkins/README.md describes the keys and credentials. Parameters reach the shell steps as environment
// variables, never interpolated into the script text.

// the host tools the percona-valkey-wolfi scripts need (every other tool runs in a pinned container); the agents are
// ephemeral, so they are installed on every run when missing
void installHostTools() {
    sh '''
        missing=""
        for t in make git curl python3; do command -v "$t" > /dev/null || missing="$missing $t"; done
        [ -z "$missing" ] && exit 0
        echo "installing:$missing"
        if command -v apt-get > /dev/null; then
            sudo apt-get update -qq
            sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq make git curl python3
        elif command -v dnf > /dev/null; then
            sudo dnf install -y -q make git curl python3
        else
            sudo yum install -y -q make git curl python3
        fi
    '''
}

void cleanUpWS() {
    // melange and apko leave root-owned files in the workspace
    sh 'sudo rm -rf ./* ./.[!.]* || true'
}

pipeline {
    agent none

    parameters {
        choice(
            choices: ['Hetzner', 'AWS'],
            description: 'Cloud infra for build',
            name: 'CLOUD'
        )
        string(
            defaultValue: 'https://github.com/Percona-Lab/percona-valkey-wolfi.git',
            description: 'percona-valkey-wolfi repository',
            name: 'GIT_REPO'
        )
        string(
            defaultValue: 'main',
            description: 'Branch or tag to build',
            name: 'GIT_BRANCH'
        )
        // one choice per series/<series>/ in percona-valkey-wolfi; the first is the default
        choice(
            choices: ['9.1', '9.2'],
            description: 'Valkey series to build (series/<series>/)',
            name: 'SERIES'
        )
        string(
            defaultValue: 'UNKNOWN,LOW,MEDIUM,HIGH,CRITICAL',
            description: 'Trivy severities that block the release to percona (findings the VEX documents cover never do)',
            name: 'TRIVY_SEVERITY'
        )
        string(
            defaultValue: '',
            description: 'Users or groups (comma-separated) who may approve the release to percona; empty: anyone who can build the job',
            name: 'APPROVERS'
        )
        string(
            defaultValue: '72',
            description: 'Hours to wait for the approval; then the build is aborted and the images stay in perconalab only',
            name: 'APPROVAL_HOURS'
        )
        booleanParam(
            defaultValue: false,
            description: 'Re-resolve the image lock files instead of releasing: they are archived for a human to commit, nothing is published',
            name: 'RELOCK'
        )
        booleanParam(
            defaultValue: false,
            description: 'Started by the CVE watch: re-resolve the lock files; when they changed, push them as the signed artifact perconalab/valkey:relock-<series>-<stamp>-locks (the GitHub Action relock-pr.yaml opens the PR) and queue a release build of it',
            name: 'AUTO_RELOCK'
        )
        string(
            defaultValue: '',
            description: 'Set by AUTO_RELOCK: release the lock files of this artifact (perconalab/valkey:relock-...-locks@sha256:...) on GIT_BRANCH, its base commit; empty for a normal release',
            name: 'RELOCK_ARTIFACT'
        )
        string(
            defaultValue: '100',
            description: 'Free disk (GB) the preflight requires on the build agent',
            name: 'MIN_GB'
        )
    }

    options {
        durabilityHint('PERFORMANCE_OPTIMIZED')
        skipDefaultCheckout()
        disableConcurrentBuilds()
        timestamps()
        buildDiscarder(logRotator(numToKeepStr: '20', artifactNumToKeepStr: '10'))
    }

    environment {
        DOCKER_HUB_CREDENTIALS = 'hub.docker.com'
        // every make target and script of the repo reads it: inputs series/$SERIES, output out/$SERIES
        SERIES = "${params.SERIES}"
    }

    stages {
        stage('Build and publish to perconalab') {
            agent { label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb' }
            options { timeout(time: 30, unit: 'HOURS') }
            stages {
                stage('Checkout') {
                    steps {
                        slackNotify("#releases-ci", "#00FF00",
                            "[${JOB_NAME}]: starting Valkey Wolfi ${params.SERIES} release build - [${BUILD_URL}]")
                        cleanUpWS()
                        installHostTools()
                        checkout([$class: 'GitSCM', branches: [[name: params.GIT_BRANCH]],
                            userRemoteConfigs: [[url: params.GIT_REPO]],
                            extensions: [[$class: 'CloneOption', shallow: false, noTags: false]]])
                        script {
                            // the promotion checks out this commit, on another agent: with RELOCK_ARTIFACT the base, as
                            // the relock commit may not be on GitHub yet (only lock files differ, the scripts are the same)
                            env.CHECKOUT_COMMIT = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                            if (params.RELOCK_ARTIFACT?.trim()) {
                                if (params.RELOCK || params.AUTO_RELOCK) {
                                    error('RELOCK_ARTIFACT is for a release build: not with RELOCK or AUTO_RELOCK')
                                }
                                // pulls the artifact, verifies its signature and every file, checks out the relock commit
                                sh 'jenkins/scripts/relock-handoff.sh apply "$RELOCK_ARTIFACT"'
                            }
                            env.BUILD_COMMIT = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                        }
                        sh 'git log -1 --format="%H %s"'
                    }
                }
                stage('Preflight') {
                    steps {
                        // RELOCK and MIN_GB reach the script as the job parameters; AUTO_RELOCK is a relock too
                        withEnv(["RELOCK=${params.RELOCK || params.AUTO_RELOCK}"]) {
                            sh 'jenkins/scripts/preflight.sh release'
                        }
                    }
                }
                stage('Keys') {
                    steps {
                        withCredentials([file(credentialsId: 'valkey-wolfi-apk-key', variable: 'APK_KEY_FILE'),
                                file(credentialsId: 'valkey-wolfi-cosign-key', variable: 'COSIGN_KEY_FILE'),
                                string(credentialsId: 'valkey-wolfi-cosign-password', variable: 'COSIGN_PASSWORD')]) {
                            sh 'jenkins/scripts/install-keys.sh install release'
                        }
                    }
                }
                stage('Relock') {
                    when { expression { params.RELOCK || params.AUTO_RELOCK } }
                    steps {
                        sh 'make tools-pull phase-a REPRO=0 && make registry-up images-lock'
                        archiveArtifacts artifacts: "series/${params.SERIES}/images/*.lock.json", fingerprint: true
                    }
                }
                stage('Relock hand-off and release build') {
                    when { expression { params.AUTO_RELOCK } }
                    steps {
                        // no GitHub credentials: the lock files go as a signed artifact in perconalab, the GitHub
                        // Action relock-pr.yaml turns it into a PR
                        withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                                usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS'),
                                string(credentialsId: 'valkey-wolfi-cosign-password', variable: 'COSIGN_PASSWORD')]) {
                            script {
                                // the last line of stdout: the artifact pushed (ref@digest), or "unchanged"
                                env.RELOCK_REF = sh(script: 'jenkins/scripts/relock-handoff.sh create "$SERIES"',
                                    returnStdout: true).trim().readLines().last()
                            }
                        }
                        script {
                            if (env.RELOCK_REF == 'unchanged') {
                                currentBuild.description = "${params.SERIES}: relock changed no package version"
                            } else {
                                currentBuild.description = "${params.SERIES}: ${env.RELOCK_REF.tokenize('/').last()}"
                                // queued: this job runs one build at a time, the release starts when this one ends
                                build job: env.JOB_NAME, wait: false, parameters: [
                                    string(name: 'CLOUD', value: params.CLOUD),
                                    string(name: 'GIT_REPO', value: params.GIT_REPO),
                                    string(name: 'GIT_BRANCH', value: env.BUILD_COMMIT),
                                    string(name: 'SERIES', value: params.SERIES),
                                    string(name: 'TRIVY_SEVERITY', value: params.TRIVY_SEVERITY),
                                    string(name: 'APPROVERS', value: params.APPROVERS),
                                    string(name: 'APPROVAL_HOURS', value: params.APPROVAL_HOURS),
                                    booleanParam(name: 'RELOCK', value: false),
                                    booleanParam(name: 'AUTO_RELOCK', value: false),
                                    string(name: 'RELOCK_ARTIFACT', value: env.RELOCK_REF),
                                    string(name: 'MIN_GB', value: params.MIN_GB)
                                ]
                            }
                        }
                    }
                }
                stage('Build, test, scan, sign') {
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
                    steps {
                        withCredentials([string(credentialsId: 'valkey-wolfi-cosign-password', variable: 'COSIGN_PASSWORD')]) {
                            // BUILD_ID would add a -<build number> tag to every image (scripts/apko-build.sh): not for releases
                            sh 'unset BUILD_ID; make tools-pull && RELEASE=1 make all'
                        }
                    }
                }
                stage('Push to perconalab') {
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
                    steps {
                        withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                                usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
                            sh 'COSIGN_PUB=keys/cosign.pub jenkins/scripts/publish.sh perconalab -wolfi'
                        }
                        stash name: 'published', includes: "out/${params.SERIES}/results/published-perconalab.tsv"
                    }
                }
                stage('Trivy: perconalab images') {
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
                    steps {
                        withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                                usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
                            // TRIVY_SEVERITY reaches the script as the job parameter
                            sh 'jenkins/scripts/scan-published.sh "out/$SERIES/results/published-perconalab.tsv"'
                        }
                    }
                }
                stage('Verify the relock fix') {
                    // a release build of a relock artifact (queued by AUTO_RELOCK): the findings the relock was for must be
                    // gone from the new perconalab images (grype and trivy, every severity) before anyone is asked to approve
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK && params.RELOCK_ARTIFACT?.trim() } }
                    steps {
                        withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                                usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
                            sh 'jenkins/scripts/verify-relock.sh perconalab "$SERIES"'
                        }
                    }
                }
            }
            post {
                always {
                    sh 'jenkins/scripts/install-keys.sh clean release || true'
                    sh 'ls "out/$SERIES"/report-*.tar.gz > /dev/null 2>&1 || make report || true'
                    archiveArtifacts artifacts: "out/${params.SERIES}/report-*.tar.gz, out/${params.SERIES}/results/**",
                        allowEmptyArchive: true
                    sh '''
                        docker logout || true
                        docker rm -f valkey-wolfi-registry || true
                    '''
                    cleanUpWS()
                    deleteDir()
                }
            }
        }

        stage('Approve release to percona') {
            when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
            steps {
                slackNotify("#releases-ci", "#FFFF00",
                    "[${JOB_NAME}]: Valkey Wolfi ${params.SERIES} is in perconalab with no CVE findings, waiting for approval to release to percona - [${BUILD_URL}input]")
                script {
                    def ask = [message: "Release the Valkey Wolfi ${params.SERIES} images from perconalab to percona?",
                               ok: 'Release to percona', submitterParameter: 'APPROVED_BY']
                    if (params.APPROVERS?.trim()) {
                        ask.submitter = params.APPROVERS.trim()
                    }
                    timeout(time: params.APPROVAL_HOURS as int, unit: 'HOURS') {
                        env.APPROVED_BY = input(ask)
                    }
                    currentBuild.description = "${params.SERIES}: approved by ${env.APPROVED_BY}"
                }
            }
        }

        stage('Release to percona') {
            when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
            agent { label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb' }
            options { timeout(time: 2, unit: 'HOURS') }
            steps {
                cleanUpWS()
                installHostTools()
                checkout([$class: 'GitSCM', branches: [[name: env.CHECKOUT_COMMIT]],
                    userRemoteConfigs: [[url: params.GIT_REPO]]])
                unstash 'published'
                withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                        usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
                    sh 'COSIGN_PUB=keys/cosign.pub jenkins/scripts/promote.sh "out/$SERIES/results/published-perconalab.tsv" percona'
                }
                archiveArtifacts artifacts: "out/${params.SERIES}/results/published-percona.tsv"
            }
            post {
                always {
                    sh 'docker logout || true'
                    cleanUpWS()
                    deleteDir()
                }
            }
        }
    }

    post {
        success {
            slackNotify("#releases-ci", "#00FF00",
                "[${JOB_NAME}]: Valkey Wolfi ${params.SERIES} " +
                (params.AUTO_RELOCK ? (env.RELOCK_REF == 'unchanged' ? 'relock changed no package version, nothing to rebuild' :
                    "lock files re-resolved and handed over as ${env.RELOCK_REF}, release build queued (the PR comes from the GitHub Action relock-pr.yaml)") :
                 params.RELOCK ? 'lock files re-resolved' : "released to percona (approved by ${env.APPROVED_BY})") +
                " - [${BUILD_URL}]")
        }
        aborted {
            slackNotify("#releases-ci", "#FFFF00",
                "[${JOB_NAME}]: Valkey Wolfi ${params.SERIES} not released to percona (aborted or no approval) - [${BUILD_URL}]")
        }
        failure {
            slackNotify("#releases-ci", "#FF0000",
                "[${JOB_NAME}]: Valkey Wolfi ${params.SERIES} release failed - [${BUILD_URL}]")
        }
    }
}
