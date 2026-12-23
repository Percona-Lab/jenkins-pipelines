def operatorMap = [
    'percona-server-mongodb-operator': 'psmdb',
    'percona-xtradb-cluster-operator': 'pxc',
    'percona-server-mysql-operator': 'ps',
    'percona-postgresql-operator': 'pg'
]

def checkoutIfBranchExists(String repoUrl, String branch, String targetDir) {
    def exists = sh(
        script: "git ls-remote --exit-code --heads '${repoUrl}' 'refs/heads/${branch}' >/dev/null 2>&1",
        returnStatus: true
    ) == 0

    if (exists) {
        dir(targetDir) {
            checkout([
                $class: 'GitSCM',
                branches: [[name: "*/${branch}"]],
                extensions: [
                    [$class: 'CleanBeforeCheckout'],
                    [$class: 'CloneOption', depth: 1, noTags: true, shallow: true]
                ],
                userRemoteConfigs: [[url: repoUrl]]
            ])
        }
    } else {
        echo "Branch '${branch}' does not exist in ${repoUrl}; its check will be skipped"
        sh "mkdir -p '${targetDir}'"
    }
}

def formatSlackSummary(String report) {
    def groups = [
        'Helm / Operator': [],
        'Version Service': [],
        'Docker Hub': [],
        'OperatorHub': [],
        'GitHub Releases': [],
        'Git Tags': [],
        'Documentation': []
    ]
    def icons = [
        'OK': ':white_check_mark:',
        'MISMATCH': ':x:',
        'SKIPPED': ':warning:'
    ]

    (report ?: '').readLines().each { line ->
        def separator = line.indexOf(': ')
        def label = separator > 0 ? line.substring(0, separator) : ''
        def result = separator > 0 ? line.substring(separator + 2).tokenize(' ')[0] : ''
        if (!icons[result]) {
            return
        }

        def group
        def shortLabel
        if (label.startsWith('Version Service')) {
            group = 'Version Service'
            shortLabel = label.replace('Version Service ', '')
        } else if (label.startsWith('Operator Images')) {
            group = 'Docker Hub'
            shortLabel = label.replace('Operator Images ', 'operator ')
        } else if (label.startsWith('Bundle Images')) {
            group = 'Docker Hub'
            shortLabel = label.replace('Bundle Images ', 'bundle ')
        } else if (label.startsWith('OperatorHub')) {
            group = 'OperatorHub'
            shortLabel = label.replace('OperatorHub ', '')
        } else if (label.startsWith('GitHub Release')) {
            group = 'GitHub Releases'
            shortLabel = label.replace('GitHub Release ', '')
        } else if (label.startsWith('Git Tag')) {
            group = 'Git Tags'
            shortLabel = label.replace('Git Tag ', '')
        } else if (label.startsWith('Documentation')) {
            group = 'Documentation'
            shortLabel = label.replace('Documentation ', '')
        } else if (['CRDs', 'Charts', 'Images', 'README', 'RBAC', 'Deployment'].any { label.startsWith(it) }) {
            group = 'Helm / Operator'
            shortLabel = label.tokenize(' ')[0]
        }

        if (group) {
            groups[group] << "${icons[result]} ${shortLabel}"
        }
    }

    return groups.findAll { it.value }.collect {
        "*${it.key}:* ${it.value.join(' · ')}"
    }.join('\n')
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
            description: 'Version being released (for example, 1.20.0)'
        )
        choice(
            name: 'STAGE',
            choices: ['pre', 'post'],
            description: 'Release stage to verify (pre or post)'
        )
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
                        error("VERSION must use x.y.z format. Provided: ${params.VERSION}")
                    }

                    env.ABBREV = operatorMap[params.OPERATOR]
                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${env.ABBREV} v${params.VERSION} (${params.STAGE})"
                    echo "Stage: ${params.STAGE}"

                    if (params.STAGE == 'pre') {
                        env.OPERATOR_REPO_URL = "https://github.com/percona/${params.OPERATOR}.git"
                        env.HELM_REPO_URL = 'https://github.com/percona/percona-helm-charts.git'
                        env.VS_REPO_URL = 'https://github.com/Percona-Lab/percona-version-service.git'
                        env.OPERATOR_BRANCH = "release-${params.VERSION}"
                        env.HELM_BRANCH = "release-${env.ABBREV}-${params.VERSION}"
                        env.VS_BRANCH_NONPROD = "release-${env.ABBREV}-${params.VERSION}"
                        env.VS_BRANCH_PROD = "release-${env.ABBREV}-${params.VERSION}-prod"

                        echo "Operator branch: ${env.OPERATOR_BRANCH}"
                        echo "Helm branch: ${env.HELM_BRANCH}"
                        echo "Version Service branches: ${env.VS_BRANCH_NONPROD}, ${env.VS_BRANCH_PROD}"
                    }
                }
            }
        }

        stage('Checkout Pipeline Repository') {
            steps {
                deleteDir()
                checkout scm
            }
        }

        stage('Install Dependencies') {
            steps {
                sh '''
                    set -eu
                    export PATH="$HOME/.local/bin:$PATH"
                    mkdir -p "$HOME/.local/bin"

                    if ! command -v uv >/dev/null 2>&1; then
                        curl -LsSf --retry 3 https://astral.sh/uv/install.sh | sh
                    fi

                    if [ "$STAGE" = "pre" ] && ! command -v helm >/dev/null 2>&1; then
                        curl -fsSL --retry 3 -o get_helm.sh https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3
                        chmod +x get_helm.sh
                        USE_SUDO=false HELM_INSTALL_DIR="$HOME/.local/bin" ./get_helm.sh
                        rm -f get_helm.sh
                    fi
                '''
            }
        }

        stage('Checkout Release Repositories') {
            when {
                expression { params.STAGE == 'pre' }
            }
            steps {
                dir('operator-repo') {
                    checkout([
                        $class: 'GitSCM',
                        branches: [[name: "*/${env.OPERATOR_BRANCH}"]],
                        extensions: [
                            [$class: 'CleanBeforeCheckout'],
                            [$class: 'CloneOption', depth: 1, noTags: true, shallow: true]
                        ],
                        userRemoteConfigs: [[url: env.OPERATOR_REPO_URL]]
                    ])
                }
                dir('helm-charts-repo') {
                    checkout([
                        $class: 'GitSCM',
                        branches: [[name: "*/${env.HELM_BRANCH}"]],
                        extensions: [
                            [$class: 'CleanBeforeCheckout'],
                            [$class: 'CloneOption', depth: 1, noTags: true, shallow: true]
                        ],
                        userRemoteConfigs: [[url: env.HELM_REPO_URL]]
                    ])
                }
                script {
                    checkoutIfBranchExists(
                        env.VS_REPO_URL,
                        env.VS_BRANCH_NONPROD,
                        'version-service-repo-nonprod'
                    )
                    checkoutIfBranchExists(
                        env.VS_REPO_URL,
                        env.VS_BRANCH_PROD,
                        'version-service-repo-prod'
                    )
                }
            }
        }

        stage('Confirm Release') {
            steps {
                script {
                    def runConfirm = {
                        return sh(
                            script: '''
                                export PATH="$HOME/.local/bin:$PATH"
                                set +e
                                if [ "$STAGE" = "post" ]; then
                                    PYTHONUNBUFFERED=1 uv run -q --with pyyaml cloud/scripts/confirm-release.py \
                                        --stage post \
                                        "$ABBREV" \
                                        "$VERSION" \
                                        > confirm-release-report.txt
                                else
                                    PYTHONUNBUFFERED=1 uv run -q --with pyyaml cloud/scripts/confirm-release.py \
                                        --stage pre \
                                        "$ABBREV" \
                                        "$VERSION" \
                                        operator-repo \
                                        helm-charts-repo \
                                        version-service-repo-nonprod \
                                        version-service-repo-prod \
                                        > confirm-release-report.txt
                                fi
                                status=$?
                                echo '===== Confirm release report ====='
                                cat confirm-release-report.txt
                                exit $status
                            ''',
                            returnStatus: true
                        )
                    }

                    def result
                    if (params.STAGE == 'post') {
                        withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_TOKEN')]) {
                            result = runConfirm()
                        }
                    } else {
                        result = runConfirm()
                    }

                    archiveArtifacts(
                        artifacts: 'confirm-release-report.txt',
                        allowEmptyArchive: false,
                        fingerprint: true
                    )
                    env.CONFIRM_RELEASE_REPORT = readFile('confirm-release-report.txt')

                    if (result != 0) {
                        error(
                            "Release confirmation (${params.STAGE}) failed for " +
                            "${params.OPERATOR} ${params.VERSION}. See confirm-release-report.txt."
                        )
                    }
                }
            }
        }
    }

    post {
        success {
            script {
                def details = formatSlackSummary(env.CONFIRM_RELEASE_REPORT)
                slackSend(
                    channel: '#cloud-dev-ci',
                    color: 'good',
                    message: """:white_check_mark: *Confirm Release passed*
`${params.OPERATOR}` · `v${params.VERSION}` · `${params.STAGE}`

${details}

<${env.BUILD_URL}|Build #${env.BUILD_NUMBER}> · <${env.BUILD_URL}artifact/confirm-release-report.txt|Report>"""
                )
            }
        }
        failure {
            script {
                def summary = formatSlackSummary(env.CONFIRM_RELEASE_REPORT)
                def details = summary
                    ? summary
                    : ':warning: No validation report was generated. Check the build log.'
                def links = "<${env.BUILD_URL}|Build #${env.BUILD_NUMBER}>"
                if (env.CONFIRM_RELEASE_REPORT) {
                    links += " · <${env.BUILD_URL}artifact/confirm-release-report.txt|Full report>"
                }

                slackSend(
                    channel: '#cloud-dev-ci',
                    color: '#FF0000',
                    message: """:x: *Confirm Release failed*
`${params.OPERATOR}` · `v${params.VERSION}` · `${params.STAGE}`

${details}

${links}"""
                )
            }
        }
        always {
            deleteDir()
        }
    }
}
