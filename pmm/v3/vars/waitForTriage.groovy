// Waits until a pmm-qa nightly report (nightly/reports/<reportId>.json) has no "Investigator routine"
// claims left: finding.sh drops a claim when it publishes that cause. Polls every 10 minutes outside a
// node, and returns false once the hours are up.
boolean call(String reportId, String nodeLabel, int hours) {
    for (int i = 0; i < hours * 6; i++) {
        // Also lets GitHub Pages serve claims published just before the first read.
        sleep(time: 10, unit: 'MINUTES')
        def open = ''
        node(nodeLabel) {
            open = sh(returnStdout: true, script: 'curl -fsS --max-time 30 ' +
                "\"https://percona.github.io/pmm-qa/nightly/reports/${reportId}.json?t=\$(date +%s)\" | " +
                "jq '[.claims // [] | .[] | select(.by == \"Investigator routine\")] | length' || true").trim()
        }
        if (open == '0') {
            return true
        }
    }
    return false
}
