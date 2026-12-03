library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

def GitHubURL = 'https://github.com'

// Repositories to monitor
def ReposPathMap = [
    'MySQL': "${GitHubURL}/mysql/mysql-server"
]

// Slack channels for notifications
def SlackChannels = ['#mysql', '#eol-dev']
// check-oracle-cpu is minute 0 and starts this job only when the bug
// map changed. This cron is the scan for a new tag with no new advisory.
def AI_JOB = 'check-mysql-repo-ai'
def SHEET_JOB = 'check-mysql-repo-sheet'
def SLACK_THREADS = 'slack-threads.json'

String tagNameOf(String url) {
    def parts = url ? url.tokenize('/') : []
    return parts ? parts[-1] : ''
}

Map loadSlackThreads(String path) {
    if (!fileExists(path)) {
        return [:]
    }
    def parsed = readJSON(file: path, returnPojo: true)
    return parsed instanceof Map ? parsed : [:]
}

void storeSlackThreads(String path, Map threads) {
    writeFile file: path, text: groovy.json.JsonOutput.toJson(threads) + '\n'
}

pipeline {
    agent {
        label 'docker'
    }
    parameters {
        booleanParam(
            name: 'GENERATE_PER_COMPONENT_CSV',
            defaultValue: false,
            description: 'Generate per-component CSV breakdown in addition to the main report'
        )
        booleanParam(
            name: 'FORCE_LATEST_84',
            defaultValue: false,
            description: 'Treat the newest mysql-8.4 tag as new and generate its CSV even when the saved baseline already contains it.'
        )
        string(
            name: 'BUG_MAP_JOB',
            defaultValue: 'check-oracle-cpu',
            description: 'Jenkins job that archives cpu-bug-cve.json. Blank leaves the CVE and CVSS columns empty.'
        )
        string(
            name: 'LIMIT',
            defaultValue: '0',
            description: 'Pass --limit to check_mysql_repo.py. 0 writes the full tag range. A positive number stops after that many rows.'
        )
    }
    triggers {
        // Five minutes after check-oracle-cpu (minute 0). Its longest
        // recent build is 174s, so the new bug map is archived by then.
        cron('5 * * * *')
    }
    options {
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps()
        // Other jobs copy *_no_ai.csv.
        copyArtifactPermission('*')
    }
    stages {
        stage('Check MySQL Repos') {
            steps {
                script {
                    // A quiet build is NOT_BUILT, so lastSuccessful() would
                    // skip the thread map. Walk back until one archived it.
                    def run = currentBuild.previousBuild
                    while (run != null) {
                        copyArtifacts(
                            projectName: env.JOB_NAME,
                            selector: [$class: 'SpecificBuildSelector', buildNumber: "${run.number}"],
                            filter: SLACK_THREADS,
                            optional: true,
                            flatten: true,
                            fingerprintArtifacts: false
                        )
                        if (fileExists(SLACK_THREADS)) {
                            break
                        }
                        run = run.previousBuild
                    }
                    ReposPathMap.each { repoName, repoUrl ->
                        def previous = currentBuild.previousBuild
                        while (previous != null) {
                            copyArtifacts(
                                projectName: env.JOB_NAME,
                                selector: [$class: 'SpecificBuildSelector', buildNumber: "${previous.number}"],
                                filter: "${repoName}.last",
                                optional: true,
                                flatten: true,
                                fingerprintArtifacts: false
                            )
                            if (fileExists("${repoName}.last")) {
                                break
                            }
                            previous = previous.previousBuild
                        }
                    }
                }
                script {
                        ReposPathMap.each { repoName, repoUrl ->
                            sh """
                                set -o errexit
                                set -o xtrace
                                rm -f ${repoName}.seeded

                                if [ -f ${repoName}.last ]; then
                                    # Get current tags
                                    git ls-remote --tags --refs ${repoUrl} | awk -F'/' '{print \$3}' | sort > ${repoName}.current

                                    # Find NEW tags only (in current but not in last)
                                    # Using comm -13: suppress lines unique to file1 and lines in both
                                    # This gives us only lines unique to file2 (new tags)
                                    # Note: both files are already sorted from creation
                                    comm -13 ${repoName}.last ${repoName}.current | \
                                        awk '{print "${repoUrl}/tree/"\$1}' > ${repoName}.newtags || true

                                    # State promotion (current -> last) is deferred to
                                    # 'Persist State' so a failure in 'Process New Tags' or
                                    # 'Send Notifications' does not advance the baseline
                                    # and drop a tag the next run would not see.
                                else
                                    # First run - just save current state
                                    git ls-remote --tags --refs ${repoUrl} | awk -F'/' '{print \$3}' | sort > ${repoName}.last
                                    touch ${repoName}.newtags
                                    touch ${repoName}.seeded
                                fi
                            """
                            if (params.FORCE_LATEST_84) {
                                sh """
                                    set -o errexit
                                    set -o pipefail
                                    latest=\$(git ls-remote --tags --refs ${repoUrl} | awk -F'/' '{print \$3}' | grep '^mysql-8\\.4\\.' | sort -V | tail -1)
                                    if [ -n "\$latest" ]; then
                                        # Not MySQL.newtags: that file is what Slack posts.
                                        echo "${repoUrl}/tree/\$latest" > ${repoName}.forcetags
                                    fi
                                """
                            }
                        }
                        def newTagCount = 0
                        def seeded = false
                        ReposPathMap.each { repoName, repoUrl ->
                            if (fileExists("${repoName}.seeded")) {
                                seeded = true
                            }
                            def tagText = ''
                            if (fileExists("${repoName}.newtags")) {
                                tagText += readFile("${repoName}.newtags")
                            }
                            if (fileExists("${repoName}.forcetags")) {
                                tagText += readFile("${repoName}.forcetags")
                            }
                            newTagCount += tagText.readLines().findAll { it.trim() }.size()
                        }
                        env.MYSQL_NEW_TAG_COUNT = newTagCount.toString()
                        env.MYSQL_SEEDED = seeded ? '1' : '0'
                    }
                stash allowEmpty: true, includes: '*.newtags, *.last, *.current, *.seeded', name: 'TagFiles'
            }
        }
        stage('Process New Tags') {
            when {
                expression {
                    def hasNewTags = false
                    ReposPathMap.each { repoName, repoUrl ->
                        try {
                            def tags = sh(
                                script: "cat ${repoName}.newtags ${repoName}.forcetags 2>/dev/null | grep -v '^\\s*\$' || echo ''",
                                returnStdout: true
                            ).trim()
                            if (tags) {
                                hasNewTags = true
                            }
                        } catch (Exception e) {
                        // File doesn't exist, continue
                        }
                    }
                    return hasNewTags
                }
            }
            steps {
                script {
                    echo 'New tags detected, cloning repositories and generating reports...'

                    // Clone mysql-server with filter for faster clone (~100MB vs 1.5GB)
                    sh """
                        set -o errexit
                        set -o xtrace

                        git clone --filter=blob:none ${ReposPathMap['MySQL']} mysql-server-repo
                    """

                    // mysql-sandbox is a private repo. Anonymous fetches from
                    // raw.githubusercontent.com return 404. Use a Jenkins-stored
                    // token. main is not a pinned SHA, so each build downloads
                    // the current script.
                    withCredentials([string(credentialsId: 'Github_Integration', variable: 'GITHUB_API_TOKEN')]) {
                        def sandboxFetch = load 'ps/jenkins/sandbox_fetch.groovy'
                        sandboxFetch.fetch(
                            'https://raw.githubusercontent.com/Percona-Lab/mysql-sandbox/main/jenkins',
                            ['check_mysql_repo.py']
                        )
                    }

                    // Create directory for CSV output
                    sh 'mkdir -p csv_output'

                    // cpu-bug-cve.json is the bug-id to CVE map archived by the
                    // Oracle monitor. An anonymous GET of the artifact URL is
                    // 403. That job allows every job to copy its artifacts.
                    // Blank BUG_MAP_JOB leaves the CVE and CVSS columns empty.
                    // null means this build started before the parameter
                    // existed, so use the default job.
                    def bugMapJob = params.BUG_MAP_JOB
                    if (bugMapJob == null) {
                        bugMapJob = 'check-oracle-cpu'
                    }
                    bugMapJob = bugMapJob.trim()
                    // null means this build started before LIMIT existed.
                    def rowLimit = params.LIMIT
                    if (rowLimit == null || !rowLimit.trim()) {
                        rowLimit = '0'
                    } else {
                        rowLimit = rowLimit.trim()
                    }
                    if (!(rowLimit ==~ /[0-9]+/)) {
                        error("LIMIT must be a non-negative integer, got: ${rowLimit}")
                    }
                    if (bugMapJob) {
                        sh 'rm -f cpu-bug-cve.json'
                        copyArtifacts(
                            projectName: bugMapJob,
                            selector: lastSuccessful(),
                            filter: 'cpu-bug-cve.json',
                            optional: false,
                            flatten: true,
                            fingerprintArtifacts: false
                        )
                    }

                    // Define version patterns to track
                    def newTagText = ''
                    ReposPathMap.each { repoName, repoUrl ->
                        if (fileExists("${repoName}.newtags")) {
                            newTagText += readFile("${repoName}.newtags")
                        }
                        if (fileExists("${repoName}.forcetags")) {
                            newTagText += readFile("${repoName}.forcetags")
                        }
                    }
                    def versionPatterns = ['mysql-8.0', 'mysql-8.4']

                    versionPatterns.each { versionPattern ->
                        if (!newTagText.readLines().any { it.contains("/${versionPattern}.") }) {
                            echo "No new tags for ${versionPattern}"
                            return
                        }
                        echo "Processing version series: ${versionPattern}"

                        // Get latest two tags for this version series
                        def tagsOutput = sh(
                            script: """
                                git -C mysql-server-repo tag -l '${versionPattern}.*' | sort -V | tail -2
                            """,
                            returnStdout: true
                        ).trim()

                        if (!tagsOutput) {
                            echo "No tags found for ${versionPattern}"
                            return
                        }

                        def tags = tagsOutput.split('\n')

                        if (tags.size() >= 2) {
                            def oldTag = tags[-2].trim()
                            def newTag = tags[-1].trim()

                            if (oldTag && newTag && oldTag != newTag) {
                                echo "Comparing ${versionPattern}: ${oldTag} -> ${newTag}"

                                def csvSuffix = '_no_ai'
                                def componentCsvFlag = params.GENERATE_PER_COMPONENT_CSV ? '-g' : ''

                                sh """
                                    set -o errexit
                                    set -o xtrace

                                    python3 check_mysql_repo.py \
                                        -i mysql-server-repo \
                                        -o csv_output \
                                        ${componentCsvFlag} \
                                        ${bugMapJob ? '--cve-json cpu-bug-cve.json' : ''} \
                                        --limit ${rowLimit} \
                                        ${oldTag} ${newTag}

                                    # Validate CSV output
                                    CSV_FILE="csv_output/${newTag}${csvSuffix}.csv"
                                    if [ ! -f "\${CSV_FILE}" ]; then
                                        echo "ERROR: Expected CSV file not found: \${CSV_FILE}"
                                        exit 1
                                    fi

                                    LINE_COUNT=\$(wc -l < "\${CSV_FILE}")
                                    if [ "\${LINE_COUNT}" -le 1 ]; then
                                        echo "WARNING: CSV file has no commits (only header): \${CSV_FILE}"
                                    else
                                        echo "SUCCESS: Generated \${CSV_FILE} with \$((LINE_COUNT - 1)) commits"
                                    fi
                                """
                            } else {
                                echo "Tags are identical or invalid for ${versionPattern}: old=${oldTag}, new=${newTag}"
                            }
                        } else {
                            echo "Not enough tags found for ${versionPattern} (found: ${tags.size()})"
                        }
                    }
                }
            }
        }
        stage('Send Notifications') {
            steps {
                unstash 'TagFiles'
                script {
                    // slack-threads.json maps a tag to the thread ids posted
                    // for it. The AI job reads this archive and replies there.
                    def hadThreads = fileExists(SLACK_THREADS)
                    def saved = loadSlackThreads(SLACK_THREADS)
                    ReposPathMap.each { repoName, repoUrl ->
                        def tags = sh(
                            script: "cat ${repoName}.newtags 2>/dev/null | grep -v '^\\s*\$' || echo ''",
                            returnStdout: true
                        ).trim()

                        if (tags) {
                            def artifactUrl = "${BUILD_URL}artifact/"
                            def message = """[${JOB_NAME}]: New MySQL tag(s) detected!
Tags: ${tags}

CSV Reports: ${artifactUrl}"""

                            def threads = []
                            SlackChannels.each { channel ->
                                def response = slackSend(
                                    botUser: true,
                                    channel: channel,
                                    color: '#00FF00',
                                    message: message,
                                    failOnError: false
                                )
                                def threadId = ''
                                if (response?.threadId) {
                                    threadId = response.threadId.toString()
                                } else if (response?.channelId && response?.ts) {
                                    threadId = "${response.channelId}:${response.ts}"
                                }
                                if (threadId) {
                                    threads << threadId
                                } else {
                                    echo "WARNING: Slack post to ${channel} returned no thread id"
                                }
                            }
                            if (threads) {
                                tags.split('\n').each { line ->
                                    def name = tagNameOf(line.trim())
                                    if (name) {
                                        saved[name] = threads
                                    }
                                }
                                def csvs = sh(
                                    script: "find csv_output -maxdepth 1 -type f -name '*_no_ai.csv' -printf '%p\\n' | sort",
                                    returnStdout: true
                                ).trim()
                                if (csvs) {
                                    def slackUpload = load 'ps/jenkins/slack_upload.groovy'
                                    threads.each { id ->
                                        csvs.split('\n').each { path ->
                                            slackUpload.upload(id, path.trim())
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (hadThreads || !saved.isEmpty()) {
                        storeSlackThreads(SLACK_THREADS, saved)
                    }
                }
            }
        }
        stage('Persist State') {
            // Runs only when all earlier stages succeed. If 'Process New Tags' or
            // 'Send Notifications' fails, this stage is skipped and the archived
            // baseline stays the previous one, so the next run retries the tag.
            steps {
                script {
                    ReposPathMap.each { repoName, repoUrl ->
                        sh """
                            set -o errexit
                            set -o xtrace
                            if [ -f ${repoName}.current ]; then
                                mv -fv ${repoName}.current ${repoName}.last
                            fi
                        """
                    }
                }
            }
        }
        stage('Report status') {
            steps {
                script {
                    def countText = env.MYSQL_NEW_TAG_COUNT ?: '0'
                    def count = countText.isInteger() ? countText.toInteger() : 0
                    def result = currentBuild.currentResult ?: 'SUCCESS'
                    def text
                    if (count == 0 && env.MYSQL_SEEDED == '1') {
                        text = 'Seeded tag baseline. No CSV.'
                    } else if (count == 0) {
                        text = 'No new tags.'
                    } else {
                        def csvs = sh(
                            script: "find csv_output -maxdepth 1 -type f -name '*_no_ai.csv' -printf '%f\\n' | sort | paste -sd, -",
                            returnStdout: true
                        ).trim()
                        text = csvs ? "CSV written: ${csvs}" : "New tags: ${count}. No CSV."
                    }
                    if (count == 0 && result == 'SUCCESS') {
                        currentBuild.result = 'NOT_BUILT'
                    }
                    currentBuild.description = text
                    writeFile file: 'mysql-status.txt', text: text + '\n'
                    echo text
                }
            }
        }
    }
    post {
        always {
            archiveArtifacts artifacts: 'mysql-status.txt, *.newtags, *.last, slack-threads.json, csv_output/**/*.csv', allowEmptyArchive: true
            script {
                // SUCCESS means a CSV was written. NOT_BUILT is a quiet hour.
                // quietPeriod lets this build finish so specific(SOURCE_BUILD)
                // can see the archived CSV and slack-threads.json.
                def result = currentBuild.currentResult ?: 'SUCCESS'
                if (result == 'SUCCESS') {
                    try {
                        build job: AI_JOB, wait: false, propagate: false, quietPeriod: 60, parameters: [
                            string(name: 'SOURCE_BUILD', value: env.BUILD_NUMBER),
                        ]
                    } catch (Exception err) {
                        if (err instanceof InterruptedException) {
                            throw err
                        }
                        echo "WARNING: did not start ${AI_JOB}: ${err}"
                    }
                    try {
                        build job: SHEET_JOB, wait: false, propagate: false, quietPeriod: 60, parameters: [
                            string(name: 'SOURCE_JOB', value: env.JOB_NAME),
                            string(name: 'SOURCE_BUILD', value: env.BUILD_NUMBER),
                            string(name: 'CSV_FILTER', value: 'csv_output/*_no_ai.csv'),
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
