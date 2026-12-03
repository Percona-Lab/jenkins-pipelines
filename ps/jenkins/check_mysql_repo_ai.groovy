library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

// Separate from the tag job so a no-AI CSV is archived before any model
// call. Re-run this job to redo the AI column without moving S3 state.

def SHEET_JOB = 'check-mysql-repo-sheet'

def GitHubURL = 'https://github.com'

@NonCPS
List csvSourceBuilds(String jobName) {
    def job = Jenkins.instance.getItemByFullName(jobName)
    def numbers = []
    def run = job?.lastSuccessfulBuild
    while (run != null && numbers.size() < 40) {
        numbers.add(run.number.toString())
        run = run.previousSuccessfulBuild
    }
    return numbers
}

pipeline {
    agent {
        label 'docker'
    }
    parameters {
        string(
            name: 'SOURCE_JOB',
            defaultValue: 'check-mysql-repo',
            description: 'Job that archived csv_output/*_no_ai.csv. Blank is not allowed.'
        )
        string(
            name: 'SOURCE_BUILD',
            defaultValue: '',
            description: 'Build number of SOURCE_JOB to copy. Blank uses the last successful build. The tag job passes its own build number so this run does not read an older CSV.'
        )
        choice(
            name: 'MODEL',
            choices: [
                'claude-opus',
                'claude-sonnet',
                'claude-haiku',
                'claude-fable',
                'claude-best',
                'claude-opusplan',
                'claude-opus[1m]',
                'claude-sonnet[1m]',
                'claude-fable[1m]',
                'claude-claude-opus-5-5',
                'claude-claude-opus-5',
                'claude-claude-opus-4-8',
                'claude-claude-opus-4-7',
                'claude-claude-opus-4-6',
                'claude-claude-opus-4-5',
                'claude-claude-opus-4-1',
                'claude-claude-opus-4',
                'claude-claude-sonnet-5-5',
                'claude-claude-sonnet-5',
                'claude-claude-sonnet-4-6',
                'claude-claude-sonnet-4-5',
                'claude-claude-sonnet-4',
                'claude-claude-sonnet-3-7',
                'claude-claude-haiku-5-5',
                'claude-claude-haiku-4-5',
                'claude-claude-haiku-3-5',
                'claude-claude-fable-5-1',
                'claude-claude-fable-5',
                'claude-claude-opus-5-5[1m]',
                'claude-claude-opus-5[1m]',
                'claude-claude-opus-4-8[1m]',
                'claude-claude-opus-4-6[1m]',
                'claude-claude-sonnet-5-5[1m]',
                'claude-claude-sonnet-5[1m]',
                'claude-claude-sonnet-4-6[1m]',
                'claude-claude-fable-5[1m]',
            ],
            description: 'claude-<model id>. claude-opus is the default. A versioned id is claude-claude-opus-5-5. This job only lists Claude because the agent runs the claude CLI. cursor, agy, and codex stay available in check_mysql_repo_ai.py for a local run. Fast mode is forced off.'
        )
        choice(
            name: 'EFFORT',
            choices: ['xhigh', 'low', 'medium', 'high', 'max'],
            description: 'claude --effort. xhigh (extra-high) is the default. The levels are low, medium, high, xhigh, max.'
        )
    }
    options {
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps()
        // The sheet job copies csv_ai from this build. Production mode
        // rejects that copy unless this job names the reader.
        copyArtifactPermission('check-mysql-repo-sheet')
    }
    stages {
        stage('Fetch report') {
            steps {
                script {
                    def source = params.SOURCE_JOB.trim()
                    def buildNo = params.SOURCE_BUILD?.trim()
                    def chosen = buildNo
                    if (!chosen) {
                        // lastSuccessful() can be a refresh-only or 9.x-only
                        // build, which archives no tracked CSV.
                        for (def number : csvSourceBuilds(source)) {
                            copyArtifacts(
                                projectName: source,
                                selector: specific(number),
                                filter: 'csv_output/*_no_ai.csv',
                                flatten: true,
                                optional: true,
                                fingerprintArtifacts: false
                            )
                            def present = sh(
                                script: "find . -maxdepth 1 -type f -name '*_no_ai.csv' | grep -q .",
                                returnStatus: true
                            ) == 0
                            if (present) {
                                chosen = number
                                break
                            }
                        }
                        if (!chosen) {
                            error("No recent successful build of ${source} archived csv_output/*_no_ai.csv")
                        }
                    } else {
                        copyArtifacts(
                            projectName: source,
                            selector: specific(chosen),
                            filter: 'csv_output/*_no_ai.csv',
                            flatten: true,
                            optional: false,
                            fingerprintArtifacts: false
                        )
                    }
                    // Optional: a tag build that did not post has no thread map.
                    copyArtifacts(
                        projectName: source,
                        selector: specific(chosen),
                        filter: 'slack-threads.json',
                        flatten: true,
                        optional: true,
                        fingerprintArtifacts: false
                    )
                }
            }
        }
        stage('Clone MySQL') {
            steps {
                // A full clone. The review mount is read-only, so a later
                // git show cannot fetch a blob that --filter=blob:none omitted.
                sh """
                    set -o errexit
                    set -o xtrace
                    git clone ${GitHubURL}/mysql/mysql-server mysql-server-repo
                """
            }
        }
        stage('Fetch script') {
            steps {
                withCredentials([string(credentialsId: 'Github_Integration', variable: 'GITHUB_API_TOKEN')]) {
                    script {
                        def sandboxFetch = load 'ps/jenkins/sandbox_fetch.groovy'
                        sandboxFetch.fetch(
                            'https://raw.githubusercontent.com/Percona-Lab/mysql-sandbox/main/jenkins',
                            ['check_mysql_repo_ai.py']
                        )
                    }
                }
            }
        }
        stage('Analyze') {
            steps {
                script {
                    withEnv([
                        "CLAUDE_CODE_USE_BEDROCK=1",
                        "AI_MODEL=${params.MODEL}",
                        "AI_EFFORT=${params.EFFORT}",
                    ]) {
                        sh '''#!/bin/bash
                            set -o errexit
                            set -o pipefail
                            set -o xtrace
                            mkdir -p csv_ai ai-in ai-image
                            find . -maxdepth 1 -type f -name '*_no_ai.csv' -exec cp {} ai-in/ \\;
                            cp check_mysql_repo_ai.py ai-in/check_mysql_repo_ai.py
                            # /tmp in the container is noexec, so the wrapper
                            # cannot be written there. Install it on the image.
                            PYTHONPATH=. python3 - <<'PY'
from pathlib import Path
import check_mysql_repo_ai as ai
ai.install_git_wrapper(Path("ai-image/mysql-ai-git"))
PY
                            if ! find ai-in -maxdepth 1 -type f -name '*_no_ai.csv' | grep -q .; then
                                echo "ERROR: no *_no_ai.csv was copied"
                                exit 1
                            fi
                            cat > ai-image/Dockerfile <<'EOF'
FROM python:3.12-bookworm
RUN apt-get update \\
 && apt-get install -y --no-install-recommends git curl ca-certificates \\
 && rm -rf /var/lib/apt/lists/*
COPY --chmod=755 mysql-ai-git/git /usr/local/libexec/mysql-ai-git/git
RUN curl -fsSL https://claude.ai/install.sh -o /tmp/claude-install.sh \\
 && bash /tmp/claude-install.sh \\
 && install -m 755 /root/.local/bin/claude /usr/local/bin/claude
EOF
                            docker build -t mysql-ai-review ai-image
                            # The workspace stays outside. The model can see the
                            # checkout only at /mysql, and that mount is read-only.
                            # csv_ai is the only writable output. --network host
                            # lets Bedrock use the agent instance role.
                            docker run --rm --read-only \\
                                --network host \\
                                --user "$(id -u):$(id -g)" \\
                                --tmpfs /tmp \\
                                --mount "type=bind,src=$WORKSPACE/mysql-server-repo,dst=/mysql,readonly" \\
                                --mount "type=bind,src=$WORKSPACE/csv_ai,dst=/csv_ai" \\
                                --mount "type=bind,src=$WORKSPACE/ai-in,dst=/in,readonly" \\
                                -e HOME=/tmp \\
                                -e PYTHONDONTWRITEBYTECODE=1 \\
                                -e CLAUDE_CODE_USE_BEDROCK \\
                                -e MYSQL_AI_GIT_DIR=/usr/local/libexec/mysql-ai-git \\
                                -e AI_MODEL \\
                                -e AI_EFFORT \\
                                mysql-ai-review \\
                                bash -lc 'python3 /in/check_mysql_repo_ai.py -i /mysql -o /csv_ai /in/*_no_ai.csv --model "$AI_MODEL" --effort "$AI_EFFORT"'
                        '''
                    }
                }
            }
        }
        stage('Notify') {
            steps {
                script {
                    def saved = [:]
                    if (fileExists('slack-threads.json')) {
                        def parsed = readJSON(file: 'slack-threads.json', returnPojo: true)
                        if (parsed instanceof Map) {
                            saved = parsed
                        }
                    }
                    def csvs = sh(
                        script: "find csv_ai -maxdepth 1 -type f -name '*.csv' -printf '%f\\n' | sort",
                        returnStdout: true
                    ).trim()
                    def threads = []
                    def links = []
                    csvs.split('\n').findAll { it }.each { name ->
                        links << "${BUILD_URL}artifact/csv_ai/${name}"
                        def tag = name.endsWith('_ai.csv') ? name.substring(0, name.length() - '_ai.csv'.length()) : name
                        def known = saved[tag]
                        if (known instanceof List) {
                            known.each { id ->
                                def text = id?.toString()
                                if (text && !threads.contains(text)) {
                                    threads << text
                                }
                            }
                        }
                    }
                    if (!threads) {
                        echo 'WARNING: no Slack thread id for the analyzed tags. AI result was not posted to Slack.'
                        return
                    }
                    def message = """[${JOB_NAME} #${BUILD_NUMBER}]: AI review finished.
Model: ${params.MODEL}
Effort: ${params.EFFORT}
CSV:
${links.join('\n')}"""
                    threads.each { threadId ->
                        def response = slackSend(
                            botUser: true,
                            channel: threadId,
                            color: '#00FF00',
                            message: message,
                            failOnError: false
                        )
                        if (response == null) {
                            echo "WARNING: Slack reply failed for ${threadId}"
                        }
                    }
                    def slackUpload = load 'ps/jenkins/slack_upload.groovy'
                    threads.each { threadId ->
                        csvs.split('\n').findAll { it }.each { name ->
                            slackUpload.upload(threadId, "csv_ai/${name}")
                        }
                    }
                }
            }
        }
    }
    post {
        always {
            archiveArtifacts artifacts: 'csv_ai/*.csv', allowEmptyArchive: true
            script {
                def result = currentBuild.currentResult ?: 'SUCCESS'
                if (result == 'SUCCESS') {
                    try {
                        build job: SHEET_JOB, wait: false, propagate: false, quietPeriod: 60, parameters: [
                            string(name: 'SOURCE_JOB', value: env.JOB_NAME),
                            string(name: 'SOURCE_BUILD', value: env.BUILD_NUMBER),
                            string(name: 'CSV_FILTER', value: 'csv_ai/*_ai.csv'),
                        ]
                    } catch (Exception err) {
                        if (err instanceof InterruptedException) {
                            throw err
                        }
                        echo "WARNING: did not start ${SHEET_JOB}: ${err}"
                    }
                }
            }
            sh '''
                sudo rm -rf ./* || true
            '''
            deleteDir()
        }
    }
}
