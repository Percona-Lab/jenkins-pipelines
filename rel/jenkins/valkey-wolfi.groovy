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
// package): re-resolves the lock files; when they changed, jenkins/scripts/relock-handoff.sh pushes them as the signed
// artifact perconalab/valkey:relock-<series>-<stamp>-locks and a release build of it (RELOCK_ARTIFACT) is queued; the
// GitHub Action relock-pr.yaml opens the PR. That build also runs jenkins/scripts/verify-relock.sh before the
// approval: no finding a relock removes may be left.
// arm64: when the series' lock files pin aarch64 packages (or ARM64 is checked, for the relock that adds them), the
// aarch64 packages are built on an Arm agent in parallel with the x86_64 ones, every image is one multi-arch index
// (IMAGE_ARCHS=x86_64,aarch64: scanned, signed and attested per architecture), and before the push the Arm agent
// rebuilds the images from the same packages and lock files (same digests required) and runs the image and upgrade
// suites on arm64.
// Slack (#releases-ci): start, the images in perconalab (tags, digests), the approval request (who, until when), the
// end (released, relock handed over, or which stage failed and why); a relock release ends by asking for its PR merge.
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
        # only the missing ones (each command is its package's name): asking for one that is there can conflict, e.g.
        # curl on Amazon Linux 2023, whose curl command comes from curl-minimal
        if command -v apt-get > /dev/null; then
            sudo apt-get update -qq
            sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq $missing
        elif command -v dnf > /dev/null; then
            sudo dnf install -y -q $missing
        else
            sudo yum install -y -q $missing
        fi
    '''
}

String armLabel() {
    return params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64'
}

// a checkout of CHECKOUT_COMMIT (on GitHub; a relock commit may not be) on another agent
void checkoutCommit() {
    checkout([$class: 'GitSCM', branches: [[name: env.CHECKOUT_COMMIT]],
        userRemoteConfigs: [[url: params.GIT_REPO]],
        extensions: [[$class: 'CloneOption', shallow: false, noTags: false]]])
}

void cleanUpWS() {
    // melange and apko leave root-owned files in the workspace
    sh 'sudo rm -rf ./* ./.[!.]* || true'
}

// the stage that runs now, for the failure message (stages run one after another)
void mark() {
    env.LAST_STAGE = env.STAGE_NAME
}

void notify(String colour, String text) {
    slackNotify('#releases-ci', colour, "[${JOB_NAME}]: Valkey Wolfi ${params.SERIES} ${text} - [${BUILD_URL}]")
}

// the GitHub page of the relock PR of RELOCK_ARTIFACT (its branch: auto/relock-<series>-<stamp>), or ''
@NonCPS
String relockPrLink() {
    def m = (params.RELOCK_ARTIFACT ?: '') =~ /:relock-([0-9.]+-[0-9TZ]+)-locks/
    if (!m.find()) {
        return ''
    }
    def repo = params.GIT_REPO.replaceFirst(/\.git$/, '')
    return "${repo}/pulls?q=is%3Apr+head%3Aauto%2Frelock-${m.group(1)}"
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
        booleanParam(
            defaultValue: false,
            description: 'Add arm64: build the aarch64 packages on an Arm agent and lock or release multi-arch images. Only needed for the relock that adds aarch64 to the lock files: once they have it, every build is multi-arch',
            name: 'ARM64'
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
                        mark()
                        notify('#00FF00', params.AUTO_RELOCK ? 'relock build started (CVE watch)' :
                            params.RELOCK ? 'relock started' :
                            params.RELOCK_ARTIFACT?.trim() ? "release build of the relock ${params.RELOCK_ARTIFACT.tokenize('/').last()} started" :
                            "release build of ${params.GIT_BRANCH} started" + (params.ARM64 ? ' (with arm64)' : ''))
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
                            // multi-arch when asked for, or when the lock files already pin aarch64 packages
                            def armLocks = sh(returnStatus: true,
                                script: 'grep -qs \'"architecture": *"aarch64"\' series/"$SERIES"/images/*.lock.json') == 0
                            env.MULTI_ARCH = (params.ARM64 || armLocks).toString()
                            env.IMAGE_ARCHS = env.MULTI_ARCH == 'true' ? 'x86_64,aarch64' : 'x86_64'
                            echo "image architectures: ${env.IMAGE_ARCHS}"
                        }
                        sh 'git log -1 --format="%H %s"'
                    }
                }
                stage('Preflight') {
                    steps {
                        mark()
                        // RELOCK and MIN_GB reach the script as the job parameters; AUTO_RELOCK is a relock too
                        withEnv(["RELOCK=${params.RELOCK || params.AUTO_RELOCK}"]) {
                            sh 'jenkins/scripts/preflight.sh release'
                        }
                    }
                }
                stage('Keys') {
                    steps {
                        mark()
                        withCredentials([file(credentialsId: 'valkey-wolfi-apk-key', variable: 'APK_KEY_FILE'),
                                file(credentialsId: 'valkey-wolfi-cosign-key', variable: 'COSIGN_KEY_FILE'),
                                string(credentialsId: 'valkey-wolfi-cosign-password', variable: 'COSIGN_PASSWORD')]) {
                            sh 'jenkins/scripts/install-keys.sh install release'
                        }
                    }
                }
                stage('Packages') {
                    // a relock needs the packages only to resolve the locks: no reproducibility build
                    environment { PHASE_A = "${params.RELOCK || params.AUTO_RELOCK ? 'REPRO=0' : 'RELEASE=1'}" }
                    parallel {
                        stage('x86_64 packages') {
                            steps {
                                mark()
                                sh 'make tools-pull && env $PHASE_A make phase-a'
                            }
                        }
                        stage('aarch64 packages') {
                            when {
                                // skipped stages must not wait for an Arm agent
                                beforeAgent true
                                expression { env.MULTI_ARCH == 'true' }
                            }
                            agent { label armLabel() }
                            environment { ARCH = 'aarch64' }
                            steps {
                                mark()
                                cleanUpWS()
                                installHostTools()
                                checkoutCommit()
                                withEnv(["RELOCK=${params.RELOCK || params.AUTO_RELOCK}"]) {
                                    sh 'jenkins/scripts/preflight.sh release'
                                }
                                withCredentials([file(credentialsId: 'valkey-wolfi-apk-key', variable: 'APK_KEY_FILE'),
                                        file(credentialsId: 'valkey-wolfi-cosign-key', variable: 'COSIGN_KEY_FILE'),
                                        string(credentialsId: 'valkey-wolfi-cosign-password', variable: 'COSIGN_PASSWORD')]) {
                                    sh 'jenkins/scripts/install-keys.sh install release'
                                }
                                sh 'make tools-pull && env $PHASE_A make phase-a'
                                stash name: 'apks-aarch64', includes: "out/${params.SERIES}/repo/aarch64/*.apk"
                            }
                            post {
                                always {
                                    sh 'jenkins/scripts/install-keys.sh clean release || true'
                                    sh 'tar -czf aarch64-logs.tar.gz "out/$SERIES/logs" || true'
                                    archiveArtifacts artifacts: 'aarch64-logs.tar.gz', allowEmptyArchive: true
                                    cleanUpWS()
                                    deleteDir()
                                }
                            }
                        }
                    }
                }
                stage('aarch64 packages into the repository') {
                    when { expression { env.MULTI_ARCH == 'true' } }
                    steps {
                        mark()
                        unstash 'apks-aarch64'
                        // a new signed index over them, with the release apk key installed above
                        sh 'ARCH=aarch64 scripts/reindex-repo.sh'
                    }
                }
                stage('Relock') {
                    when { expression { params.RELOCK || params.AUTO_RELOCK } }
                    steps {
                        mark()
                        sh 'make registry-up images-lock'
                        archiveArtifacts artifacts: "series/${params.SERIES}/images/*.lock.json", fingerprint: true
                    }
                }
                stage('Relock hand-off and release build') {
                    when { expression { params.AUTO_RELOCK } }
                    steps {
                        mark()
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
                                    booleanParam(name: 'ARM64', value: params.ARM64),
                                    string(name: 'MIN_GB', value: params.MIN_GB)
                                ]
                            }
                        }
                    }
                }
                stage('Build, test, scan, sign') {
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
                    steps {
                        mark()
                        withCredentials([string(credentialsId: 'valkey-wolfi-cosign-password', variable: 'COSIGN_PASSWORD')]) {
                            // BUILD_ID would add a -<build number> tag to every image (scripts/apko-build.sh): not for releases
                            // the packages are built (stage Packages); the report is made in post
                            sh 'unset BUILD_ID; RELEASE=1 make phase-b'
                        }
                        script {
                            if (env.MULTI_ARCH == 'true') {
                                // for the Arm agent: both package sets, the lock files used, and the digests built here
                                sh 'rm -rf out/x86-digests && mkdir -p out/x86-digests && cp out/"$SERIES"/results/*.digest out/x86-digests/'
                                stash name: 'arm-check', includes: "out/${params.SERIES}/repo/**, " +
                                    "series/${params.SERIES}/images/*.lock.json, out/x86-digests/*"
                            }
                        }
                    }
                }
                stage('arm64: same images, image and upgrade suites') {
                    when {
                        // skipped stages must not wait for an Arm agent
                        beforeAgent true
                        expression { env.MULTI_ARCH == 'true' && !params.RELOCK && !params.AUTO_RELOCK }
                    }
                    agent { label armLabel() }
                    steps {
                        mark()
                        cleanUpWS()
                        installHostTools()
                        checkoutCommit()
                        unstash 'arm-check'
                        // no secret here: the images need only the committed apk public key
                        sh '''
                            unset BUILD_ID
                            make tools-pull registry-up
                            RELEASE=1 make images
                            rc=0
                            for f in out/x86-digests/*.digest; do
                                ours="out/$SERIES/results/$(basename "$f")"
                                if cmp -s "$f" "$ours"; then echo "same: $(basename "$f" .digest) $(cat "$f")"
                                else echo "DIFFERENT: $(basename "$f" .digest): x86_64 agent $(cat "$f"), arm64 agent $(cat "$ours" 2>/dev/null)"; rc=1; fi
                            done
                            [ "$rc" -eq 0 ]
                            make test-valkey test-bundle test-upgrade
                        '''
                    }
                    post {
                        always {
                            sh 'tar -czf arm64-test-logs.tar.gz "out/$SERIES/logs" || true'
                            archiveArtifacts artifacts: 'arm64-test-logs.tar.gz', allowEmptyArchive: true
                            sh 'docker rm -f valkey-wolfi-registry || true'
                            cleanUpWS()
                            deleteDir()
                        }
                    }
                }
                stage('Push to perconalab') {
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
                    steps {
                        mark()
                        withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                                usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
                            sh 'COSIGN_PUB=keys/cosign.pub jenkins/scripts/publish.sh perconalab -wolfi'
                        }
                        // the .platforms files: the promotion verifies the image of each architecture as well
                        stash name: 'published', includes: "out/${params.SERIES}/results/published-perconalab.tsv, " +
                            "out/${params.SERIES}/results/*.platforms"
                    }
                }
                stage('Trivy: perconalab images') {
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK } }
                    steps {
                        mark()
                        withCredentials([usernamePassword(credentialsId: env.DOCKER_HUB_CREDENTIALS,
                                usernameVariable: 'DOCKER_USER', passwordVariable: 'DOCKER_PASS')]) {
                            // TRIVY_SEVERITY reaches the script as the job parameter
                            script {
                                def rc = sh(script: 'jenkins/scripts/scan-published.sh "out/$SERIES/results/published-perconalab.tsv"',
                                    returnStatus: true)
                                if (rc != 0) {
                                    // per image: the count of findings by severity, from the trivy reports
                                    env.FAIL_DETAIL = sh(returnStdout: true, script: '''
                                        python3 - "out/$SERIES/results" <<'EOF' || echo "see the trivy reports in the build artifacts"
import collections, glob, json, os, sys
out = []
for f in sorted(glob.glob(os.path.join(sys.argv[1], 'published-cve-*-trivy.json'))):
    c = collections.Counter(v['Severity'] for r in json.load(open(f)).get('Results') or []
                            for v in r.get('Vulnerabilities') or [])
    if c:
        image = os.path.basename(f)[len('published-cve-'):-len('-trivy.json')]
        out.append(image + ' ' + ' '.join(f'{k} {n}' for k, n in sorted(c.items())))
print('trivy findings in perconalab: ' + ('; '.join(out) or 'none reported, see the log'))
EOF
                                    ''').trim()
                                    error(env.FAIL_DETAIL)
                                }
                            }
                        }
                        script {
                            // tags and digests of what is now in perconalab (image, repository, digest, tags)
                            def lines = readFile("out/${params.SERIES}/results/published-perconalab.tsv").readLines()
                                .findAll { it.trim() }.collect {
                                    def f = it.split('\t')
                                    "${f[1]}:{${f[3]}}@${f[2].take(19)}"
                                }
                            notify('#00FF00', "in perconalab, trivy found nothing: ${lines.join(', ')}")
                            // for the approval message: that stage holds no agent
                            env.APPROVAL_UNTIL = sh(returnStdout: true,
                                script: 'date -u -d "+$APPROVAL_HOURS hours" "+%Y-%m-%d %H:%M UTC" || echo "in $APPROVAL_HOURS hours"').trim()
                        }
                    }
                }
                stage('Verify the relock fix') {
                    // a release build of a relock artifact (queued by AUTO_RELOCK): the findings the relock was for must be
                    // gone from the new perconalab images (grype and trivy, every severity) before anyone is asked to approve
                    when { expression { !params.RELOCK && !params.AUTO_RELOCK && params.RELOCK_ARTIFACT?.trim() } }
                    steps {
                        mark()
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
                mark()
                script {
                    def who = params.APPROVERS?.trim() ?: 'anyone who can build this job'
                    slackNotify('#releases-ci', '#FFFF00',
                        "[${JOB_NAME}]: ACTION REQUIRED: approve the release of Valkey Wolfi ${params.SERIES} from perconalab to percona" +
                        (params.RELOCK_ARTIFACT?.trim() ? ' (relock: CVE fixes)' : '') +
                        "; approvers: ${who}; until ${env.APPROVAL_UNTIL ?: params.APPROVAL_HOURS + ' hours from now'} - [${BUILD_URL}input]")
                    env.APPROVAL_START_MS = "${currentBuild.duration}"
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
                mark()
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
            script {
                if (params.AUTO_RELOCK) {
                    notify('#00FF00', env.RELOCK_REF == 'unchanged' ? 'relock changed no package version, nothing to rebuild' :
                        "lock files re-resolved and handed over as ${env.RELOCK_REF}, release build queued (the GitHub Action relock-pr.yaml opens the PR within the hour)")
                } else if (params.RELOCK) {
                    notify('#FFFF00', 'ACTION REQUIRED: lock files re-resolved; commit the archived lock files (build artifacts) to main')
                } else if (relockPrLink()) {
                    notify('#FFFF00', "released to percona (approved by ${env.APPROVED_BY}); ACTION REQUIRED: merge the relock PR ${relockPrLink()}")
                } else {
                    notify('#00FF00', "released to percona (approved by ${env.APPROVED_BY})")
                }
            }
        }
        aborted {
            script {
                def text = 'aborted'
                if (env.LAST_STAGE == 'Approve release to percona') {
                    def waited = (currentBuild.duration - ((env.APPROVAL_START_MS ?: '0') as long)) / 3600000
                    text = waited >= (params.APPROVAL_HOURS as int) - 0.02 ?
                        "not approved within ${params.APPROVAL_HOURS} hours: not released to percona, the images stay in perconalab" :
                        'approval declined or the build aborted: not released to percona, the images stay in perconalab'
                } else if (env.LAST_STAGE) {
                    text = "aborted in stage '${env.LAST_STAGE}'"
                }
                notify('#FFFF00', text)
            }
        }
        failure {
            notify('#FF0000', "failed in stage '${env.LAST_STAGE ?: 'unknown'}'" + (env.FAIL_DETAIL ? ": ${env.FAIL_DETAIL}" : ''))
        }
    }
}
