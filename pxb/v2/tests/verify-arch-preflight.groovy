// Execute each real Jenkinsfile only up to its Declarative pipeline boundary.
// No worker allocation, shell step or credential binding runs.
class PipelineBoundary extends RuntimeException {}
class RejectedArch extends RuntimeException {
    RejectedArch(String message) { super(message) }
}

// Collects the agent labels of a pipeline block. It opens only the blocks that
// can hold an agent, so no step runs.
class AgentLabels {
    List<String> found = []
    def methodMissing(String name, args) {
        List list = args as List
        if (name == 'label') {
            found << list[0].toString()
        } else if (name in ['agent', 'stages', 'stage', 'parallel'] && list && list[-1] instanceof Closure) {
            Closure block = list[-1]
            block.delegate = this
            block.resolveStrategy = Closure.DELEGATE_FIRST
            block.call()
        }
        null
    }
    def propertyMissing(String name) { null }
}

def files = new File('pxb/v2/jenkins').listFiles().findAll { it.name.endsWith('.groovy') }.sort { it.name }
files << new File('pxc/jenkins/prepare-pxc-build-docker.groovy')
// The pipelines that pick their worker label from ARCH and CLOUD.
def labelFiles = files.findAll {
    it.name ==~ /percona-xtrabackup-(8\.0|8\.1|9\.x)-(compile-pipeline|test-pipeline|single-platform)\.groovy/
}
assert labelFiles.size() == 7
int failures = 0
int cases = 0
int labelCases = 0
files.each { file ->
    def valid = file.name.contains('-2.4-') ? ['x86_64'] : ['x86_64', 'aarch64']
    ['Hetzner', 'AWS'].each { cloud ->
        [null, '', 'arm64', 'invalid', 'x86_64', 'aarch64'].each { arch ->
            boolean accepted = false
            List<String> labels = []
            def bindings = new Binding([
                params: [ARCH: arch, CLOUD: cloud],
                error: { message -> throw new RejectedArch(message.toString()) },
                pipeline: { Closure body ->
                    if (file in labelFiles) {
                        def agents = new AgentLabels()
                        body.delegate = agents
                        body.resolveStrategy = Closure.DELEGATE_FIRST
                        body.call()
                        labels = agents.found
                    }
                    throw new PipelineBoundary()
                },
            ])
            try {
                new GroovyShell(bindings).evaluate(file)
                throw new AssertionError("${file.name} did not reach a pipeline or reject ARCH")
            } catch (PipelineBoundary ignored) {
                accepted = true
            } catch (RejectedArch rejected) {
                assert rejected.message.contains('ARCH') : rejected.message
            }
            cases++
            if (accepted != (arch in valid)) {
                failures++
                println "FAIL ${file.name}: ARCH=${arch}, CLOUD=${cloud}, accepted=${accepted} before pipeline boundary"
            }
            if (accepted && file in labelFiles) {
                // An aarch64 run uses the AWS label for both CLOUD values.
                String expected = arch == 'aarch64' ? 'docker-32gb-aarch64'
                    : (cloud == 'AWS' ? 'docker-32gb' : 'docker-x64')
                labelCases++
                if (!(expected in labels) || 'docker-aarch64' in labels) {
                    failures++
                    println "FAIL ${file.name}: ARCH=${arch}, CLOUD=${cloud}, agent labels=${labels}, expected ${expected}"
                }
            }
        }
    }
}
println "ARCH preflight: ${cases - failures}/${cases} cases passed across ${files.size()} actual Jenkinsfiles"
println "Worker labels: ${labelCases} cases checked across ${labelFiles.size()} pipelines"
assert failures == 0 : "${failures} ARCH or worker label behaviors failed"
