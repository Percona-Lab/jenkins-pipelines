import groovy.json.JsonOutput

// Evaluate the real JJB output, including both product-test targets.
File root = new File('.').canonicalFile
File rendered = java.nio.file.Files.createTempDirectory('pxb-default-matrix-').toFile()
def legacyPlatforms = [
    '8.0': ['centos:8', 'oraclelinux:9', 'ubuntu:focal', 'ubuntu:jammy',
            'ubuntu:noble', 'debian:bullseye', 'debian:bookworm', 'asan'],
    '8.1': ['centos:8', 'oraclelinux:9', 'ubuntu:focal', 'ubuntu:jammy',
            'ubuntu:noble', 'debian:bullseye', 'debian:bookworm', 'asan'],
    '9.x': ['oraclelinux:9', 'ubuntu:jammy', 'ubuntu:noble',
            'debian:bookworm', 'debian:trixie', 'asan'],
]
def additions = [
    '8.0': [['oraclelinux:9', 'aarch64']],
    '8.1': [['oraclelinux:9', 'aarch64']],
    '9.x': [['amazonlinux:2023', 'aarch64'], ['amazonlinux:2023', 'x86_64']],
]

List<Map> combinations(Map axes) {
    List<Map> rows = [[:]]
    axes.each { name, values ->
        rows = rows.collectMany { row -> values.collect { value -> row + [(name): value] } }
    }
    rows
}

Set<String> rowKeys(List<Map> rows) {
    rows.collect { row -> row.sort().collect { key, value -> "${key}=${value}" }.join(',') }.toSet()
}

// Jenkins binds build parameters as strings, so a boolean arrives as "true" or "false".
Set<String> selected(List<Map> rows, String expression, String withAarch64 = 'false') {
    def script = new GroovyShell().parse(expression ?: 'true')
    rowKeys(rows.findAll { row ->
        script.binding = new Binding(row + [WITH_AARCH64: withAarch64])
        def result = script.run()
        assert result instanceof Boolean: "Filter did not return a boolean: ${expression}"
        result
    })
}

try {
    def process = new ProcessBuilder('jenkins-jobs', 'test',
        new File(root, 'pxb/v2/jenkins').path, '--config-xml', '-o', rendered.path)
        .directory(root).redirectErrorStream(true).start()
    StringBuffer output = new StringBuffer()
    process.consumeProcessOutput(output, output)
    process.waitForOrKill(45000)
    assert process.exitValue() == 0: "JJB rendering failed:\n${output}"
    assert rendered.listFiles().count { new File(it, 'config.xml').isFile() } == 27

    List<String> failures = []
    List<Map> results = []
    def assertSwitch = { String name ->
        def job = new XmlParser(false, false).parse(new File(rendered, "${name}/config.xml"))
        def switches = job.'**'.findAll {
            it.name() == 'hudson.model.BooleanParameterDefinition' && it.'name'.text() == 'WITH_AARCH64'
        }
        assert switches.size() == 1: "${name} must declare one WITH_AARCH64 boolean"
        assert switches[0].defaultValue.text() == 'false': "${name}: WITH_AARCH64 must default to false"
    }
    legacyPlatforms.keySet().each { family -> assertSwitch("percona-xtrabackup-${family}-multijob") }
    legacyPlatforms.each { family, platforms ->
        List<Map> compileRows = combinations([
            DOCKER_OS: platforms, ARCH: ['x86_64'], CMAKE_BUILD_TYPE: ['RelWithDebInfo', 'Debug'],
        ])
        // An aarch64 platform runs both build types, the x86_64 addition only RelWithDebInfo.
        List<Map> addedRows = additions[family].collectMany { os, arch ->
            (arch == 'aarch64' ? ['RelWithDebInfo', 'Debug'] : ['RelWithDebInfo']).collect { buildType ->
                [DOCKER_OS: os, ARCH: arch, CMAKE_BUILD_TYPE: buildType]
            }
        }
        Map<String, List<Map>> rowsBySwitch = [
            'false': compileRows + addedRows.findAll { it.ARCH == 'x86_64' },
            'true' : compileRows + addedRows,
        ]
        def targets = family == '9.x' ? ['innodb9x', 'xtradb9x'] : ['innodb80', 'xtradb80']
        ['compile', 'test'].each { stage ->
            String name = "percona-xtrabackup-${family}-${stage}-param"
            assertSwitch(name)
            def job = new XmlParser(false, false).parse(new File(rendered, "${name}/config.xml"))
            Map axes = job.axes[0].children().collectEntries { axis ->
                [(axis.'name'.text()): axis.values.string.collect { it.text() }]
            }
            Set<String> names = ['DOCKER_OS', 'ARCH', 'CMAKE_BUILD_TYPE'].toSet()
            if (stage == 'test') names.add('XTRABACKUP_TARGET')
            assert axes.keySet() == names: "Unexpected axes in ${name}: ${axes.keySet()}"
            assert axes.ARCH == ['x86_64', 'aarch64']
            assert axes.CMAKE_BUILD_TYPE == ['RelWithDebInfo', 'Debug']
            assert axes.DOCKER_OS.toSet() == (platforms + (family == '9.x' ? ['amazonlinux:2023'] : [])).toSet()
            if (stage == 'test') assert axes.XTRABACKUP_TARGET == targets

            List<Map> candidates = combinations(axes)
            String expression = job.combinationFilter.text()
            rowsBySwitch.each { withAarch64, switchRows ->
                // An aarch64 Debug row has no xtradb test cell.
                List<Map> expectedRows = stage == 'compile' ? switchRows : switchRows.collectMany { row ->
                    targets.findAll { target ->
                        !(row.ARCH == 'aarch64' && row.CMAKE_BUILD_TYPE == 'Debug' && target.startsWith('xtradb'))
                    }.collect { target -> row + [XTRABACKUP_TARGET: target] }
                }
                Set<String> expected = rowKeys(expectedRows)
                Set<String> actual = selected(candidates, expression, withAarch64)
                results.add([job: name, WITH_AARCH64: withAarch64, candidates: candidates.size(),
                             selected: actual.size(), expected: expected.size(),
                             aarch64: actual.count { it.contains('ARCH=aarch64') }])
                if (actual != expected) {
                    failures.add("${name} WITH_AARCH64=${withAarch64}: missing=${expected - actual}, extra=${actual - expected}")
                }
                // These common regressions must not satisfy the exact-set contract.
                assert selected(candidates, 'true', withAarch64) != expected
                assert selected(candidates, "(${expression ?: 'true'}) || ARCH == 'aarch64'", withAarch64) != expected
                assert selected(candidates, "(${expression ?: 'true'}) && CMAKE_BUILD_TYPE == 'RelWithDebInfo'", withAarch64) != expected
            }
        }
    }
    println JsonOutput.prettyPrint(JsonOutput.toJson([status: failures ? 'FAIL' : 'PASS', jobs: results]))
    assert failures.isEmpty(): failures.join('\n')
} finally {
    assert rendered.deleteDir(): "Could not remove this test's temporary render directory: ${rendered}"
}
