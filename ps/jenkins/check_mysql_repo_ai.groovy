library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

// Separate from the tag job so a no-AI CSV is archived before any model
// call. Re-run this job to redo the AI column without moving S3 state.

def SHEET_JOB = 'check-mysql-repo-sheet'

def GitHubURL = 'https://github.com'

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
        booleanParam(
            name: 'USE_BEDROCK',
            defaultValue: true,
            description: 'Set CLAUDE_CODE_USE_BEDROCK=1 for this run. On by default. The agent still needs AWS credentials that can call Bedrock.'
        )
        string(
            name: 'LIMIT',
            defaultValue: '0',
            description: 'Pass --limit to check_mysql_repo_ai.py. 0 analyzes every row of each copied CSV. A positive number stops each file after that many rows.'
        )
    }
    options {
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps()
    }
    stages {
        stage('Fetch report') {
            steps {
                script {
                    def source = params.SOURCE_JOB.trim()
                    def buildNo = params.SOURCE_BUILD?.trim()
                    def selector = buildNo ? specific(buildNo) : lastSuccessful()
                    copyArtifacts(
                        projectName: source,
                        selector: selector,
                        filter: 'csv_output/*_no_ai.csv',
                        flatten: true,
                        optional: false,
                        fingerprintArtifacts: false
                    )
                    // Optional: a tag build that did not post has no thread map.
                    copyArtifacts(
                        projectName: source,
                        selector: selector,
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
                // Public repo. Blobs are fetched later, when git show reads
                // a commit. The commit graph is still required.
                sh """
                    set -o errexit
                    set -o xtrace
                    git clone --filter=blob:none ${GitHubURL}/mysql/mysql-server mysql-server-repo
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
                    def bedrock = params.USE_BEDROCK ? '1' : '0'
                    def rowLimit = params.LIMIT
                    if (rowLimit == null || !rowLimit.trim()) {
                        rowLimit = '0'
                    } else {
                        rowLimit = rowLimit.trim()
                    }
                    if (!(rowLimit ==~ /[0-9]+/)) {
                        error("LIMIT must be a non-negative integer, got: ${rowLimit}")
                    }
                    withEnv([
                        "CLAUDE_CODE_USE_BEDROCK=${bedrock}",
                        "AI_MODEL=${params.MODEL}",
                        "AI_EFFORT=${params.EFFORT}",
                        "AI_LIMIT=${rowLimit}",
                    ]) {
                        sh '''
                            set -o errexit
                            set -o xtrace
                            # Temporary probe. The ps3 image has no claude binary.
                            # The native installer does not use Node. Remove this
                            # block once claude is baked into the image.
                            echo "PATH=$PATH"
                            curl -fsSL https://claude.ai/install.sh -o /tmp/claude-install.sh
                            bash /tmp/claude-install.sh
                            export PATH="${HOME}/.local/bin:${PATH}"
                            hash -r
                            command -v claude
                            claude --version
                            mkdir -p csv_ai
                            found=0
                            for csv in *_no_ai.csv; do
                                [ -f "$csv" ] || continue
                                found=1
                                python3 -u check_mysql_repo_ai.py \
                                    -i mysql-server-repo \
                                    -o csv_ai \
                                    --model "$AI_MODEL" \
                                    --effort "$AI_EFFORT" \
                                    --limit "$AI_LIMIT" \
                                    "$csv"
                            done
                            if [ "$found" -eq 0 ]; then
                                echo "ERROR: no *_no_ai.csv was copied"
                                exit 1
                            fi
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
Limit: ${params.LIMIT}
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
