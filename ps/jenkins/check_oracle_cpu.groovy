def STATE = 'cpu-state.json'
def BUGS = 'cpu-bug-cve.json'
def MANIFEST = 'cpu-notify.json'
def REPORT = 'cpu-run.json'
def STATUS = 'cpu-status.txt'
def POLL_RC = 'cpu-poll.rc'

def cpuThrowableText(err) {
    def sw = new StringWriter()
    def pw = new PrintWriter(sw)
    err.printStackTrace(pw)
    pw.flush()
    return sw.toString()
}

def cpuNote(Map event) {
    // reportPath is an argument. A method cannot see a script-local def.
    def reportPath = event.reportPath
    try {
        writeFile file: 'cpu-note.json', text: groovy.json.JsonOutput.toJson(event)
        sh "python3 check_oracle_cpu.py note ${reportPath} cpu-note.json"
    } catch (Exception err) {
        if (err instanceof InterruptedException) {
            throw err
        }
        echo "WARNING cpu report note failed: ${err}"
    }
}

def cpuArchiveMapping(String reportPath, String bugArtifact, List names) {
    def remembered = names.findAll { fileExists(it) }
    if (!remembered || !remembered.contains(bugArtifact)) {
        return
    }
    def archived = remembered.join(',')
    archiveArtifacts artifacts: archived, allowEmptyArchive: true
    // post archives the checkpoint only after this map publish, or when
    // the poll was unchanged. An archive failure must not publish a
    // newer checkpoint than the map.
    env.CPU_MAP_ARCHIVED = '1'
    cpuNote([
        reportPath: reportPath,
        level: 'ok',
        outcome: 'published',
        area: 'archive',
        message: 'Bug to CVE map archived.',
    ])
}

def cpuReadJson(String path) {
    if (!fileExists(path)) {
        return null
    }
    try {
        // returnPojo avoids net.sf.json types and the forbidden JsonSlurper.
        return readJSON(file: path, returnPojo: true)
    } catch (Exception err) {
        if (err instanceof InterruptedException) {
            throw err
        }
        echo "WARNING cpu ${path} is unreadable: ${err}"
        return null
    }
}

def cpuNotifyCount(Object manifest) {
    if (!(manifest instanceof Map)) {
        return -1
    }
    def items = manifest.items
    if (!(items instanceof List)) {
        return -1
    }
    return items.size()
}

def cpuPollDecision(String reportPath, String manifestPath) {
    // Missing comparison data is not "unchanged". Callers archive.
    // The manifest is read on its own so a bad report cannot hide Slack.
    def report = cpuReadJson(reportPath)
    def notify = cpuNotifyCount(cpuReadJson(manifestPath))
    if (!(report instanceof Map)) {
        echo 'WARNING cpu run record is unreadable.'
        return [readable: false, usable: true, degraded: true, changed: null, notify: notify]
    }
    def changed = null
    if (report.state_changed == true) {
        changed = true
    } else if (report.state_changed == false) {
        changed = false
    }
    return [
        readable: true,
        usable: report.usable == true,
        degraded: report.degraded == true,
        changed: changed,
        notify: notify,
    ]
}

// Ten advisories, not five. A fix can land in a later tag for a CVE
// published in an older CPU or CSPU, and the stored JSON stays small.
def ADVISORY_COUNT = '10'
def SLACK_CHANNEL = '#eol-dev'
// The tag job also has its own cron at minute 5. This trigger covers a
// run that is still going at that minute, or a manual run. Recent
// builds finish in under 3 minutes (max 174s). Five minutes lets this
// build finish and become the copy source before the tag job reads
// cpu-bug-cve.json. A quiet poll does not start the tag job. The tag
// cron already runs when there is no new advisory.
def TAG_JOB = 'check-mysql-repo'
def TAG_QUIET_SECONDS = 300

pipeline {
    agent {
        label 'docker'
    }
    parameters {
        booleanParam(
            name: 'IGNORE_STATE',
            defaultValue: false,
            description: 'Reset CVE comparison for this run. Cached bug maps, pending Slack messages, and thread ids are kept. The newest advisory is reported as a first list.'
        )
        choice(
            name: 'NOTIFY',
            choices: ['none', 'latest', 'all'],
            description: 'Also post unchanged advisories. latest is the newest report only. all posts every watched report, each in its own Slack thread.'
        )
    }
    triggers {
        // Minute 0 every hour. check-mysql-repo is minute 5. H would
        // hash a different minute for each job name, so the gap would
        // not be five minutes.
        cron('0 * * * *')
    }
    options {
        disableConcurrentBuilds()
        // Each Oracle read aborts after 120 s of socket silence. A slow
        // body can still run without end, and disableConcurrentBuilds
        // then holds every later cron trigger until that build finishes.
        timeout(time: 30, unit: 'MINUTES')
        // removeLastBuild stays false. LogRotator then keeps the last
        // successful build and the last stable build, including their
        // artifacts, after NOT_BUILT polls rotate the rest.
        // setKeepLog would also keep artifacts and skip that rotation.
        buildDiscarder(logRotator(numToKeepStr: '100', artifactNumToKeepStr: '10'))
        timestamps()
        // Production mode rejects copyArtifacts unless the source job names
        // the reader. This job copies its own last build. '*' also covers a
        // later job that reads the bug map.
        copyArtifactPermission('*')
    }
    stages {
        stage('Fetch scripts') {
            steps {
                // Drop a reused workspace before any download. post { always }
                // archives cpu-state.json if it is still present, and curl -o
                // leaves an existing file untouched when the GET fails.
                sh "rm -rf ${STATE} ${BUGS} ${MANIFEST} ${REPORT} ${STATUS} ${POLL_RC} cpu-description.txt cpu-note.json cpu-thread.json check_oracle_cpu.py oracle_cpu tests"
                // mysql-sandbox is a private repo. Anonymous fetches from
                // raw.githubusercontent.com return 404. Use a Jenkins-stored
                // token. main is not a pinned SHA, so each build downloads
                // the current scripts.
                script {
                    withCredentials([string(credentialsId: 'Github_Integration', variable: 'GITHUB_API_TOKEN')]) {
                        def sandboxFetch = load 'ps/jenkins/sandbox_fetch.groovy'
                        sandboxFetch.fetch(
                            'https://raw.githubusercontent.com/Percona-Lab/mysql-sandbox/main/jenkins',
                            [
                                'check_oracle_cpu.py',
                                'oracle_cpu/__init__.py',
                                'oracle_cpu/core.py',
                                'oracle_cpu/diagnostics.py',
                                'oracle_cpu/pipeline.py',
                                'oracle_cpu/state.py',
                                'tests/__init__.py',
                                'tests/test_oracle_cpu.py',
                            ]
                        )
                    }
                }
            }
        }
        stage('Test') {
            steps {
                // post reads these files. A failed test must not summarize
                // the previous build's workspace copy.
                sh "rm -rf ${STATE} ${BUGS} ${MANIFEST} ${REPORT} ${STATUS} ${POLL_RC} cpu-description.txt cpu-note.json cpu-thread.json"
                sh 'python3 -m unittest discover -s tests -t . -p test_oracle_cpu.py'
            }
        }
        stage('Check advisories') {
            steps {
                script {
                    // Newest completed build that archived the checkpoint.
                    // post { always } stores it for every result, including
                    // NOT_BUILT and ABORTED, when the workspace still has the
                    // file. A build that never got that far has none, so the
                    // walk continues.
                    def run = currentBuild.previousBuild
                    while (run != null) {
                        copyArtifacts(
                            projectName: env.JOB_NAME,
                            selector: [$class: 'SpecificBuildSelector', buildNumber: "${run.number}"],
                            filter: STATE,
                            optional: true,
                            flatten: true,
                            fingerprintArtifacts: false
                        )
                        if (fileExists(STATE)) {
                            break
                        }
                        run = run.previousBuild
                    }
                }
                script {
                    def notifyMode = params.NOTIFY ?: 'none'
                    if (!(notifyMode in ['none', 'latest', 'all'])) {
                        notifyMode = 'none'
                    }
                    env.CPU_NOTIFY_MODE = notifyMode
                }
                sh """
                    set +e
                    python3 check_oracle_cpu.py \\
                        --state ${STATE} \\
                        --bugs ${BUGS} \\
                        --notify-manifest ${MANIFEST} \\
                        --report ${REPORT} \\
                        --notify ${env.CPU_NOTIFY_MODE} \\
                        ${params.IGNORE_STATE ? '--ignore-state' : ''} \\
                        --count ${ADVISORY_COUNT}
                    echo \$? > ${POLL_RC}
                """
                script {
                    def haveBugs = fileExists(BUGS)
                    def haveState = fileExists(STATE)
                    def remembered = haveState ? [STATE, BUGS] : [BUGS]
                    def pollRc = fileExists(POLL_RC) ? readFile(POLL_RC).trim() : '1'
                    // Archive the mapping before the checkpoint check. A failed
                    // state replace can leave cpu-bug-cve.json and no state file.
                    if (pollRc != '0' && haveBugs) {
                        cpuArchiveMapping(REPORT, BUGS, remembered)
                        unstable('Oracle CPU poll failed after writing a mapping. Mapping archived.')
                    } else if (pollRc != '0') {
                        error 'Oracle CPU poll produced no usable mapping.'
                    }
                    def decision = cpuPollDecision(REPORT, MANIFEST)
                    env.CPU_UNCHANGED = '0'
                    env.CPU_NOTIFY = '0'
                    if (!decision.readable || decision.degraded) {
                        unstable('Oracle CPU collection degraded. Previous state kept for failed advisories.')
                    }
                    // false/0 is the only unchanged poll. A missing comparison
                    // or an unreadable manifest still archives.
                    def unchanged = pollRc == '0' && decision.readable && !decision.degraded && decision.changed == false && decision.notify == 0
                    if (unchanged) {
                        env.CPU_UNCHANGED = '1'
                    } else if (!haveBugs) {
                        error 'Oracle CPU poll has no mapping to archive.'
                    } else if (pollRc == '0') {
                        cpuArchiveMapping(REPORT, BUGS, remembered)
                    }
                    if (decision.notify > 0) {
                        env.CPU_NOTIFY = '1'
                    }
                }
            }
        }
        stage('Notify') {
            when {
                environment name: 'CPU_NOTIFY', value: '1'
            }
            steps {
                script {
                    def manifest = cpuReadJson(MANIFEST)
                    def items = (manifest instanceof Map) ? manifest.items : null
                    if (!(items instanceof List)) {
                        unstable('Oracle CPU notify manifest is unreadable.')
                        return
                    }
                    def threads = [:]
                    if (fileExists(STATE)) {
                        def state = cpuReadJson(STATE)
                        // A failed read is not an empty thread map. Starting
                        // new roots and then acking would replace saved ids.
                        if (!(state instanceof Map)) {
                            unstable('Oracle CPU checkpoint is unreadable. Slack deferred.')
                            return
                        }
                        if (state.threads instanceof Map) {
                            threads = state.threads
                        }
                    }
                    def blockedSlugs = []
                    for (def item : items) {
                        if (!(item instanceof Map)) {
                            continue
                        }
                        def slug = (item.slug ?: '').toString().trim()
                        def pendingId = (item.pending_id ?: '').toString().trim()
                        def changed = item.changed == true
                        def text = (item.text ?: '').toString().trim()
                        if (!slug || !text) {
                            continue
                        }
                        if (blockedSlugs.contains(slug)) {
                            echo "WARNING cpu Slack skipped ${slug}; an older message for this advisory was not delivered."
                            cpuNote([
                                reportPath: REPORT,
                                level: 'warning',
                                outcome: 'failed',
                                area: 'slack',
                                slug: slug,
                                message: "Slack skipped ${slug}; an older message for this advisory was not delivered.",
                                fallback: 'message stays pending',
                                impact: 'it is sent after the older message succeeds',
                            ])
                            continue
                        }
                        def recorded = false
                        try {
                            def linkLines = []
                            // Permalink. After this build finishes, a SUCCESS
                            // or UNSTABLE result becomes this file. NOT_BUILT
                            // does not move it.
                            linkLines << "Bug to CVE map: ${JOB_URL}lastSuccessfulBuild/artifact/${BUGS}"
                            linkLines << "State: ${JOB_URL}lastSuccessfulBuild/artifact/${STATE}"
                            def message = "[${JOB_NAME}]: Oracle CPU/CSPU CVE change\n${text}"
                            if (changed) {
                                message = "${message}\n\n${linkLines.join('\n')}"
                            }
                            def threadId = ''
                            def thread = threads[slug]
                            if (thread instanceof Map && thread.threadId) {
                                threadId = thread.threadId.toString()
                            }
                            def target = threadId ? threadId : SLACK_CHANNEL
                            // failOnError true sets the build to FAILURE before
                            // throwing. A failed send returns null when
                            // failOnError is left false.
                            def response = null
                            def delivered = false
                            def deliveredOn = 0
                            def misses = []
                            for (attempt in [1, 2, 3]) {
                                response = slackSend(
                                    botUser: true,
                                    channel: target,
                                    color: '#00FF00',
                                    message: message,
                                    failOnError: false
                                )
                                if (response != null && (threadId || response.threadId)) {
                                    delivered = true
                                    deliveredOn = attempt
                                    break
                                }
                                misses << "attempt ${attempt}/3: slackSend returned null"
                                echo "WARNING cpu Slack attempt ${attempt}/3 failed for ${slug}: empty response"
                                response = null
                            }
                            if (!delivered) {
                                blockedSlugs.add(slug)
                                def failMessage = pendingId
                                    ? "Slack delivery failed for ${slug} after 3 attempts. Notification stays pending."
                                    : "Slack delivery failed for ${slug} after 3 attempts."
                                echo "WARNING cpu ${failMessage}"
                                cpuNote([
                                    reportPath: REPORT,
                                    level: 'warning',
                                    outcome: 'failed',
                                    area: 'slack',
                                    slug: slug,
                                    attempts: 3,
                                    message: failMessage,
                                    fallback: pendingId ? 'pending message kept' : 'not queued',
                                    impact: pendingId ? 'the next poll sends it again' : 'this unchanged post is not retried from pending',
                                    exception: misses.join('\n'),
                                ])
                                recorded = true
                                unstable(failMessage)
                            } else {
                                def ackCmd = "python3 check_oracle_cpu.py ack ${STATE}"
                                if (!threadId) {
                                    writeFile file: 'cpu-thread.json', text: groovy.json.JsonOutput.toJson([
                                        channelId: response.channelId,
                                        ts: response.ts,
                                        threadId: response.threadId,
                                    ])
                                    ackCmd = "${ackCmd} --thread ${slug} cpu-thread.json"
                                    threadId = response.threadId
                                    threads[slug] = [threadId: threadId]
                                }
                                if (pendingId) {
                                    ackCmd = "${ackCmd} --pending '${pendingId}'"
                                }
                                if (pendingId || ackCmd.contains('--thread')) {
                                    sh ackCmd
                                    archiveArtifacts artifacts: STATE, allowEmptyArchive: false
                                }
                                def sentMessage = misses
                                    ? "Slack notification delivered for ${slug} on attempt ${deliveredOn}/3."
                                    : "Slack notification delivered for ${slug}."
                                cpuNote([
                                    reportPath: REPORT,
                                    level: misses ? 'info' : 'ok',
                                    outcome: 'delivered',
                                    area: 'slack',
                                    slug: slug,
                                    attempts: deliveredOn,
                                    message: sentMessage,
                                    exception: misses.join('\n'),
                                ])
                                if (threadId && fileExists(BUGS)) {
                                    def slackUpload = load 'ps/jenkins/slack_upload.groovy'
                                    slackUpload.upload(threadId, BUGS)
                                }
                            }
                        } catch (Exception err) {
                            if (err instanceof InterruptedException) {
                                throw err
                            }
                            blockedSlugs.add(slug)
                            echo "WARNING cpu Slack failed for ${slug}: ${err}"
                            if (!recorded) {
                                cpuNote([
                                    reportPath: REPORT,
                                    level: 'warning',
                                    outcome: 'failed',
                                    area: 'slack',
                                    slug: slug,
                                    message: "Slack send failed for ${slug}: ${err}",
                                    fallback: 'pending message kept',
                                    impact: 'the next poll sends it again',
                                    exception: cpuThrowableText(err),
                                ])
                            }
                            unstable("Slack delivery failed for ${slug}. Message stays pending.")
                        }
                    }
                    cpuArchiveMapping(REPORT, BUGS, [STATE, BUGS])
                }
            }
        }
        stage('Mark unchanged') {
            steps {
                script {
                    def result = currentBuild.currentResult ?: currentBuild.result ?: 'SUCCESS'
                    if (env.CPU_UNCHANGED == '1' && result == 'SUCCESS') {
                        currentBuild.result = 'NOT_BUILT'
                    }
                }
            }
        }
    }
    post {
        always {
            script {
                try {
                    def result = currentBuild.currentResult ?: currentBuild.result ?: 'SUCCESS'
                    sh "python3 check_oracle_cpu.py status ${REPORT} ${STATE} ${STATUS} cpu-description.txt ${result}"
                } catch (Exception err) {
                    if (err instanceof InterruptedException) {
                        throw err
                    }
                    echo "WARNING cpu status summary failed: ${err}"
                }
                try {
                    def resultNow = currentBuild.currentResult ?: currentBuild.result ?: 'SUCCESS'
                    if (resultNow == 'NOT_BUILT') {
                        def mapUrl = "${env.JOB_URL}lastSuccessfulBuild/artifact/${BUGS}"
                        currentBuild.description = "No new CVEs or mapping changes. <a href=\"${mapUrl}\">Bug to CVE map</a>"
                    } else if (fileExists('cpu-description.txt')) {
                        currentBuild.description = readFile('cpu-description.txt').trim()
                    }
                    if (fileExists(STATUS)) {
                        echo readFile(STATUS)
                        archiveArtifacts artifacts: STATUS, allowEmptyArchive: true
                    }
                } catch (Exception err) {
                    if (err instanceof InterruptedException) {
                        throw err
                    }
                    echo "WARNING cpu status publish failed: ${err}"
                }
                // LogRotator keeps artifacts for the last successful build
                // and the last stable build. ABORTED and NOT_BUILT are
                // neither, and artifactNumToKeep 10 deletes the older
                // copies. Archive the workspace checkpoint on every result
                // so a later unchanged build still has the acked file.
                try {
                    def publishCheckpoint = env.CPU_MAP_ARCHIVED == '1' || env.CPU_UNCHANGED == '1'
                    if (fileExists(STATE) && publishCheckpoint) {
                        archiveArtifacts artifacts: STATE, allowEmptyArchive: false
                    } else if (fileExists(STATE)) {
                        echo 'WARNING cpu checkpoint left unpublished because the map was not archived.'
                    }
                } catch (Exception err) {
                    if (err instanceof InterruptedException) {
                        throw err
                    }
                    echo "WARNING cpu checkpoint archive failed: ${err}"
                }
                def resultForTag = currentBuild.currentResult ?: currentBuild.result ?: 'SUCCESS'
                if (resultForTag == 'SUCCESS') {
                    try {
                        build job: TAG_JOB, wait: false, propagate: false, quietPeriod: TAG_QUIET_SECONDS
                    } catch (Exception err) {
                        if (err instanceof InterruptedException) {
                            throw err
                        }
                        echo "WARNING: did not start ${TAG_JOB}: ${err}"
                    }
                }
            }
        }
    }
}
