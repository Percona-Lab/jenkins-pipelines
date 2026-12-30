// Starts a release of PMM Extensions, which is the Release workflow of percona/pmm-extensions, and
// returns one line for Slack. type is 'rc' or 'stable'. An RC gets the next number, and is not
// started when nothing changed since the last one. Runs inside a node. PMM ships without
// Extensions, so a problem here never fails the job.
String call(String type, String version) {
    String branch = "refs/heads/release/v${version}"
    String stableTag = "refs/tags/v${version}"
    String rcTag = "refs/tags/v${version}rc"
    try {
        // What exists in pmm-extensions: the stable tag, the head commit of the release branch, and the
        // highest vX.Y.ZrcN tag with its commit. Extensions tags are lightweight, so a tag is its commit.
        def released = false
        def branchHead = ''
        def lastRc = 0
        def lastRcCommit = ''

        // One line for each of these refs that exists: <commit><TAB><ref>
        def refs = sh(returnStdout: true, script: "git ls-remote --refs https://github.com/percona/pmm-extensions.git ${branch} ${stableTag} '${rcTag}*'").trim()
        for (line in refs.split('\n')) {
            def parts = line.split('\t')
            if (parts.size() != 2) {
                continue
            }
            def commit = parts[0]
            def ref = parts[1]
            if (ref == stableTag) {
                released = true
            } else if (ref == branch) {
                branchHead = commit
            } else if (ref.startsWith(rcTag)) {
                // refs/tags/v3.13.0rc2 -> 2
                def number = ref.substring(rcTag.length())
                if (number ==~ /[0-9]+/ && number.toInteger() > lastRc) {
                    lastRc = number.toInteger()
                    lastRcCommit = commit
                }
            }
        }

        if (released) {
            return "v${version} is already released"
        }

        def rcNumber = ''
        if (type == 'rc') {
            // Without a release branch the workflow cuts rc1 from main. For a patch release a person
            // decides what goes in, so the branch has to exist first: by hand, or with release type prep.
            if (lastRc == 0 && !branchHead && !version.endsWith('.0')) {
                return "there is no release/v${version} branch, which a patch release needs before its first RC"
            }
            if (lastRc > 0 && !branchHead) {
                return "v${version}rc${lastRc} exists, but the release/v${version} branch does not"
            }
            if (lastRc > 0 && branchHead == lastRcCommit) {
                return "no changes since v${version}rc${lastRc}"
            }
            rcNumber = "${lastRc + 1}"
        } else if (!branchHead) {
            return "there is no release/v${version} branch to release"
        }

        def body = """{"ref":"main","inputs":{"release_type":"${type}","version":"${version}","rc_number":"${rcNumber}"}}"""
        withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GITHUB_API_TOKEN')]) {
            withEnv(["BODY=${body}"]) {
                sh '''
                    curl -fsS -X POST \
                        -H "Accept: application/vnd.github+json" \
                        -H "Authorization: token ${GITHUB_API_TOKEN}" \
                        "https://api.github.com/repos/percona/pmm-extensions/actions/workflows/release.yml/dispatches" \
                        -d "${BODY}"
                '''
            }
        }
        return type == 'rc' ? "v${version}rc${rcNumber} release requested" : "v${version} release requested"
    } catch (e) {
        return "could not start the ${type} release: ${e.message}"
    }
}
