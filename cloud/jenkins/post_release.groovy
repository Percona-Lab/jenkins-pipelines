def operatorMap = [
    'percona-server-mongodb-operator': 'psmdb',
    'percona-xtradb-cluster-operator': 'pxc',
    'percona-server-mysql-operator': 'ps',
    'percona-postgresql-operator': 'pg'
]

def postTagRepos = [
    [name: 'percona-docker', repo: 'percona/percona-docker'],
    [name: 'jenkins-pipelines', repo: 'Percona-Lab/jenkins-pipelines']
]

def tagResults = []
def mainSyncStatus = ''
def mainPrUrl = ''
def confirmStatus = ''

def buildPostReleaseSummary(String header, Map ctx) {
    def lines = [
        header,
        "*Operator:* ${ctx.operator} `v${ctx.version}`"
    ]
    if (ctx.tagResults) {
        lines << "*Tags (`${ctx.postTag}`):* ${ctx.tagResults.join(' · ')}"
    }
    if (ctx.mainPrUrl) {
        lines << "*Main Sync:* <${ctx.mainPrUrl}|Create PR to main>"
    } else if (ctx.mainSyncStatus) {
        lines << "*Main Sync:* ${ctx.mainSyncStatus.replace('_', ' ')}"
    }
    if (ctx.confirmStatus) {
        lines << "*Confirm Post-Release:* ${ctx.confirmStatus} · <${ctx.buildUrl}artifact/confirm-release-post-report.txt|Report>"
    }
    lines << "*Build:* <${ctx.buildUrl}|#${ctx.buildNumber}>"
    return lines.join('\n')
}

pipeline {
    agent {
        label 'docker-x64-min'
    }

    parameters {
        choice(
            name: 'OPERATOR',
            choices: [
                'percona-server-mongodb-operator',
                'percona-xtradb-cluster-operator',
                'percona-server-mysql-operator',
                'percona-postgresql-operator'
            ],
            description: 'Select the operator'
        )
        string(
            name: 'VERSION',
            defaultValue: '',
            description: 'Released version string (e.g., 1.24.0)'
        )
        choice(
            name: 'TAG_REPOS',
            choices: ['YES', 'NO'],
            description: 'Tag percona-docker and jenkins-pipelines with <abbrev>-operator-<VERSION>'
        )
        choice(
            name: 'CREATE_OPERATOR_MAIN_PR',
            choices: ['YES', 'NO'],
            description: 'Create branch merging release-<VERSION> back into main for PR'
        )
        choice(
            name: 'RUN_CONFIRM_RELEASE',
            choices: ['YES', 'NO'],
            description: 'Run confirm-release.py --stage post after post-release actions'
        )
    }

    environment {
        RELEASE_BRANCH = "release-${params.VERSION}"
    }

    options {
        buildDiscarder(logRotator(numToKeepStr: '10'))
        timeout(time: 15, unit: 'MINUTES')
        skipDefaultCheckout()
    }

    stages {
        stage('Validate Parameters') {
            steps {
                script {
                    if (!params.VERSION || !(params.VERSION ==~ /^\d+\.\d+\.\d+$/)) {
                        error("VERSION must follow semantic versioning format (x.y.z). Provided: ${params.VERSION}")
                    }

                    def abbrev = operatorMap[params.OPERATOR]
                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${abbrev} v${params.VERSION} (post)"

                    env.OPERATOR_ABBREV = abbrev
                    env.POST_TAG = "${abbrev}-operator-${params.VERSION}"
                    env.OPERATOR_REPO = "percona/${params.OPERATOR}"
                    env.OPERATOR_REPO_URL = "https://github.com/${env.OPERATOR_REPO}.git"

                    echo "Verifying tag v${params.VERSION} exists in ${env.OPERATOR_REPO}..."
                    sh '''
                        set -eu
                        if ! git ls-remote --exit-code --tags "$OPERATOR_REPO_URL" "refs/tags/v${VERSION}" >/dev/null 2>&1; then
                            echo "Tag v${VERSION} was not found in ${OPERATOR_REPO}. Cannot run post-release." >&2
                            exit 1
                        fi
                        echo "Tag v${VERSION} found ✓"
                    '''
                }
            }
        }

        stage('Tag Repositories') {
            when {
                expression { params.TAG_REPOS == 'YES' }
            }
            steps {
                script {
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_TOKEN')]) {
                        for (entry in postTagRepos) {
                            def repoName = entry.name
                            def repoSlug = entry.repo
                            def repoUrl = "https://github.com/${repoSlug}.git"
                            def tagUrl = "https://github.com/${repoSlug}/releases/tag/${env.POST_TAG}"

                            def status = sh(
                                script: """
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

                                    if git ls-remote --exit-code --tags "${repoUrl}" "refs/tags/${env.POST_TAG}" >/dev/null 2>&1; then
                                        echo "already_exists"
                                        exit 0
                                    fi

                                    rm -rf "tag-${repoName}"
                                    git clone --depth 1 "${repoUrl}" "tag-${repoName}" >/dev/null 2>&1
                                    cd "tag-${repoName}"
                                    git config user.email "jenkins@percona.com"
                                    git config user.name "JNKPercona"
                                    git tag -a "${env.POST_TAG}" -m "Release ${params.OPERATOR} ${params.VERSION}"
                                    git push origin "refs/tags/${env.POST_TAG}" >/dev/null 2>&1
                                    echo "tagged"
                                """,
                                returnStdout: true
                            ).trim()

                            echo "${repoSlug}: ${env.POST_TAG} -> ${status}"
                            tagResults << "<${tagUrl}|${repoName}> (${status == 'tagged' ? 'created' : 'exists'})"
                        }
                    }
                }
            }
        }

        stage('Sync Release Branch to Main') {
            when {
                expression { params.CREATE_OPERATOR_MAIN_PR == 'YES' }
            }
            steps {
                script {
                    def syncBranch = "post-release-${params.VERSION}"
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_TOKEN')]) {
                        def result = sh(
                            script: """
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

                                if ! git ls-remote --exit-code --heads "${env.OPERATOR_REPO_URL}" "${env.RELEASE_BRANCH}" >/dev/null 2>&1; then
                                    echo "no_release_branch"
                                    exit 0
                                fi

                                rm -rf operator-sync
                                git clone --branch main --single-branch "${env.OPERATOR_REPO_URL}" operator-sync >/dev/null 2>&1
                                cd operator-sync
                                git config user.email "jenkins@percona.com"
                                git config user.name "JNKPercona"
                                git fetch origin "${env.RELEASE_BRANCH}:refs/remotes/origin/${env.RELEASE_BRANCH}" >/dev/null 2>&1

                                if git merge-base --is-ancestor "origin/${env.RELEASE_BRANCH}" HEAD; then
                                    echo "already_merged"
                                    exit 0
                                fi

                                git checkout -b "${syncBranch}" >/dev/null 2>&1
                                if ! git merge --no-ff "origin/${env.RELEASE_BRANCH}" -m "Merge ${env.RELEASE_BRANCH} into main" >/dev/null 2>&1; then
                                    git merge --abort || true
                                    echo "conflict"
                                    exit 0
                                fi

                                git push -f origin "${syncBranch}" >/dev/null 2>&1
                                echo "pushed"
                            """,
                            returnStdout: true
                        ).trim()

                        mainSyncStatus = result
                        if (result == 'pushed') {
                            mainPrUrl = "https://github.com/${env.OPERATOR_REPO}/compare/main...${syncBranch}?expand=1"
                            echo "Pushed ${syncBranch}; PR link: ${mainPrUrl}"
                        } else if (result == 'conflict') {
                            echo "Merge conflict merging ${env.RELEASE_BRANCH} into main — resolve manually"
                            currentBuild.result = 'UNSTABLE'
                        } else {
                            echo "Sync skipped: ${result}"
                        }
                    }
                }
            }
        }

        stage('Confirm Post-Release') {
            when {
                expression { params.RUN_CONFIRM_RELEASE == 'YES' }
            }
            steps {
                dir('pipeline-repo') {
                    checkout scm
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_TOKEN')]) {
                        script {
                            def exitCode = sh(
                                script: """
                                    set -eu
                                    export PATH="\$HOME/.local/bin:\$PATH"
                                    if ! command -v uv >/dev/null 2>&1; then
                                        curl -LsSf --retry 3 https://astral.sh/uv/install.sh | sh
                                    fi
                                    uv run -q --with pyyaml cloud/scripts/confirm-release.py \\
                                        --stage post \\
                                        "${env.OPERATOR_ABBREV}" \\
                                        "${params.VERSION}" \\
                                        > "${env.WORKSPACE}/confirm-release-post-report.txt"
                                """,
                                returnStatus: true
                            )
                            def report = readFile("${env.WORKSPACE}/confirm-release-post-report.txt")
                            echo report
                            confirmStatus = (exitCode == 0) ? 'IN SYNC' : 'OUT OF SYNC'
                            if (exitCode != 0) {
                                currentBuild.result = 'UNSTABLE'
                            }
                        }
                    }
                }
                archiveArtifacts artifacts: 'confirm-release-post-report.txt', allowEmptyArchive: true
            }
        }
    }

    post {
        success {
            script {
                def message = buildPostReleaseSummary(':white_check_mark: *Post-Release Completed*', [
                    operator: params.OPERATOR,
                    version: params.VERSION,
                    postTag: env.POST_TAG,
                    tagResults: tagResults,
                    mainPrUrl: mainPrUrl,
                    mainSyncStatus: mainSyncStatus,
                    confirmStatus: confirmStatus,
                    buildUrl: env.BUILD_URL,
                    buildNumber: env.BUILD_NUMBER
                ])
                slackSend(channel: '#cloud-dev-ci', color: 'good', message: message)
            }
        }
        unstable {
            script {
                def message = buildPostReleaseSummary(':warning: *Post-Release Completed with Attention Needed*', [
                    operator: params.OPERATOR,
                    version: params.VERSION,
                    postTag: env.POST_TAG,
                    tagResults: tagResults,
                    mainPrUrl: mainPrUrl,
                    mainSyncStatus: mainSyncStatus,
                    confirmStatus: confirmStatus,
                    buildUrl: env.BUILD_URL,
                    buildNumber: env.BUILD_NUMBER
                ])
                slackSend(channel: '#cloud-dev-ci', color: '#FFA500', message: message)
            }
        }
        aborted {
            script {
                def message = """
                    :warning: *Post-Release Build Aborted*
                    *Operator:* ${params.OPERATOR} `v${params.VERSION}`
                    *Build:* <${env.BUILD_URL}|#${env.BUILD_NUMBER}>
                """.stripIndent().trim()
                slackSend(channel: '#cloud-dev-ci', color: '#FFA500', message: message)
            }
        }
        failure {
            script {
                def message = """
                    :x: *Post-Release Build Failed*
                    *Operator:* ${params.OPERATOR} `v${params.VERSION}`
                    *Build:* <${env.BUILD_URL}|#${env.BUILD_NUMBER}>
                """.stripIndent().trim()
                slackSend(channel: '#cloud-dev-ci', color: '#FF0000', message: message)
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
