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

Map loadCveRev(String path) {
    def out = [:]
    if (!fileExists(path)) {
        return out
    }
    readFile(path).readLines().each { line ->
        def parts = line.trim().split(' ')
        if (parts.length == 3) {
            out[parts[0]] = [old: parts[1], hash: parts[2]]
        }
    }
    return out
}

void storeCveRev(String path, Map rev) {
    def lines = []
    rev.keySet().sort().each { tag ->
        def item = rev[tag]
        lines << "${tag} ${item.old} ${item.hash}"
    }
    writeFile file: path, text: (lines ? lines.join('\n') + '\n' : '')
}

String fileSha256(String path) {
    if (!fileExists(path)) {
        return ''
    }
    def script = 'python3 -c \'import hashlib,pathlib,sys; print(hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest())\' '
    return sh(script: script + "'${path}'", returnStdout: true).trim()
}

String shortCommit(String cell) {
    def parts = cell ? cell.split('"') : [] as String[]
    for (part in parts) {
        if (part.length() >= 7 && part ==~ /[0-9a-fA-F]+/) {
            return part
        }
    }
    return cell ?: ''
}

List cveColumnChanges(String oldText, String newText) {
    def table = { text ->
        def lines = (text ?: '').readLines().findAll { it.trim() }
        if (!lines) {
            return [header: [], rows: []]
        }
        return [header: lines[0].split(';', -1).toList(), rows: lines.drop(1).collect { it.split(';', -1).toList() }]
    }
    def oldT = table(oldText)
    def newT = table(newText)
    def col = { header, name ->
        header.findIndexOf { it == name || (name == 'Commit' && (it == 'Commit' || it.startsWith('Commit in '))) }
    }
    def cell = { row, idx -> (idx >= 0 && idx < row.size()) ? row[idx] : '' }
    def changes = []
    def n = Math.min(oldT.rows.size(), newT.rows.size())
    def oldCve = col(oldT.header, 'CVE')
    def newCve = col(newT.header, 'CVE')
    def oldCvss = col(oldT.header, 'CVSS')
    def newCvss = col(newT.header, 'CVSS')
    def newCommit = col(newT.header, 'Commit')
    for (int i = 0; i < n; i++) {
        def oc = cell(oldT.rows[i], oldCve)
        def nc = cell(newT.rows[i], newCve)
        def os = cell(oldT.rows[i], oldCvss)
        def ns = cell(newT.rows[i], newCvss)
        if (oc != nc || os != ns) {
            changes << "${shortCommit(cell(newT.rows[i], newCommit))}: CVE '${oc}' -> '${nc}'; CVSS '${os}' -> '${ns}'"
        }
    }
    if (oldT.rows.size() != newT.rows.size()) {
        changes << "row count ${oldT.rows.size()} -> ${newT.rows.size()}"
    }
    return changes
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
                    ReposPathMap.each { repoName, repoUrl ->
                        def previous = currentBuild.previousBuild
                        while (previous != null) {
                            copyArtifacts(
                                projectName: env.JOB_NAME,
                                selector: [$class: 'SpecificBuildSelector', buildNumber: "${previous.number}"],
                                filter: "${repoName}.cve-rev",
                                optional: true,
                                flatten: true,
                                fingerprintArtifacts: false
                            )
                            if (fileExists("${repoName}.cve-rev")) {
                                break
                            }
                            previous = previous.previousBuild
                        }
                    }
                    def stateBuild = currentBuild.previousBuild
                    while (stateBuild != null && !fileExists('csv_state')) {
                        copyArtifacts(
                            projectName: env.JOB_NAME,
                            selector: [$class: 'SpecificBuildSelector', buildNumber: "${stateBuild.number}"],
                            filter: 'csv_state/**/*.csv',
                            optional: true,
                            flatten: false,
                            fingerprintArtifacts: false
                        )
                        if (fileExists('csv_state')) {
                            break
                        }
                        stateBuild = stateBuild.previousBuild
                    }
                    // Process New Tags reuses this file. Drop a leftover
                    // from an earlier build before the copy.
                    sh 'rm -f cpu-bug-cve.json'
                    def bugMapJob = params.BUG_MAP_JOB?.trim()
                    if (bugMapJob) {
                        copyArtifacts(
                            projectName: bugMapJob,
                            selector: lastSuccessful(),
                            filter: 'cpu-bug-cve.json',
                            optional: true,
                            flatten: true,
                            fingerprintArtifacts: false
                        )
                        def mapHash = fileSha256('cpu-bug-cve.json')
                        if (mapHash) {
                            def refresh = []
                            loadCveRev('MySQL.cve-rev').each { tag, item ->
                                if (item.hash != mapHash) {
                                    refresh << "${item.old} ${tag}"
                                }
                            }
                            if (refresh) {
                                writeFile file: 'MySQL.refresh', text: refresh.join('\n') + '\n'
                            }
                        }
                    }
                }
                script {
                        ReposPathMap.each { repoName, repoUrl ->
                            sh """#!/bin/bash
                                set -o errexit
                                set -o pipefail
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
                                    # Same .current file as a later scan. Persist
                                    # State promotes it only after this build
                                    # succeeds. The redirect creates the target
                                    # before ls-remote runs, so a failed or empty
                                    # scan must not become .last.
                                    git ls-remote --tags --refs ${repoUrl} | awk -F'/' '{print \$3}' | sort > ${repoName}.current
                                    if [ ! -s ${repoName}.current ]; then
                                        echo "ERROR: git ls-remote returned no tags for ${repoUrl}"
                                        rm -f ${repoName}.current
                                        exit 1
                                    fi
                                    touch ${repoName}.newtags
                                    touch ${repoName}.seeded
                                fi
                            """
                            if (params.FORCE_LATEST_84) {
                                sh """#!/bin/bash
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
                    if (fileExists('MySQL.refresh') && readFile('MySQL.refresh').trim()) {
                        return true
                    }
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
                    echo 'Cloning repositories to write tag reports...'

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
                    // Reuse the map copied in Check MySQL Repos. A second
                    // lastSuccessful() can see a newer map than the hash
                    // already used to build MySQL.refresh.
                    def bugMapJob = params.BUG_MAP_JOB
                    if (bugMapJob == null) {
                        bugMapJob = 'check-oracle-cpu'
                    }
                    bugMapJob = bugMapJob.trim()
                    if (bugMapJob && !fileExists('cpu-bug-cve.json')) {
                        copyArtifacts(
                            projectName: bugMapJob,
                            selector: lastSuccessful(),
                            filter: 'cpu-bug-cve.json',
                            optional: false,
                            flatten: true,
                            fingerprintArtifacts: false
                        )
                    }
                    def mapHash = fileSha256('cpu-bug-cve.json')
                    def revisions = loadCveRev('MySQL.cve-rev')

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
                            script: """#!/bin/bash
                                set -o errexit
                                set -o pipefail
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
                                if (mapHash) {
                                    revisions[newTag] = [old: oldTag, hash: mapHash]
                                    sh "mkdir -p csv_state && cp -f csv_output/${newTag}_no_ai.csv csv_state/"
                                }
                            } else {
                                echo "Tags are identical or invalid for ${versionPattern}: old=${oldTag}, new=${newTag}"
                            }
                        } else {
                            echo "Not enough tags found for ${versionPattern} (found: ${tags.size()})"
                        }
                    }
                    def pendingRev = [:]
                    if (mapHash && fileExists('MySQL.refresh')) {
                        def newNames = newTagText.readLines().collect { tagNameOf(it.trim()) }
                        def notes = []
                        sh 'mkdir -p csv_refresh'
                        readFile('MySQL.refresh').readLines().each { line ->
                            def parts = line.trim().split(' ')
                            if (parts.length != 2 || newNames.contains(parts[1])) {
                                return
                            }
                            def oldTag = parts[0]
                            def newTag = parts[1]
                            // csv_state is the last CSV whose CVE columns were
                            // published. csv_output is only the first report.
                            def prevFile = "csv_state/${newTag}_no_ai.csv"
                            def havePrev = fileExists(prevFile)
                            if (!havePrev) {
                                sh 'rm -rf csv_prev && mkdir -p csv_prev'
                                def previous = currentBuild.previousBuild
                                while (previous != null && !havePrev) {
                                    copyArtifacts(
                                        projectName: env.JOB_NAME,
                                        selector: [$class: 'SpecificBuildSelector', buildNumber: "${previous.number}"],
                                        filter: "csv_output/${newTag}_no_ai.csv",
                                        target: 'csv_prev',
                                        optional: true,
                                        flatten: true,
                                        fingerprintArtifacts: false
                                    )
                                    havePrev = fileExists("csv_prev/${newTag}_no_ai.csv")
                                    if (!havePrev) {
                                        previous = previous.previousBuild
                                    }
                                }
                                if (havePrev) {
                                    prevFile = "csv_prev/${newTag}_no_ai.csv"
                                }
                            }
                            def componentCsvFlag = params.GENERATE_PER_COMPONENT_CSV ? '-g' : ''
                            sh """
                                set -o errexit
                                set -o xtrace
                                python3 check_mysql_repo.py \
                                    -i mysql-server-repo \
                                    -o csv_refresh \
                                    ${componentCsvFlag} \
                                    ${bugMapJob ? '--cve-json cpu-bug-cve.json' : ''} \
                                    ${oldTag} ${newTag}
                                test -s "csv_refresh/${newTag}_no_ai.csv"
                            """
                            def changes = []
                            if (havePrev) {
                                changes = cveColumnChanges(readFile(prevFile), readFile("csv_refresh/${newTag}_no_ai.csv"))
                            } else {
                                changes = ['previous CSV was not archived']
                            }
                            if (changes) {
                                // The hash stays at the published CSV until the
                                // sheet job accepts this refresh.
                                pendingRev[newTag] = [old: oldTag, hash: mapHash]
                                sh "mkdir -p csv_state_new && cp -f csv_refresh/${newTag}_no_ai.csv csv_state_new/"
                            } else {
                                revisions[newTag] = [old: oldTag, hash: mapHash]
                                sh "mkdir -p csv_state && cp -f csv_refresh/${newTag}_no_ai.csv csv_state/"
                            }
                            if (changes) {
                                def shown = changes.take(30)
                                def extra = changes.size() - shown.size()
                                def body = shown.join('\n')
                                if (extra > 0) {
                                    body += "\nand ${extra} more"
                                }
                                notes << "${newTag} (${oldTag} -> ${newTag})\n${body}"
                            }
                        }
                        if (notes) {
                            env.MYSQL_CVE_REFRESH = '1'
                            def message = "[${env.JOB_NAME}]: CVE map changed after the tag was already recorded.\n" + notes.join('\n')
                            echo message
                            def threads = loadSlackThreads(SLACK_THREADS)
                            notes.each { block ->
                                def tag = block.tokenize(' ')[0]
                                def known = threads[tag]
                                def targets = (known instanceof List && known) ? known : SlackChannels
                                targets.each { channel ->
                                    slackSend(
                                        botUser: true,
                                        channel: channel.toString(),
                                        color: '#FFA500',
                                        message: "[${env.JOB_NAME}]: CVE map changed after ${tag} was already recorded.\n${block}",
                                        failOnError: false
                                    )
                                }
                            }
                        }
                    }
                    if (mapHash && revisions) {
                        storeCveRev('MySQL.cve-rev', revisions)
                    }
                    if (pendingRev) {
                        storeCveRev('MySQL.cve-pending', pendingRev)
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
                    env.MYSQL_TRACKED_CSV = '0'
                    def text
                    if (count == 0 && env.MYSQL_CVE_REFRESH == '1') {
                        text = 'CVE map changed. Refreshed recorded tag CSV.'
                    } else if (count == 0 && env.MYSQL_SEEDED == '1') {
                        text = 'Seeded tag baseline. No CSV.'
                    } else if (count == 0) {
                        text = 'No new tags.'
                    } else {
                        def csvs = sh(
                            script: "find csv_output -maxdepth 1 -type f -name '*_no_ai.csv' -printf '%f\\n' | sort | paste -sd, -",
                            returnStdout: true
                        ).trim()
                        if (csvs) {
                            env.MYSQL_TRACKED_CSV = '1'
                        }
                        text = csvs ? "CSV written: ${csvs}" : "New tags: ${count}. No CSV."
                    }
                    if (count == 0 && result == 'SUCCESS' && env.MYSQL_CVE_REFRESH != '1') {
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
            archiveArtifacts artifacts: 'mysql-status.txt, *.newtags, *.last, *.cve-rev, slack-threads.json, csv_output/**/*.csv, csv_refresh/**/*.csv, csv_state/**/*.csv', allowEmptyArchive: true
            script {
                // SUCCESS means a CSV was written. NOT_BUILT is a quiet hour.
                // A CVE refresh is SUCCESS too, but it must not start the AI job.
                // quietPeriod lets this build finish so specific(SOURCE_BUILD)
                // can see the archived CSV and slack-threads.json.
                def result = currentBuild.currentResult ?: 'SUCCESS'
                // A 9.x-only tag is still SUCCESS and has no *_no_ai.csv.
                // Starting the downstream jobs then fails their artifact copy.
                def tracked = env.MYSQL_TRACKED_CSV == '1'
                def refresh = env.MYSQL_CVE_REFRESH == '1'
                if (result == 'SUCCESS' && tracked) {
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
                if (result == 'SUCCESS' && refresh) {
                    def published = false
                    try {
                        def sheetRun = build job: SHEET_JOB, wait: true, propagate: false, quietPeriod: 60, parameters: [
                            string(name: 'SOURCE_JOB', value: env.JOB_NAME),
                            string(name: 'SOURCE_BUILD', value: env.BUILD_NUMBER),
                            string(name: 'CSV_FILTER', value: 'csv_refresh/*_no_ai.csv'),
                        ]
                        published = sheetRun?.result == 'SUCCESS'
                    } catch (Exception err) {
                        if (err instanceof InterruptedException) {
                            throw err
                        }
                        echo "WARNING: did not start ${SHEET_JOB}: ${err}"
                    }
                    if (published && fileExists('MySQL.cve-pending')) {
                        def pending = loadCveRev('MySQL.cve-pending')
                        def rev = loadCveRev('MySQL.cve-rev')
                        pending.each { tag, item ->
                            rev[tag] = item
                        }
                        storeCveRev('MySQL.cve-rev', rev)
                        sh 'mkdir -p csv_state && cp -f csv_state_new/*.csv csv_state/'
                        archiveArtifacts artifacts: '*.cve-rev,csv_state/**/*.csv', allowEmptyArchive: false
                    } else if (fileExists('MySQL.cve-pending')) {
                        echo 'WARNING CVE refresh was not published. Recorded map hash stays unchanged.'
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
