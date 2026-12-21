def operatorMap = [
    'percona-server-mongodb-operator': 'psmdb',
    'percona-xtradb-cluster-operator': 'pxc',
    'percona-server-mysql-operator': 'ps',
    'percona-postgresql-operator': 'pg'
]

pipeline {
    agent {
        label 'docker-x64-min'
    }

    parameters {
        choice(
            name: 'OPERATOR',
            choices: ['percona-server-mongodb-operator', 'percona-xtradb-cluster-operator', 'percona-server-mysql-operator', 'percona-postgresql-operator'],
            description: 'Select the operator'
        )
        string(
            name: 'VERSION',
            defaultValue: '',
            description: 'Version string for the release (e.g., 1.2.3)'
        )
        string(
            name: 'PREVIOUS_VERSION',
            defaultValue: '',
            description: 'Previous Version string for the Version Service to be based in(e.g., 1.2.3)'
        )
        choice(
            name: 'CREATE_BRANCH',
            choices: ['NO', 'YES'],
            description: 'Create a new release branch?'
        )
        choice(
            name: 'RUN_VULN_SCAN',
            choices: ['YES', 'NO'],
            description: 'Trigger vulnerability scan for release images?'
        )
    }

    environment {
        RELEASE_BRANCH = "release-${params.VERSION}"
    }

    options {
        buildDiscarder(logRotator(numToKeepStr: '10'))
        timeout(time: 10, unit: 'MINUTES')
        skipDefaultCheckout()
    }

    stages {
        stage('Validate Parameters') {
            steps {
                script {
                    if (!params.VERSION || !(params.VERSION ==~ /^\d+\.\d+\.\d+$/)) {
                        error("VERSION must follow semantic versioning format (x.y.z). Provided: ${params.VERSION}")
                    }

                    if (!params.PREVIOUS_VERSION || !(params.PREVIOUS_VERSION ==~ /^\d+\.\d+\.\d+$/)) {
                        error("PREVIOUS_VERSION must follow semantic versioning format (x.y.z). Provided: ${params.PREVIOUS_VERSION}")
                    }

                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${operatorMap[params.OPERATOR]} v${params.VERSION}"

                    def repoPath = "percona/${params.OPERATOR}"
                    env.REPO_PATH = repoPath
                    env.GIT_REPO_URL = "https://github.com/${repoPath}.git"
                    env.VS_REPO_URL = "https://github.com/Percona-Lab/percona-version-service.git"
                    env.VS_FILE_NAME = "operator.${params.VERSION}.${operatorMap[params.OPERATOR]}-operator.json"
                    env.VS_DEP_FILE_NAME = "operator.${params.VERSION}.${operatorMap[params.OPERATOR]}-operator.dep.json"
                    env.VS_BRANCH = "release-${operatorMap[params.OPERATOR]}-${params.VERSION}"

                    echo "Validating version v${params.VERSION} for ${params.OPERATOR}..."

                    sh '''
                        set -eu
                        REMOTE_TAGS=$(git ls-remote --tags --refs "$GIT_REPO_URL" 'v*')
                        TAGS=$(printf '%s\\n' "$REMOTE_TAGS" | awk -F'refs/tags/v' '{print $2}' | grep -E '^[0-9]+\\.[0-9]+\\.[0-9]+$' || true)

                        if [ -z "$TAGS" ]; then
                            echo "No existing releases found in repository. Cannot proceed without a baseline release to compare against." >&2
                            exit 1
                        fi

                        if printf '%s\\n' "$TAGS" | grep -qx "$VERSION"; then
                            echo "Version v${VERSION} already exists in repository tags." >&2
                            exit 1
                        fi

                        LATEST=$(printf '%s\\n' "$TAGS" | sort -V | tail -1)
                        HIGHEST=$(printf '%s\\n%s\\n' "$LATEST" "$VERSION" | sort -V | tail -1)
                        if [ "$HIGHEST" != "$VERSION" ]; then
                            echo "New version v${VERSION} must be greater than latest release v${LATEST}" >&2
                            exit 1
                        fi
                        echo "Version v${VERSION} > v${LATEST} ✓"
                    '''
                }
            }
        }
        stage('Checkout Pipeline Repository') {
            steps {
                deleteDir()
                checkout scm
            }
        }
        stage('Install dependencies') {
            steps {
                sh '''
                    set -eu
                    export PATH="$HOME/.local/bin:$PATH"
                    mkdir -p "$HOME/.local/bin"

                    if ! command -v uv >/dev/null 2>&1; then
                        curl -LsSf --retry 3 https://astral.sh/uv/install.sh | sh
                    fi

                    if [ "$CREATE_BRANCH" = "YES" ]; then
                        if ! command -v ruby >/dev/null 2>&1; then
                            sudo dnf install -y ruby
                        fi

                        GO_VERSION=$(curl -fsSL --retry 3 'https://go.dev/VERSION?m=text' | head -1)
                        curl -fsSL --retry 3 -o "${GO_VERSION}.linux-amd64.tar.gz" "https://go.dev/dl/${GO_VERSION}.linux-amd64.tar.gz"
                        tar -xzf "${GO_VERSION}.linux-amd64.tar.gz"
                        rm -f "${GO_VERSION}.linux-amd64.tar.gz"

                        curl -fsSL --retry 3 -o "$HOME/.local/bin/yq" https://github.com/mikefarah/yq/releases/latest/download/yq_linux_amd64
                        chmod +x "$HOME/.local/bin/yq"
                    fi
                '''
            }
        }
        stage('Fetch release images') {
            steps {
                script {
                    echo 'Generating release images file'
                    sh """
                        export PATH="\$HOME/.local/bin:\$PATH"
                        uv run -q --with requests --with packaging cloud/scripts/generate_release_images_file.py ${operatorMap[params.OPERATOR]} ${params.VERSION}
                        uv run -q --with requests cloud/scripts/generate_image_digests.py release_versions.txt release_image_digests.txt
                    """
                    archiveArtifacts artifacts: 'release_versions.txt, release_image_digests.txt', allowEmptyArchive: false, fingerprint: true
                }
            }
        }
        stage('Trigger Vulnerability Scan') {
            when {
                expression { params.RUN_VULN_SCAN == 'YES' }
            }
            steps {
                script {
                    def operatorImageExists = sh(
                        script: "curl -fsSL 'https://hub.docker.com/v2/repositories/percona/${params.OPERATOR}/tags/${params.VERSION}' >/dev/null 2>&1",
                        returnStatus: true
                    ) == 0

                    def imageLines = readFile('release_versions.txt')
                        .readLines()
                        .findAll { it.startsWith('IMAGE_') }

                    if (!operatorImageExists) {
                        echo "Operator image percona/${params.OPERATOR}:${params.VERSION} is not on Docker Hub yet; skipping it in vulnerability scan"
                        imageLines = imageLines.findAll { !it.startsWith('IMAGE_OPERATOR=') }
                    }

                    if (imageLines) {
                        build(
                            job: 'operators-vuln-scan',
                            wait: false,
                            propagate: false,
                            parameters: [
                                string(name: 'OPERATOR', value: params.OPERATOR),
                                text(name: 'IMAGES', value: imageLines.join('\n'))
                            ]
                        )
                    } else {
                        echo 'No images to scan; skipping vulnerability scan trigger'
                    }
                }
            }
        }
        stage('Generate VS JSON files') {
            steps {
                script {
                    sh """
                        export PATH="\$HOME/.local/bin:\$PATH"
                        uv run -q --with requests cloud/scripts/generate_vs.py release release_versions.txt ${params.PREVIOUS_VERSION} ${env.VS_FILE_NAME}
                    """
                    archiveArtifacts artifacts: "${env.VS_FILE_NAME}, ${env.VS_DEP_FILE_NAME}", allowEmptyArchive: false, fingerprint: true
                }
            }
        }
        stage('Generate Test Plan') {
            steps {
                sh """
                    export PATH="\$HOME/.local/bin:\$PATH"
                    uv run -q --with requests cloud/scripts/generate_test_plan.py release_versions.txt
                """
                archiveArtifacts artifacts: 'test_plan.json, test_plan.md', allowEmptyArchive: false, fingerprint: true
            }
        }
        stage('Create Operator Release Branch') {
            when {
                expression { params.CREATE_BRANCH == 'YES' }
            }
            steps {
                dir('operator-repo') {
                    script {
                        echo 'Checking out operator repository...'
                        checkout([
                            $class: 'GitSCM',
                            branches: [[name: '*/main']],
                            extensions: [
                                [$class: 'CleanBeforeCheckout'],
                                [$class: 'CloneOption', depth: 1, noTags: true, shallow: true]
                            ],
                            userRemoteConfigs: [[
                                url: env.GIT_REPO_URL
                            ]]
                        ])
                        sh "cp ../release_versions.txt e2e-tests/release_versions"
                        echo "Creating release branch: ${env.RELEASE_BRANCH}"
                        sh "git checkout -b ${env.RELEASE_BRANCH}"
                        sh """
                            export GOPATH="\$WORKSPACE/gopath"
                            export PATH="\$HOME/.local/bin:\$WORKSPACE/go/bin:\$GOPATH/bin:\$PATH"
                            make release VERSION=${params.VERSION} IMAGE_TAG_BASE=percona/${params.OPERATOR}
                        """
                    }
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_TOKEN')]) {
                        script {
                            def updateBranch = "${env.RELEASE_BRANCH}-update_versions"
                            echo "Creating branch '${updateBranch}' and committing changes..."
                            sh """
                                set -eu
                                ASKPASS=\$(mktemp)
                                trap 'rm -f "\$ASKPASS"' EXIT
                                chmod 700 "\$ASKPASS"
                                cat <<'EOF' > "\$ASKPASS"
#!/bin/sh
case "\$1" in
    *Username*) echo "x-access-token" ;;
    *Password*) echo "\$GITHUB_TOKEN" ;;
esac
EOF
                                export GIT_ASKPASS="\$ASKPASS"
                                export GIT_TERMINAL_PROMPT=0

                                git config user.email "jenkins@percona.com"
                                git config user.name "JNKPercona"
                                if git ls-remote --exit-code --heads origin ${env.RELEASE_BRANCH} >/dev/null 2>&1; then
                                    echo "Release branch ${env.RELEASE_BRANCH} already exists on origin"
                                else
                                    git push origin ${env.RELEASE_BRANCH}
                                fi
                                git checkout -b ${updateBranch}

                                git add .
                                if ! git diff --cached --exit-code; then
                                    git commit -m "Update images for ${params.VERSION} release"
                                    git push origin ${updateBranch}
                                    echo "Changes pushed to ${updateBranch}"
                                    echo "Please create a PR from ${updateBranch} to ${env.RELEASE_BRANCH}"
                                else
                                    echo "No changes to commit"
                                fi
                            """
                        }
                    }
                }
            }
        }
        stage('Create Version Service Branch') {
            when {
                expression { params.CREATE_BRANCH == 'YES' }
            }
            steps {
                dir('version-service-repo') {
                    script {
                        echo 'Checking out version service repository...'
                        checkout([
                            $class: 'GitSCM',
                            branches: [[name: '*/main']],
                            extensions: [
                                [$class: 'CleanBeforeCheckout'],
                                [$class: 'CloneOption', depth: 1, noTags: true, shallow: true]
                            ],
                            userRemoteConfigs: [[
                                url: env.VS_REPO_URL
                            ]]
                        ])
                        sh """
                            cp "../${env.VS_FILE_NAME}" "sources/${env.VS_FILE_NAME}"
                            cp "../${env.VS_DEP_FILE_NAME}" "sources/${env.VS_DEP_FILE_NAME}"
                        """
                    }
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_TOKEN')]) {
                        script {
                            echo "Creating branch '${env.VS_BRANCH}' and committing changes..."
                            sh """
                                set -eu
                                ASKPASS=\$(mktemp)
                                trap 'rm -f "\$ASKPASS"' EXIT
                                chmod 700 "\$ASKPASS"
                                cat <<'EOF' > "\$ASKPASS"
#!/bin/sh
case "\$1" in
    *Username*) echo "x-access-token" ;;
    *Password*) echo "\$GITHUB_TOKEN" ;;
esac
EOF
                                export GIT_ASKPASS="\$ASKPASS"
                                export GIT_TERMINAL_PROMPT=0

                                git config user.email "jenkins@percona.com"
                                git config user.name "JNKPercona"
                                git checkout -b ${env.VS_BRANCH}

                                git add sources/${env.VS_FILE_NAME} sources/${env.VS_DEP_FILE_NAME}
                                if ! git diff --cached --exit-code; then
                                    git commit -m "Update ${operatorMap[params.OPERATOR].toUpperCase()} operator versions for ${params.VERSION} release"
                                    git push origin ${env.VS_BRANCH}
                                    echo "Changes pushed to ${env.VS_BRANCH}"
                                else
                                    echo "No changes to commit"
                                fi
                            """
                        }
                    }
                }
            }
        }
    }

    post {
        success {
            script {
                def updateBranch = "${env.RELEASE_BRANCH}-update_versions"
                def artifactBase = "${env.BUILD_URL}artifact"
                def artifactsLine = "<${artifactBase}/release_versions.txt|release_versions.txt> · <${artifactBase}/release_image_digests.txt|digests> · <${artifactBase}/test_plan.md|test_plan.md> · <${artifactBase}/${env.VS_FILE_NAME}|VS JSON>"
                def message
                if (params.CREATE_BRANCH == 'YES') {
                    def operatorPrUrl = "https://github.com/${env.REPO_PATH}/compare/${env.RELEASE_BRANCH}...${updateBranch}?expand=1"
                    def vsPrUrl = "https://github.com/Percona-Lab/percona-version-service/compare/main...${env.VS_BRANCH}?expand=1"
                    message = """
                        :white_check_mark: *Pre-Release Build Successful*
                        *Version:* ${params.VERSION}
                        *Operator:* ${params.OPERATOR}
                        *Release Branch:* `${env.RELEASE_BRANCH}`
                        *PRs:* <${operatorPrUrl}|Create Operator PR> · <${vsPrUrl}|Create Version Service PR>
                        *Artifacts:* ${artifactsLine}
                        *Build:* <${env.BUILD_URL}|#${env.BUILD_NUMBER}>
                    """.stripIndent().trim()
                } else {
                    message = """
                        :white_check_mark: *Pre-Release Build Successful (No Branch Creation)*
                        *Version:* ${params.VERSION}
                        *Operator:* ${params.OPERATOR}
                        *Artifacts:* ${artifactsLine}
                        *Build:* <${env.BUILD_URL}|#${env.BUILD_NUMBER}>
                        *Note:* Generated artifacts only. Branch creation was skipped by request.
                    """.stripIndent().trim()
                }

                slackSend(channel: '#cloud-dev-ci', color: 'good', message: message)
            }
        }
        aborted {
            script {
                def message = """
                    :warning: *Pre-Release Build Aborted*
                    *Version:* ${params.VERSION}
                    *Operator:* ${params.OPERATOR}
                    *Build:* ${env.BUILD_URL}
                """.stripIndent()

                slackSend channel: '#cloud-dev-ci', color: '#FFA500', message: message
            }
        }
        failure {
            script {
                def message = """
                    :x: *Pre-Release Build Failed*
                    *Version:* ${params.VERSION}
                    *Operator:* ${params.OPERATOR}
                    *Release Branch:* ${env.RELEASE_BRANCH}
                    *Build:* ${env.BUILD_URL}
                """.stripIndent()

                slackSend channel: '#cloud-dev-ci', color: '#FF0000', message: message
            }
        }
        always {
            script {
                try {
                    deleteDir()
                } catch (Exception exc) {
                    echo "Workspace cleanup skipped: ${exc.message}"
                }
            }
        }
    }
}
