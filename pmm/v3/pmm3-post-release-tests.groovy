library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

library changelog: false, identifier: 'v3lib@master', retriever: modernSCM(
  scm: [$class: 'GitSCMSource', remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'],
  libraryPath: 'pmm/v3/'
)

// Checks what users get after a PMM 3 release: PMM_VERSION, or the newest percona/pmm-server
// tag on Docker Hub. pmm3-release starts it when the release passes. The checks that need no
// merge run at once; the ones that need the Version Service production PR or the Helm release PR
// merged wait up to 24 hours for what that merge publishes, then fail with a message. Nothing
// here opens or merges a PR.
//
//   Release notes        waits up to 2 hours for the docs release notes and the GitHub release,
//                        which the docs workflow publishes from the GA tag, then checks them
//   Published release    percona.com/downloads and the pmm3-client repos (polled every 10
//                        minutes for up to 2 hours), the private OL8/OL9 GSSAPI tarballs, and a
//                        fresh install through percona.com/get/pmm
//   Docker upgrade       waits for the release in the PROD Version Service, checks it, then
//                        previous -> latest upgrade with the @post-release specs run before it
//   Helm                 waits for the pmm and pmm-ha charts that ship the release, then
//                        k8s/helm-post-release.bats from pmm-qa on minikube
//   HA                   unless RUN_HA is unchecked: waits for the same charts, then two
//                        pmm3-ha-upgrade-tests builds on CLUSTER_TYPE: the released pmm-ha
//                        chart installed, and the previous release's chart upgraded to it
//
// Ends with a one-line result in #qa-automation. On a main run it also fires the release Routine
// twice: post-release-ready when Published release passes (the release PRs open), and
// post-release-passed when everything passes (the Jira close-out). A failed main run fires the
// Investigator, then post-release-triaged once its findings are on the pmm-qa report page.

String fetch(String url) {
    try {
        def response = httpRequest(url: url, validResponseCodes: '100:599', quiet: true, timeout: 60)
        return response.status == 200 ? response.content : ''
    } catch (err) {
        echo "${url}: ${err.message}"
        return ''
    }
}

// The newest chart version in a helm repo index that ships appVersion, or ''. The index lists
// each chart's versions newest first, one '  - ' block each, with the chart's own keys at four
// spaces of indent.
@NonCPS
String publishedChart(String index, String chart, String appVersion) {
    for (String entry : index.split('\n  - ')) {
        String e = entry + '\n'
        if (e.contains('\n    name: ' + chart + '\n') &&
            (e.contains('\n    appVersion: ' + appVersion + '\n') || e.contains('\n    appVersion: "' + appVersion + '"\n'))) {
            int start = e.indexOf('\n    version: ')
            if (start >= 0) {
                start += '\n    version: '.length()
                return e.substring(start, e.indexOf('\n', start)).trim()
            }
        }
    }
    return ''
}

boolean chartsPublished(String version) {
    String index = fetch('https://percona.github.io/percona-helm-charts/index.yaml')
    return publishedChart(index, 'pmm', version) && publishedChart(index, 'pmm-ha', version)
}

// Runs on the flyweight executor: httpRequest and sleep need no agent.
void waitFor(String what, int hours, Closure published) {
    for (int i = 0; i < hours * 6; i++) {
        if (published()) {
            echo "Published: ${what}"
            return
        }
        if (i == 0) {
            echo "Waiting up to ${hours} hours for ${what}"
        }
        sleep(time: 10, unit: 'MINUTES')
    }
    error("Not published after ${hours} hours: ${what}")
}

// The docs workflow publishes both from the GA tag, minutes after pmm3-release.
boolean releaseNotesPublished(String version) {
    String page = fetch("https://docs.percona.com/percona-monitoring-and-management/3/release-notes/${version}.html")
    int start = page.indexOf('<title>')
    int end = page.indexOf('</title>')
    return start >= 0 && end > start && page.substring(start, end).contains("PMM ${version} ") &&
        fetch("https://api.github.com/repos/percona/pmm/releases/tags/v${version}")
}

void waitForCharts() {
    waitFor("the pmm and pmm-ha charts with appVersion ${env.PMM_SERVER_LATEST} (is the Helm release PR merged into main?)", 24) {
        chartsPublished(env.PMM_SERVER_LATEST)
    }
}

void startPmmServer(String name, String image, String volume) {
    sh """
        docker run --detach --restart always \
            --network="pmm-qa" \
            -e PMM_DEBUG=1 \
            -e PMM_ENABLE_UPDATES=1 \
            -e PMM_ENABLE_TELEMETRY=0 \
            -e PMM_ENABLE_INTERNAL_PG_QAN=1 \
            -e GF_SECURITY_ADMIN_PASSWORD="\${ADMIN_PASSWORD}" \
            --publish 443:8443 \
            --volume ${volume}:/srv \
            --name ${name} \
            ${image}
    """
}

void waitForPmmReady(String name) {
    sh """
        if ! timeout 100 bash -c 'until [ "\$(curl -ks -o /dev/null -w "%{http_code}" https://127.0.0.1/v1/server/readyz)" = "200" ]; do sleep 5; done'; then
            echo "PMM Server did not become ready within the timeout, dumping logs" >&2
            docker logs ${name} || true
            exit 1
        fi
    """
}

void verifyPmmVersion(String expected, String password = '${ADMIN_PASSWORD}') {
    sh """
        VERSION=\$(curl -sk --user admin:${password} https://127.0.0.1/v1/server/version | jq -r '.version' | awk -F "-" '{print \$1}')
        echo "PMM Server version: \${VERSION}, expected: ${expected}"
        if [[ "\${VERSION}" != "${expected}" ]]; then
            echo "Version mismatch" >&2
            exit 1
        fi
    """
}

pipeline {
    // 'agent none' here, not per stage: the waits then run on the flyweight executor and hold no
    // agent. A pipeline-level agent stays allocated for the whole run (JENKINS-59663).
    agent none
    parameters {
        booleanParam(
            defaultValue: true,
            description: 'Use on-demand agents instead of spot, here and in the HA builds',
            name: 'USE_ONDEMAND')
        string(
            defaultValue: 'admin',
            description: 'PMM Server admin password.',
            name: 'ADMIN_PASSWORD')
        string(
            defaultValue: '',
            description: 'Released PMM version to check, e.g. 3.11.0. Empty takes the newest 3.x.y percona/pmm-server tag on Docker Hub.',
            name: 'PMM_VERSION')
        string(
            defaultValue: 'main',
            description: 'pmm-qa git branch.',
            name: 'PMM_QA_GIT_BRANCH')
        booleanParam(
            defaultValue: true,
            description: 'Run the HA branch: two pmm3-ha-upgrade-tests clusters, which take hours. Uncheck to finish without it.',
            name: 'RUN_HA')
        choice(
            choices: ['OpenShift', 'EKS'],
            description: 'Kubernetes platform of the HA builds',
            name: 'CLUSTER_TYPE')
        booleanParam(
            defaultValue: true,
            description: 'On failure, fire the Investigator routine. Its own re-runs pass false.',
            name: 'NOTIFY_INVESTIGATOR')
    }
    options {
        skipDefaultCheckout()
        // Up to 24 hours waiting for the merges, then the HA clusters.
        timeout(time: 30, unit: 'HOURS')
    }
    stages {
        stage('Versions') {
            agent {
                label params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64'
            }
            steps {
                script {
                    env.ADMIN_PASSWORD = params.ADMIN_PASSWORD
                    def tags = sh(
                        script: '''set -e
json=$(curl -sf "https://registry.hub.docker.com/v2/repositories/percona/pmm-server/tags?page_size=100")
echo "$json" | jq -e '.results' >/dev/null
echo "$json" | jq -r '.results[].name' | grep -E '^3\\.[0-9]+\\.[0-9]+$' | sort -V || true''',
                        returnStdout: true
                    ).trim().split('\n').findAll { it }
                    def latestVersion = params.PMM_VERSION?.trim() ?: tags[-1]
                    def latestIndex = tags.indexOf(latestVersion)
                    if (latestIndex < 1) {
                        error("percona/pmm-server:${latestVersion} and a release before it must be on Docker Hub; found ${tags}")
                    }
                    def prevVersion = tags[latestIndex - 1]
                    env.PMM_SERVER_LATEST = latestVersion
                    env.PMM_SERVER_PREVIOUS = prevVersion
                    env.DOCKER_TAG = "percona/pmm-server:${prevVersion}"
                    env.DOCKER_TAG_UPGRADE = "percona/pmm-server:${latestVersion}"
                    currentBuild.description = "Post-release tests: ${prevVersion} -> ${latestVersion}"
                }
            }
        }
        stage('Post-release checks') {
            parallel {
                stage('Release notes') {
                    stages {
                        stage('Wait for the release notes') {
                            steps {
                                script {
                                    waitFor("the ${env.PMM_SERVER_LATEST} release notes in the docs and the GitHub release", 2) {
                                        releaseNotesPublished(env.PMM_SERVER_LATEST)
                                    }
                                }
                            }
                        }
                        stage('Check the release notes') {
                            agent {
                                label params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64'
                            }
                            steps {
                                sh '''
                                    notes="https://docs.percona.com/percona-monitoring-and-management/3/release-notes/${PMM_SERVER_LATEST}.html"
                                    # No -L: a missing page redirects to a 404 page that answers 200.
                                    title=$(curl -sf "${notes}" | grep -oE "<title>[^<]*</title>" | head -1)
                                    echo "${notes}: ${title}"
                                    echo "${title}" | grep -qF "PMM ${PMM_SERVER_LATEST} " \
                                        || { echo "Release notes for ${PMM_SERVER_LATEST} are not published" >&2; exit 1; }

                                    release=$(curl -sf "https://api.github.com/repos/percona/pmm/releases/tags/v${PMM_SERVER_LATEST}") \
                                        || { echo "GitHub release v${PMM_SERVER_LATEST} is not published in percona/pmm" >&2; exit 1; }
                                    echo "${release}" | jq '{tag_name, name, draft, prerelease, published_at, html_url}'
                                    echo "${release}" | jq -e '.draft == false and .prerelease == false and (.body // "" | length) > 0' >/dev/null \
                                        || { echo "GitHub release v${PMM_SERVER_LATEST} is a draft, a prerelease or has no notes" >&2; exit 1; }
                                '''
                            }
                        }
                    }
                }
                stage('Published release') {
                    agent {
                        label params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64'
                    }
                    stages {
                        stage('Downloads and repos') {
                            steps {
                                catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                                    sh '''
                                        V=${PMM_SERVER_LATEST}
                                        check() {
                                            local code
                                            code=$(curl -s -o /dev/null -w "%{http_code}" -I "$1")
                                            echo "${code} $1"
                                            [ "${code}" = "200" ] || failed=1
                                        }

                                        check_all() {
                                            failed=0
                                            downloads="https://downloads.percona.com/downloads/pmm3/${V}"
                                            for f in \
                                                binary/tarball/pmm-client-${V}-x86_64.tar.gz \
                                                binary/tarball/pmm-client-${V}-x86_64.tar.gz.sha256sum \
                                                binary/tarball/pmm-client-${V}-aarch64.tar.gz \
                                                binary/tarball/pmm-client-${V}-aarch64.tar.gz.sha256sum \
                                                docker/pmm-server-${V}.docker \
                                                docker/pmm-server-${V}.sha256sum \
                                                docker/pmm-server-${V}-amd64.docker \
                                                docker/pmm-server-${V}-arm64.docker \
                                                docker/pmm-client-${V}-amd64.docker \
                                                docker/pmm-client-${V}-arm64.docker; do
                                                check "${downloads}/${f}"
                                            done

                                            for el in 8 9 10; do
                                                for arch in x86_64 aarch64; do
                                                    check "https://repo.percona.com/pmm3-client/yum/release/${el}/RPMS/${arch}/pmm-client-${V}-1.el${el}.${arch}.rpm"
                                                done
                                            done

                                            pool=$(curl -sfL https://repo.percona.com/pmm3-client/apt/pool/main/p/pmm-client/)
                                            for arch in amd64 arm64; do
                                                debs=$(echo "${pool}" | grep -oE "pmm-client_${V}-[^\\"<]*_${arch}\\.deb" | sort -u)
                                                echo "apt ${arch}: $(echo ${debs})"
                                                [ -n "${debs}" ] || { echo "No pmm-client ${V} ${arch} .deb in the apt pool" >&2; failed=1; }
                                            done
                                        }

                                        # Downloads can lag the upload: 3.11.0's arm64 client image was served 30 minutes late.
                                        for attempt in $(seq 13); do
                                            check_all
                                            [ "${failed}" = 0 ] && exit 0
                                            [ "${attempt}" = 13 ] && exit 1
                                            echo "Not all files are published yet, checking again in 10 minutes"
                                            sleep 600
                                        done
                                    '''
                                }
                            }
                        }
                        stage('GSSAPI tarballs') {
                            steps {
                                catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                                    // Private downloads area: reachable only the way pmm3-release uploads to it.
                                    withCredentials([sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', usernameVariable: 'USER')]) {
                                        sh '''
                                            ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com \
                                                "ssh -p 2222 -o StrictHostKeyChecking=no jenkins-deploy.jenkins-deploy.web.r.int.percona.com bash -s -- ${PMM_SERVER_LATEST}" <<'ENDSSH'
                                                cd /data/downloads/private/pmm3-client-gssapi-tarballs
                                                failed=0
                                                for os in ol8 ol9; do
                                                    tarballs=$(ls pmm-client-${1}-*${os}*.tar.gz 2>/dev/null)
                                                    if [ "$(echo "${tarballs}" | grep -c .)" != "1" ]; then
                                                        echo "Expected one ${1} ${os} tarball, found: ${tarballs:-none}" >&2
                                                        failed=1
                                                        continue
                                                    fi
                                                    tarball=${tarballs}
                                                    if [ ! -s "${tarball}.sha256sum" ]; then
                                                        echo "Missing ${tarball}.sha256sum" >&2
                                                        failed=1
                                                        continue
                                                    fi
                                                    expected=$(awk '{print $1}' "${tarball}.sha256sum")
                                                    actual=$(sha256sum "${tarball}" | awk '{print $1}')
                                                    if [ "${expected}" != "${actual}" ]; then
                                                        echo "${tarball}: sha256 ${actual}, .sha256sum says ${expected}" >&2
                                                        failed=1
                                                        continue
                                                    fi
                                                    if ! tar -tzf "${tarball}" | grep -c '/bin/pmm-agent$' >/dev/null; then
                                                        echo "${tarball} has no bin/pmm-agent" >&2
                                                        failed=1
                                                        continue
                                                    fi
                                                    ls -l "${tarball}"
                                                done
                                                exit ${failed}
ENDSSH

                                            for os in ol8 ol9; do
                                                ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com \
                                                    "ssh -p 2222 -o StrictHostKeyChecking=no jenkins-deploy.jenkins-deploy.web.r.int.percona.com 'cat /data/downloads/private/pmm3-client-gssapi-tarballs/pmm-client-${PMM_SERVER_LATEST}-*${os}*.tar.gz'" \
                                                    > gssapi-${os}.tar.gz
                                            done
                                        '''
                                    }
                                    sh '''
                                        for os in ol8 ol9; do
                                            echo "--- ${os} ---"
                                            docker run --rm \
                                                -e VERSION="${PMM_SERVER_LATEST}" \
                                                -v "$(pwd)/gssapi-${os}.tar.gz:/tmp/client.tar.gz:ro" \
                                                "oraclelinux:${os#ol}" bash -ec '
                                                    dnf install -y -q tar gzip findutils krb5-libs cyrus-sasl-lib cyrus-sasl-gssapi >/dev/null
                                                    mkdir /tmp/client
                                                    tar -xzf /tmp/client.tar.gz -C /tmp/client
                                                    bin=$(dirname "$(find /tmp/client -path "*/bin/pmm-agent" | head -1)")
                                                    command -v ldd > /dev/null
                                                    missing=$(for b in "${bin}"/*; do ldd "${b}" 2>/dev/null | grep "not found" | sed "s|^|$(basename "${b}"): |"; done)
                                                    if [ -n "${missing}" ]; then
                                                        echo "Unresolved shared libraries:" >&2
                                                        echo "${missing}" >&2
                                                        exit 1
                                                    fi
                                                    for b in pmm-admin pmm-agent; do
                                                        out=$("${bin}/${b}" --version 2>&1)
                                                        echo "${out}"
                                                        echo "${out}" | grep -qF "${VERSION}" || { echo "${b} does not report ${VERSION}" >&2; exit 1; }
                                                    done
                                                '
                                        done
                                    '''
                                }
                            }
                            post {
                                always {
                                    sh 'rm -f gssapi-ol8.tar.gz gssapi-ol9.tar.gz'
                                }
                            }
                        }
                        stage('Fresh install through get/pmm') {
                            steps {
                                sh 'docker network create pmm-qa'
                                catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                                    sh '''
                                        served() { curl -fsSL https://www.percona.com/get/pmm | sha256sum | awk '{print $1}'; }
                                        expected=$(curl -fsSL https://raw.githubusercontent.com/percona/pmm/main/get-pmm.sh | sha256sum | awk '{print $1}')
                                        if [ "$(served)" != "${expected}" ]; then
                                            echo "percona.com/get/pmm serves a stale get-pmm.sh, refreshing its cache"
                                            curl -fsS https://percona.com/get/make.php > /dev/null
                                            if [ "$(served)" != "${expected}" ]; then
                                                echo "percona.com/get/pmm still differs from get-pmm.sh on percona/pmm main" >&2
                                                exit 1
                                            fi
                                        fi

                                        # get-pmm.sh installs the floating :3 tag, which the release moves.
                                        hub=https://registry.hub.docker.com/v2/repositories/percona/pmm-server/tags
                                        floating=$(curl -fsS "${hub}/3" | jq -r .digest)
                                        released=$(curl -fsS "${hub}/${PMM_SERVER_LATEST}" | jq -r .digest)
                                        echo "percona/pmm-server:3 ${floating}, :${PMM_SERVER_LATEST} ${released}"
                                        if [ "${floating}" != "${released}" ]; then
                                            echo "percona/pmm-server:3 does not point at ${PMM_SERVER_LATEST}" >&2
                                            exit 1
                                        fi

                                        curl -fsSL https://www.percona.com/get/pmm -o get-pmm.sh
                                        bash get-pmm.sh --no-color --name pmm-server-fresh --volume-name pmm-fresh-volume --network-name pmm-qa
                                    '''
                                    waitForContainer('pmm-server-fresh', 'pmm-managed entered RUNNING state')
                                    waitForPmmReady('pmm-server-fresh')
                                    // get-pmm.sh leaves the default admin password.
                                    verifyPmmVersion(env.PMM_SERVER_LATEST, 'admin')
                                    sh '''
                                        updates=$(curl -sk --user admin:admin "https://127.0.0.1/v1/server/updates?force=true")
                                        echo "${updates}" | jq '{update_available, installed: .installed.version, latest: .latest.version}'
                                        if ! echo "${updates}" | jq -e '.update_available == false' >/dev/null; then
                                            echo "A fresh ${PMM_SERVER_LATEST} install should have no update available" >&2
                                            exit 1
                                        fi
                                    '''
                                }
                            }
                            post {
                                always {
                                    sh '''
                                        docker logs pmm-server-fresh > pmm-server-fresh.log 2>&1 || true
                                        docker rm -f pmm-server-fresh || true
                                        docker volume rm pmm-fresh-volume || true
                                    '''
                                    archiveArtifacts artifacts: 'pmm-server-fresh.log', allowEmptyArchive: true
                                }
                            }
                        }
                    }
                    post {
                        always {
                            deleteDir()
                        }
                        // The checks that need no merge passed: the release PRs can open now.
                        success {
                            script {
                                if (params.PMM_QA_GIT_BRANCH == 'main') {
                                    fireReleaseRoutine('post-release-ready', env.PMM_SERVER_LATEST)
                                }
                            }
                        }
                    }
                }
                stage('Docker upgrade') {
                    stages {
                        stage('Wait for the Version Service') {
                            steps {
                                script {
                                    waitFor("the ${env.PMM_SERVER_LATEST} entry in the PROD Version Service (is its PR merged?)", 24) {
                                        fetch('https://check.percona.com/metadata/v2/pmm-server').contains('"imagePath":"percona/pmm-server:' + env.PMM_SERVER_LATEST + '"')
                                    }
                                }
                            }
                        }
                        stage('Upgrade') {
                            agent {
                                label params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64'
                            }
                            stages {
                                stage('Prepare') {
                                    steps {
                                        sh '''
                                            sudo rm -rf /srv/pmm-qa || :
                                            sudo mkdir -p /srv/pmm-qa
                                            pushd /srv/pmm-qa
                                                sudo git clone --single-branch --branch ${PMM_QA_GIT_BRANCH} https://github.com/percona/pmm-qa.git .
                                                sudo chown -R ec2-user:ec2-user .
                                            popd
                                            sudo ln -s /usr/bin/chromium-browser /usr/bin/chromium || :
                                        '''
                                        sh 'docker network create pmm-qa'
                                    }
                                }
                                stage('PROD Version Service') {
                                    steps {
                                        // PMM-T2200 below finds the update through this entry.
                                        sh '''
                                            entry=$(curl -fsS https://check.percona.com/metadata/v2/pmm-server \
                                                | jq -c --arg v "${PMM_SERVER_LATEST}" '.versions[] | select(.version == $v) | .imageInfo')
                                            echo "${entry}" | jq .
                                            digest=$(curl -fsS "https://registry.hub.docker.com/v2/repositories/percona/pmm-server/tags/${PMM_SERVER_LATEST}" | jq -r .digest)
                                            if ! echo "${entry}" | jq -e --arg image "${DOCKER_TAG_UPGRADE}" --arg digest "${digest}" \
                                                '.imagePath == $image and .imageHash == $digest' > /dev/null; then
                                                echo "Version Service entry does not match ${DOCKER_TAG_UPGRADE} ${digest} on Docker Hub" >&2
                                                exit 1
                                            fi
                                            code=$(curl -s -o /dev/null -w "%{http_code}" "https://check.percona.com/release-notes/v1/pmm/${PMM_SERVER_LATEST}")
                                            if [ "${code}" != "200" ]; then
                                                echo "Version Service has no release notes for ${PMM_SERVER_LATEST} (HTTP ${code})" >&2
                                                exit 1
                                            fi
                                        '''
                                    }
                                }
                                stage('Start previous release') {
                                    steps {
                                        sh 'docker volume create pmm-volume'
                                        startPmmServer('pmm-server', env.DOCKER_TAG, 'pmm-volume')
                                        waitForContainer('pmm-server', 'pmm-managed entered RUNNING state')
                                        script {
                                            env.SERVER_IP = "127.0.0.1"
                                            env.PMM_UI_URL = "https://${env.SERVER_IP}/"
                                            env.PMM_URL = "https://admin:${env.ADMIN_PASSWORD}@${env.SERVER_IP}"
                                        }
                                        waitForPmmReady('pmm-server')
                                    }
                                }
                                stage('Install dependencies') {
                                    steps {
                                        sh '''
                                            pushd /srv/pmm-qa/e2e_tests
                                                npm ci
                                                npx playwright install chromium
                                            popd
                                        '''
                                    }
                                }
                                stage('Run pre-upgrade post-release tests') {
                                    steps {
                                        sh '''
                                            pushd /srv/pmm-qa/e2e_tests
                                                export CI=true
                                                npx playwright test --grep "@post-release|@downloads"
                                            popd
                                        '''
                                    }
                                }
                                stage('Docker way upgrade') {
                                    steps {
                                        sh '''
                                            docker stop pmm-server
                                            docker rm pmm-server
                                            docker pull ${DOCKER_TAG_UPGRADE}
                                        '''
                                        startPmmServer('pmm-server', env.DOCKER_TAG_UPGRADE, 'pmm-volume')
                                        sh 'docker ps -a'
                                        waitForPmmReady('pmm-server')
                                        verifyPmmVersion(env.PMM_SERVER_LATEST)
                                    }
                                }
                            }
                            post {
                                always {
                                    sh '''
                                        if [[ -n "${PMM_URL:-}" ]]; then
                                            curl --insecure ${PMM_URL}/logs.zip --output logs.zip || true
                                        fi
                                        docker exec pmm-server cat /srv/logs/pmm-managed.log > pmm-managed-full.log || true
                                        tar -zcvf playwright-report.tar.gz /srv/pmm-qa/e2e_tests/playwright-report || true
                                    '''
                                    archiveArtifacts artifacts: 'logs.zip', allowEmptyArchive: true
                                    archiveArtifacts artifacts: 'pmm-managed-full.log', allowEmptyArchive: true
                                    archiveArtifacts artifacts: 'playwright-report.tar.gz', allowEmptyArchive: true
                                    deleteDir()
                                }
                            }
                        }
                    }
                }
                stage('Helm') {
                    stages {
                        stage('Wait for the charts') {
                            steps {
                                script {
                                    waitForCharts()
                                }
                            }
                        }
                        stage('Helm on minikube') {
                            agent {
                                label params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64'
                            }
                            options {
                                timeout(time: 60, unit: 'MINUTES')
                            }
                            steps {
                                deleteDir()
                                dir('pmm-qa') {
                                    git poll: false, branch: params.PMM_QA_GIT_BRANCH, url: 'https://github.com/percona/pmm-qa.git'
                                }
                                sh '''
                                    git clone --depth 1 https://github.com/bats-core/bats-core.git bats-core

                                    cd pmm-qa/k8s
                                    ./setup_bats_libs.sh
                                    bash -x ./install_k8s_tools.sh --kubectl --helm --minikube --sudo

                                    minikube start --driver=docker
                                    kubectl wait --for=condition=Ready node --all --timeout=180s

                                    export BATS_LIB_PATH="$(pwd)/lib"
                                    ${WORKSPACE}/bats-core/bin/bats --tap helm-post-release.bats
                                '''
                            }
                            post {
                                always {
                                    sh 'minikube delete || true'
                                    deleteDir()
                                }
                            }
                        }
                    }
                }
                stage('HA') {
                    when {
                        expression { params.RUN_HA != false }
                    }
                    stages {
                        stage('Wait for the pmm-ha chart') {
                            steps {
                                script {
                                    waitForCharts()
                                }
                            }
                        }
                        stage('HA builds') {
                            steps {
                                script {
                                    String previousChart = publishedChart(fetch('https://percona.github.io/percona-helm-charts/index.yaml'), 'pmm-ha', env.PMM_SERVER_PREVIOUS)
                                    if (!previousChart) {
                                        error "No published pmm-ha chart ships ${env.PMM_SERVER_PREVIOUS}"
                                    }
                                    echo "HA upgrade: pmm-ha ${previousChart} (${env.DOCKER_TAG}) -> latest published chart (${env.DOCKER_TAG_UPGRADE})"
                                    parallel(
                                        'HA install': {
                                            build job: 'pmm3-ha-upgrade-tests', parameters: [
                                                string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
                                                string(name: 'CLUSTER_TYPE', value: params.CLUSTER_TYPE ?: 'OpenShift'),
                                                string(name: 'RELEASE_DOCKER_VERSION', value: env.DOCKER_TAG_UPGRADE),
                                                booleanParam(name: 'RUN_UPGRADE', value: false),
                                                booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND != false),
                                                string(name: 'HA_TAGS', value: ''),
                                            ]
                                        },
                                        'HA upgrade': {
                                            // "latest" upgrades both charts from the published repo.
                                            build job: 'pmm3-ha-upgrade-tests', parameters: [
                                                string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
                                                string(name: 'CLUSTER_TYPE', value: params.CLUSTER_TYPE ?: 'OpenShift'),
                                                string(name: 'RELEASE_DOCKER_VERSION', value: env.DOCKER_TAG),
                                                string(name: 'CHART_VERSION', value: previousChart),
                                                string(name: 'DOCKER_VERSION', value: env.DOCKER_TAG_UPGRADE),
                                                string(name: 'HELM_CHART_BRANCH', value: 'latest'),
                                                booleanParam(name: 'RUN_UPGRADE', value: true),
                                                booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND != false),
                                                string(name: 'HA_TAGS', value: ''),
                                            ]
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    post {
        always {
            script {
                def result = currentBuild.currentResult
                slackSend botUser: true, channel: '#qa-automation', color: result == 'SUCCESS' ? '#00FF00' : '#FF0000',
                          message: "PMM ${env.PMM_SERVER_LATEST ?: params.PMM_VERSION} post-release tests: ${result}. ${env.BUILD_URL}"
            }
        }
        success {
            script {
                if (params.PMM_QA_GIT_BRANCH == 'main') {
                    node(params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64') {
                        fireReleaseRoutine('post-release-passed', env.PMM_SERVER_LATEST)
                    }
                }
            }
        }
        // Only a main run wakes the Investigator; a branch run is someone's experiment.
        failure {
            script {
                if (params.NOTIFY_INVESTIGATOR != false && params.PMM_QA_GIT_BRANCH == 'main') {
                    def version = env.PMM_SERVER_LATEST ?: params.PMM_VERSION
                    def nodeLabel = params.USE_ONDEMAND != false ? 'agent-amd64-ondemand' : 'agent-amd64'
                    def reportId = "post-release-${currentBuild.number}"
                    def claimed = false
                    node(nodeLabel) {
                        // The claim on the pmm-qa report page is what waitForTriage reads; finding.sh drops it.
                        try {
                            withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GH_TOKEN')]) {
                                withEnv(["REPORT_ID=${reportId}", "VERSION=${version}"]) {
                                    sh '''
                                        set -eu
                                        rm -rf pmm-qa
                                        git clone --depth 1 --single-branch --branch main https://github.com/percona/pmm-qa.git pmm-qa
                                        now=$(date -u +%Y-%m-%dT%H:%M:%SZ)
                                        jq -n --arg id "$REPORT_ID" --arg v "$VERSION" --arg url "$BUILD_URL" --arg at "$now" '{
                                            run_id: $id, date: $at, image_tag: "\\($v) post-release", client_version: $v,
                                            run_url: $url, status: "fail", summary: "post-release tests failed",
                                            jobs: [{source: "jenkins", group: "post-release", name: "pmm3-post-release-testing",
                                                    result: "failure", url: $url, duration_s: null}],
                                            investigations: [],
                                            claims: [{by: "Investigator routine", at: $at, suites: ["post-release"]}]}' > report.json
                                        export PAGES_REMOTE="https://x-access-token:${GH_TOKEN}@github.com/percona/pmm-qa.git"
                                        pmm-qa/nightly/ci/publish_report.sh report.json
                                    '''
                                }
                            }
                            claimed = true
                        } catch (e) {
                            echo "Could not publish the post-release report: ${e.message}"
                        } finally {
                            deleteDir()
                        }
                        fireRoutine('Investigator routine', 'INVESTIGATOR_ROUTINE',
                            "PMM ${version} post-release tests failed: ${env.BUILD_URL}\n\n" +
                            "Find the root cause of each failed stage. For a test or setup bug, fix it, then re-run " +
                            "pmm3-post-release-testing with PMM_VERSION=${version}, PMM_QA_GIT_BRANCH set to your fix branch " +
                            "and NOTIFY_INVESTIGATOR=false until it is green, and only then open the fix PR. That PR joins " +
                            "the release PRs of PMM ${version}. For a product bug, file it in Jira with its cause.\n\n" +
                            "When you finish, publish each root cause to the report, one call per cause, from a percona/pmm-qa checkout:\n" +
                            "  nightly/ci/finding.sh ${reportId} \"Investigator routine\" \"<test bug|setup bug|product bug|unstable>\" " +
                            "\"<one-sentence summary>\" <fix PR for a test or setup bug, Jira URL for a product bug, " +
                            "green re-run URL for unstable> post-release")
                    }
                    // Bounded so a stopped Investigator cannot hold the build; the next release Routine run reads the report.
                    if (claimed && waitForTriage(reportId, nodeLabel, 8)) {
                        node(nodeLabel) { fireReleaseRoutine('post-release-triaged', version) }
                    }
                }
            }
        }
    }
}
