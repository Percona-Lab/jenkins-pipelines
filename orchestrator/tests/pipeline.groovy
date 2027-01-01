// Execute the actual pipelines with local Jenkins steps. test_jobs.py exercises the commands they issue.
def replay(String name, Map options = [:]) {
    def calls = []
    def scripts = 'https://github.com/Percona-Lab/jenkins-pipelines.git'
    def params = [
        CLOUD: 'Hetzner',
        GIT_REPO: 'https://github.com/percona/orchestrator',
        BRANCH: 'master',
        EXPECTED_SHA: options.legacy || options.timer ? '' : 'a' * 40,
        JENKINS_SCRIPTS_REPO: options.repository ?: scripts,
        JENKINS_SCRIPTS_BRANCH: options.branch ?: 'orchestrator',
    ]
    def env = [:]
    def scm = new Object()
    def count = 0
    def stopped = false
    def token = false
    def passthrough = { Closure body -> body() }
    def ignore = { ignored = null -> }
    def steps = [
        params: params, env: env, scm: scm,
        currentBuild: [getBuildCauses: { kind ->
            assert kind == 'hudson.triggers.TimerTrigger$TimerTriggerCause'
            options.timer ? [[cause:'timer']] : []
        }],
        pipeline: passthrough, agent: passthrough, options: passthrough, stages: passthrough,
        steps: passthrough, script: passthrough, label: ignore, timeout: ignore, echo: ignore,
        copyArtifactPermission: ignore, skipDefaultCheckout: ignore, skipStagesAfterUnstable: ignore, buildDiscarder: ignore, logRotator: ignore,
        stage: { stage, Closure body -> if (!stopped) { body() } },
        deleteDir: { calls << 'clean' },
        string: { args -> args },
        withCredentials: { bindings, Closure body ->
            assert bindings == [[credentialsId: 'JNKPercona', variable: 'JNKPercona_token']] && !token
            token = true
            try { body() } finally { token = false }
        },
        checkout: { requested ->
            assert requested.is(scm)
            calls << 'scripts'
            count++
            [GIT_URL: scripts, GIT_BRANCH: 'origin/orchestrator',
             GIT_COMMIT: options.moved && count > 1 ? 'c' * 40 : 'b' * 40]
        },
        sh: { command ->
            assert env.SCRIPTS_SHA == 'b' * 40
            if (name == 'cve-check') {
                assert env.CVE_INPUT_REPOSITORY == params.GIT_REPO
                assert env.CVE_INPUT_BRANCH == params.BRANCH
                assert env.CVE_SCRIPTS_BRANCH == params.JENKINS_SCRIPTS_BRANCH
                assert env.CVE_SCAN_TIMER == (options.timer ? 'true' : 'false')
            }
            // Only the product clone may see the GitHub token, never the product's tests.
            assert token == command.startsWith('./orchestrator/local/checkout ')
            calls << command.toString()
            if (command.endsWith("checkout ${options.wrong}")) {
                throw new IllegalStateException('Wrong SHA')
            }
        },
        archiveArtifacts: { args ->
            assert args.followSymlinks == false && !args.allowEmptyArchive
            calls << "archive ${args.artifacts}".toString()
        },
        fileExists: { path ->
            path == 'cve-report.json' ? !options.noReport : path == 'scanner-proof.json' && !options.noProof
        },
        readFile: { path ->
            calls << "read ${path}".toString()
            options[path] ?: (path == 'cve-tests.result' ? 'PASSED' : 'SUCCESS')
        },
        unstable: { message -> stopped = true },
        error: { message -> throw new IllegalStateException(message) },
    ]
    def source = new File("orchestrator/jenkins/orchestrator-${name}.groovy")
    try {
        new GroovyShell(new Binding(steps)).evaluate(source)
        return [result: stopped ? 'UNSTABLE' : 'SUCCESS', calls: calls]
    } catch (IllegalStateException failure) {
        return [result: 'FAILURE', calls: calls, reason: failure.message]
    }
}

def expected = { kind ->
    ['clean', 'scripts', "./orchestrator/local/checkout ${kind}".toString(),
     "archive checkout-proof/${kind}.json".toString(),
     "./orchestrator/local/run-${kind}-tests".toString()] +
    (kind == 'cve' ? ['archive cve-report.json', 'archive scanner-proof.json'] : []) + ["read ${kind}-tests.result".toString()]
}
assert replay('cve-check') == [result: 'SUCCESS', calls: expected('cve')]
assert replay('pipeline') == [result: 'SUCCESS', calls: expected('integration') + expected('system')]
['cve-check', 'pipeline'].each { name ->
    for (bad in [[repository: 'https://example.invalid/other.git'], [branch: 'other']]) {
        def result = replay(name, bad)
        assert result.result == 'FAILURE'
        assert result.calls == ['clean', 'scripts']
    }
}
['cve', 'integration', 'system'].each { kind ->
    def result = replay(kind == 'cve' ? 'cve-check' : 'pipeline', [wrong: kind])
    assert result.result == 'FAILURE' && result.reason == 'Wrong SHA'
    assert result.calls.last() == "./orchestrator/local/checkout ${kind}"
}
def moved = replay('pipeline', [moved: true])
assert moved.result == 'FAILURE' && moved.calls == expected('integration') + ['clean', 'scripts']
def findings = replay('cve-check', ['cve-tests.result': 'FAILED'])
assert findings.result == 'FAILURE' && findings.calls == expected('cve')
assert replay('cve-check', [noReport: true]).result == 'FAILURE'
assert replay('cve-check', [noProof: true]).result == 'FAILURE'
assert replay('cve-check', [timer: true, noProof: true, noReport: true]).result == 'FAILURE'
assert replay('cve-check', [timer: true, 'cve-tests.result': 'FAILED']) == findings
assert replay('cve-check', [legacy: true, noReport: true, noProof: true]).result == 'SUCCESS'
assert replay('cve-check', [legacy: true, noReport: true, noProof: true, 'cve-tests.result': 'WARNING']).result == 'UNSTABLE'
assert replay('pipeline', ['integration-tests.result': 'FAILURE']).result == 'FAILURE'
assert replay('pipeline', ['system-tests.result': 'UNSTABLE']).result == 'UNSTABLE'
println 'Groovy replay passed for both pipelines, including all three checkout failures and changed scripts.'
