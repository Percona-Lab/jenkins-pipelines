def operatorMap = [
    'percona-server-mongodb-operator': 'psmdb',
    'percona-xtradb-cluster-operator': 'pxc',
    'percona-server-mysql-operator': 'ps',
    'percona-postgresql-operator': 'pg'
]

List<String> parseImages(String rawInput) {
    def images = []
    rawInput.split("\n").each { line ->
        line = line.trim()
        if (!line || line.startsWith('#')) {
            return
        }
        // accept both "KEY=image:tag" and plain "image:tag" lines
        def image = line
        if (line.contains('=')) {
            def parts = line.split('=', 2)
            if (!parts[0].startsWith('IMAGE_')) {
                return
            }
            image = parts[1].trim()
        }
        if (image) {
            images << image
        }
    }
    return images.unique()
}

String generateImageSummary(String filePath) {
    def images = readFile(filePath).trim().split("\n")

    def report = "<h2>Image Summary Report</h2>\n"
    report += "<p><strong>Total Images:</strong> ${images.size()}</p>\n"
    report += "<ul>\n"

    images.each { image ->
        report += "<li>${image}</li>\n"
    }

    report += "</ul>\n"
    return report
}

String getTrivyCveSummary(String reportGlob) {
    int cleanCount = 0
    def rows = []

    findFiles(glob: reportGlob).each { file ->
        def report = readFile(file.path)
        int imageHighCount = report.split('\\[HIGH\\]', -1).size() - 1
        int imageCriticalCount = report.split('\\[CRITICAL\\]', -1).size() - 1
        String imageName = file.name.replaceFirst('^trivy-', '').replaceFirst('\\.xml$', '')

        if (imageCriticalCount > 0 || imageHighCount > 0) {
            rows << [name: imageName, critical: imageCriticalCount, high: imageHighCount]
        } else {
            cleanCount++
        }
    }

    if (rows.isEmpty()) {
        return ''
    }

    rows = sortCveRows(rows)

    int nameWidth = 'IMAGE'.length()
    rows.each { r ->
        if (r.name.length() > nameWidth) {
            nameWidth = r.name.length()
        }
    }
    String header = "${'IMAGE'.padRight(nameWidth)}  ${'CRITICAL'.padLeft(8)}  ${'HIGH'.padLeft(4)}"
    String table = header + '\n'
    rows.each { r ->
        table += "${r.name.padRight(nameWidth)}  ${r.critical.toString().padLeft(8)}  ${r.high.toString().padLeft(4)}\n"
    }

    String cleanNote = cleanCount > 0 ? "_(${cleanCount} other image(s) had 0 HIGH/CRITICAL CVEs)_\n" : ''
    return "\n*CVEs found:*\n```\n${table}```\n${cleanNote}"
}

// @NonCPS: a comparator closure in CPS code is not called correctly by sort.
// Only the sort(Closure) form is allowed by the script sandbox; sort(false, Closure)
// is rejected, so this sorts the caller's list in place.
@NonCPS
List sortCveRows(List rows) {
    rows.sort { a, b ->
        (b.critical <=> a.critical) ?: (b.high <=> a.high) ?: (a.name <=> b.name)
    }
    return rows
}

String getClaircoreBomSummary(String reportGlob) {
    def reports = []
    findFiles(glob: reportGlob).each { file ->
        def content = readFile(file.path).trim()
        if (content) {
            reports << content
        }
    }

    if (reports.isEmpty()) {
        return ''
    }

    return "\n*ClairCore SBOM check failures (Red Hat certification blocker):*\n```\n${reports.join('\n')}\n```\n"
}

String getScanFailuresSummary(String reportGlob) {
    def failed = []
    findFiles(glob: reportGlob).each { file ->
        def content = readFile(file.path).trim()
        if (content) {
            failed << content
        }
    }

    if (failed.isEmpty()) {
        return ''
    }

    return "\n*Failed to scan:*\n```\n${failed.join('\n')}\n```\n"
}

pipeline {
    parameters {
        choice(
            name: 'OPERATOR',
            choices: ['percona-server-mysql-operator', 'percona-server-mongodb-operator', 'percona-xtradb-cluster-operator', 'percona-postgresql-operator'],
            description: 'Operator to use when IMAGES is empty. The latest image versions will be detected automatically.'
        )
        text(
            defaultValue: '',
            description: '''List of images to scan, one per line. Accepts "KEY=image:tag" or plain "image:tag" lines, e.g.:
IMAGE_OPERATOR=percona/percona-server-mysql-operator:1.2.0
IMAGE_MYSQL84=percona/percona-server:8.4.10-10.1''',
            name: 'IMAGES')
    }
    agent {
        label 'docker-x64-min'
    }
    environment {
        TRIVY_VERSION = '0.69.3'
        SCAN_CONCURRENCY = '4'
    }
    options {
        buildDiscarder(logRotator(numToKeepStr: '20'))
        timeout(time: 60, unit: 'MINUTES')
        skipDefaultCheckout()
        disableConcurrentBuilds()
    }

    stages {
        stage('Prepare') {
            steps {
                checkout scm
                sh """
                    set -eu
                    TRIVY_CHECKSUM="1816b632dfe529869c740c0913e36bd1629cb7688bd5634f4a858c1d57c88b75"
                    if ! [ -x /usr/local/bin/trivy ] || ! /usr/local/bin/trivy --version 2>/dev/null | grep -q "Version: \${TRIVY_VERSION}\$" || ! [ -f /usr/local/bin/contrib/junit.tpl ]; then
                        wget --tries=3 -q "https://github.com/aquasecurity/trivy/releases/download/v\${TRIVY_VERSION}/trivy_\${TRIVY_VERSION}_Linux-64bit.tar.gz"
                        echo "\${TRIVY_CHECKSUM}  trivy_\${TRIVY_VERSION}_Linux-64bit.tar.gz" | sha256sum -c -
                        sudo tar zxf "trivy_\${TRIVY_VERSION}_Linux-64bit.tar.gz" -C /usr/local/bin/
                        rm -f "trivy_\${TRIVY_VERSION}_Linux-64bit.tar.gz"
                        test -f /usr/local/bin/contrib/junit.tpl
                    fi

                    if [ -z "${params.IMAGES.trim() ? 'provided' : ''}" ] && ! command -v uv >/dev/null 2>&1; then
                        curl -LsSf --retry 3 https://astral.sh/uv/install.sh | sh
                    fi
                """
                withCredentials([usernamePassword(credentialsId: 'hub.docker.com', passwordVariable: 'PASS', usernameVariable: 'USER')]) {
                    sh '''
                        set -eu
                        TRIVY_CACHE_DIR="/mnt/jenkins/trivy-${JOB_NAME}/"
                        /usr/local/bin/trivy -q --cache-dir "$TRIVY_CACHE_DIR" image --download-db-only
                        /usr/local/bin/trivy -q --cache-dir "$TRIVY_CACHE_DIR" image --download-java-db-only
                        sg docker -c '
                            set -e
                            trap "docker logout >/dev/null 2>&1 || true" EXIT
                            echo "$PASS" | docker login -u "$USER" --password-stdin
                            docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -e GOCACHE=/tmp/gocache -e GOPATH=/tmp/gopath -v "$WORKSPACE/cloud/scripts/check-claircore-bom:/src" -v "$WORKSPACE:/out" -w /src golang:1.26-alpine sh -c "CGO_ENABLED=0 go build -o /out/check-claircore-bom ."
                        '
                    '''
                }
            }
        }

        stage('Scan images') {
            steps {
                script {
                    def images = parseImages(params.IMAGES)
                    def isCustom = !images.isEmpty()
                    if (!isCustom) {
                        sh """
                            export PATH="\$HOME/.local/bin:\$PATH"
                            OPERATOR_REPO='percona/${params.OPERATOR}'
                            OPERATOR_KEY='${operatorMap[params.OPERATOR]}'
                            OPERATOR_VERSION=\$(uv run -q --with requests --with packaging python3 - "\$OPERATOR_REPO" <<'PY'
import importlib.util
import sys

spec = importlib.util.spec_from_file_location("generate_release_images_file", "cloud/scripts/generate_release_images_file.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

version = module.fetch_dockerhub_tag(sys.argv[1])
if not version:
    raise SystemExit(f"Could not find latest tag for {sys.argv[1]}")
print(version)
PY
                            )
                            uv run -q --with requests --with packaging cloud/scripts/generate_release_images_file.py "\$OPERATOR_KEY" "\$OPERATOR_VERSION"
                        """
                        archiveArtifacts artifacts: 'release_versions.txt', allowEmptyArchive: false, fingerprint: true
                        images = parseImages(readFile('release_versions.txt'))
                    }
                    if (images.isEmpty()) {
                        error('No images found in IMAGES or generated release_versions.txt')
                    }

                    env.SCAN_TARGET = isCustom ? 'custom' : operatorMap[params.OPERATOR]
                    env.IMAGE_COUNT = images.size().toString()
                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${env.SCAN_TARGET} (${images.size()} images)"

                    writeFile(file: 'list-of-images.txt', text: images.join("\n") + "\n")

                    withCredentials([usernamePassword(credentialsId: 'hub.docker.com', passwordVariable: 'PASS', usernameVariable: 'USER')]) {
                        sh '''
                            set -eu
                            export TRIVY_CACHE_DIR="/mnt/jenkins/trivy-${JOB_NAME}/"

                            cat <<'EOF' > "$WORKSPACE/scan-one.sh"
#!/bin/sh
set -eu
IMAGE="$1"
IMAGE_ID=$(printf '%s' "$IMAGE" | sed 's#[/:]#-#g')
TrivyLog="$WORKSPACE/trivy-${IMAGE_ID}.xml"
ClairBomLog="$WORKSPACE/claircore-bom-${IMAGE_ID}.txt"
FailLog="$WORKSPACE/scan-failed-${IMAGE_ID}.txt"
CID=""

cleanup() {
    if [ -n "$CID" ]; then
        docker rm -f "$CID" >/dev/null 2>&1 || true
    fi
    docker rmi "$IMAGE" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "Scanning $IMAGE"
if ! docker pull -q "$IMAGE"; then
    echo "$IMAGE (docker pull failed)" > "$FailLog"
    exit 0
fi

if ! /usr/local/bin/trivy -q \
    --cache-dir "$TRIVY_CACHE_DIR" \
    image \
    --cache-backend memory \
    --image-src docker \
    --skip-db-update \
    --skip-java-db-update \
    --format template \
    --template @/usr/local/bin/contrib/junit.tpl \
    -o "$TrivyLog" \
    --timeout 10m0s \
    --ignore-unfixed \
    --exit-code 0 \
    --severity HIGH,CRITICAL \
    "$IMAGE"; then
    echo "$IMAGE (trivy scan failed)" > "$FailLog"
    exit 0
fi

perl -pi -e 's/<testcase classname="/<testcase classname="'"$IMAGE_ID"' :: /g; s/<testcase name="/<testcase name="'"$IMAGE_ID"' :: /g' "$TrivyLog"

CID=$(docker create "$IMAGE" /)
docker export "$CID" | "$WORKSPACE/check-claircore-bom" -tar -image "$IMAGE" -out "$ClairBomLog" || true
echo "Finished $IMAGE"
EOF
                            chmod +x "$WORKSPACE/scan-one.sh"

                            sg docker -c '
                                set -e
                                trap "docker logout >/dev/null 2>&1 || true" EXIT
                                echo "$PASS" | docker login -u "$USER" --password-stdin
                                xargs -P "$SCAN_CONCURRENCY" -n 1 "$WORKSPACE/scan-one.sh" < "$WORKSPACE/list-of-images.txt"
                            '
                        '''
                    }

                    def failedScans = findFiles(glob: 'scan-failed-*.txt')
                    if (failedScans.length > 0) {
                        error("Failed to scan ${failedScans.length} image(s). See Slack/build log for details.")
                    }
                    if (findFiles(glob: 'claircore-bom-*.txt').length > 0) {
                        currentBuild.result = 'UNSTABLE'
                    }
                }
            }
            post {
                always {
                    junit allowEmptyResults: true, skipPublishingChecks: true, testResults: "trivy-*.xml"
                    archiveArtifacts artifacts: "trivy-*.xml,claircore-bom-*.txt,scan-failed-*.txt", allowEmptyArchive: true
                }
            }
        }
    }

    post {
        always {
            script {
                if (fileExists('list-of-images.txt')) {
                    def summary = generateImageSummary('list-of-images.txt')

                    addSummary(icon: 'symbol-aperture-outline plugin-ionicons-api',
                        text: summary
                    )
                    writeFile(file: 'image-summary.html', text: summary)
                }
            }
        }
        success {
            script {
                def target = env.SCAN_TARGET ? "`${env.SCAN_TARGET}` (${env.IMAGE_COUNT} images)" : params.OPERATOR
                def trivySummary = getTrivyCveSummary('trivy-*.xml')
                def claircoreSummary = getClaircoreBomSummary('claircore-bom-*.txt')
                def findings = "${trivySummary}${claircoreSummary}"
                if (findings) {
                    slackSend channel: '#cloud-dev-ci', color: '#F6F930', message: "Image vulnerability scan finished with findings for ${target}: ${env.BUILD_URL}${findings}"
                } else {
                    slackSend channel: '#cloud-dev-ci', color: '#00FF00', message: "Image vulnerability scan finished for ${target}, no HIGH/CRITICAL CVEs or ClairCore SBOM issues found: ${env.BUILD_URL}"
                }
            }
        }
        unstable {
            script {
                def target = env.SCAN_TARGET ? "`${env.SCAN_TARGET}` (${env.IMAGE_COUNT} images)" : params.OPERATOR
                def trivySummary = getTrivyCveSummary('trivy-*.xml')
                def claircoreSummary = getClaircoreBomSummary('claircore-bom-*.txt')
                slackSend channel: '#cloud-dev-ci', color: '#F6F930', message: "Image vulnerability scan unstable for ${target}: ${env.BUILD_URL}${trivySummary}${claircoreSummary}"
            }
        }
        failure {
            script {
                def target = env.SCAN_TARGET ? "`${env.SCAN_TARGET}` (${env.IMAGE_COUNT} images)" : params.OPERATOR
                def trivySummary = getTrivyCveSummary('trivy-*.xml')
                def claircoreSummary = getClaircoreBomSummary('claircore-bom-*.txt')
                def scanFailures = getScanFailuresSummary('scan-failed-*.txt')
                slackSend channel: '#cloud-dev-ci', color: '#FF0000', message: "Image vulnerability scan failed for ${target}: ${env.BUILD_URL}${scanFailures}${trivySummary}${claircoreSummary}"
            }
        }
        cleanup {
            sh '''
                docker logout || true
                sudo docker rmi -f $(sudo docker images -q) || true
            '''
            deleteDir()
        }
    }
}
