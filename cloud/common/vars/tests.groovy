void loadCloudSecret(String operator) {
    def credentialsId
    switch (operator) {
        case 'pg':
        case 'pxc':
            credentialsId = 'cloud-secret-file'
            break
        case 'ps':
            credentialsId = 'cloud-secret-file-ps'
            break
        case 'psmdb':
            credentialsId = 'cloud-secret-file-psmdb'
            break
        default:
            error("Unsupported operator for cloud secret credentials: ${operator}")
    }

    withCredentials([
        file(
            credentialsId: credentialsId,
            variable: 'CLOUD_SECRET_FILE'
        ),
        file(
            credentialsId: 'cloud-minio-secret-file',
            variable: 'CLOUD_MINIO_SECRET_FILE'
        )
    ]) {
        sh '''
            cp "$CLOUD_SECRET_FILE" source/e2e-tests/conf/cloud-secret.yml
            chmod 600 source/e2e-tests/conf/cloud-secret.yml
            cp "$CLOUD_MINIO_SECRET_FILE" source/e2e-tests/conf/cloud-secret-minio-gw.yml
            chmod 600 source/e2e-tests/conf/cloud-secret-minio-gw.yml
        '''
    }
}

String getReleaseVersionsParam(String releaseVersions, String paramName, String keyName = null) {
    keyName = keyName ?: paramName

    def param = sh(
        script: "grep -iE '^\\s*${keyName}=' ${releaseVersions} | cut -d = -f 2 | tr -d '\\\"' | tail -1",
        returnStdout: true
    ).trim()

    if (!param) {
        error("${keyName} not found in params file ${releaseVersions}")
    }

    echo "${paramName}=${param} (from params file)"
    return param
}

String getClusterFullName(String clusterName, String clusterSuffix) {
    return "${clusterName}-${clusterSuffix}"
}

String imageTag(String image) {
    if (!image?.trim()) {
        return ''
    }

    def parts = image.tokenize(':')
    return parts.size() > 1 ? parts[-1] : ''
}

// autoConfig.version in PS e2e tests must be <major>.<minor>.<patch>. Release images
// carry it at the start of the tag (8.4.11-11.1 -> 8.4.11); main images do not.
String getMysqlAutoconfigVersion(String imageMysql) {
    def matcher = imageTag(imageMysql) =~ /^(\d+\.\d+\.\d+)/
    return matcher ? matcher[0][1] : ''
}

String getDbTag(Map testVariables) {
    def dbImage = [
        testVariables.images?.IMAGE_MONGOD,
        testVariables.images?.IMAGE_MYSQL,
        testVariables.images?.IMAGE_PXC,
        testVariables.images?.IMAGE_POSTGRESQL
    ].find { it?.trim() }

    return imageTag(dbImage)
}

String getMongoVersionFromPillar(String pillarVersion, String imageMongod = '') {
    if (pillarVersion?.trim() && !pillarVersion.equalsIgnoreCase('none')) {
        def matcher = pillarVersion =~ /^(\d+)(\d)$/
        if (matcher) {
            return "${matcher[0][1]}.${matcher[0][2]}"
        }
    }

    def imageMatcher = imageTag(imageMongod) =~ /(\d+)\.(\d+)/
    if (imageMatcher) {
        return "${imageMatcher[0][1]}.${imageMatcher[0][2]}"
    }

    if (pillarVersion?.trim() && !pillarVersion.equalsIgnoreCase('none')) {
        error("Unable to detect MongoDB version from PILLAR_VERSION: ${pillarVersion} or IMAGE_MONGOD: ${imageMongod}")
    }

    return ''
}

String getDbVersion(Map testVariables) {
    return [
        testVariables.pillar_version,
        testVariables.db_version,
        testVariables.db_tag
    ].find { it?.toString()?.trim() && !it.toString().equalsIgnoreCase('none') } ?: ''
}

String getMinorPlatformVersion(String platformVersion) {
    def matcher = platformVersion =~ /v?(\d+\.\d+)/
    return matcher ? matcher[0][1] : platformVersion
}

String buildJobDescription(Map testVariables) {
    def cw = "${testVariables.cluster_wide}" == 'YES' ? 'CW' : 'NON-CW'
    def arch = testVariables.platform_arch ?: ''

    return [
        getMinorPlatformVersion("${testVariables.platform_version}"),
        arch,
        getDbVersion(testVariables),
        cw
    ].findAll { it?.trim() }.join(' ')
}

void printTestVariables(Map testVariables) {
    def sensitivePattern = ~/(?i).*(password|secret|token|key|credential).*/
    def sanitized = testVariables.collectEntries { key, value ->
        if (key == 'libraries') {
            return [(key): '<libraries>']
        }

        if (key == 'tests') {
            return [(key): "<${value?.size() ?: 0} tests>"]
        }

        if ("${key}" ==~ sensitivePattern) {
            return [(key): '<redacted>']
        }

        if (value instanceof Map) {
            return [(key): value.collectEntries { nestedKey, nestedValue ->
                [(nestedKey): ("${nestedKey}" ==~ sensitivePattern ? '<redacted>' : nestedValue)]
            }]
        }

        return [(key): value]
    }

    echo '=========================[ Test variables ]========================='
    echo groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(sanitized))
}

String getReleaseParamName(String imageName, String pillarVersion, String operator, String ubiVersion = null) {
    if (operator?.equalsIgnoreCase('pg') && pillarVersion.endsWith('-community')) {
        def pgVersion = pillarVersion.replace('-community', '')
        def logcollectorKey = (ubiVersion == 'UBI10') ? 'IMAGE_LOGCOLLECTOR_UBI10' : 'IMAGE_LOGCOLLECTOR'
        def communityImages = [
            IMAGE_POSTGRESQL: "IMAGE_POSTGRESQL${pgVersion}_${ubiVersion}_COMMUNITY",
            IMAGE_PGBOUNCER : 'IMAGE_PGBOUNCER_COMMUNITY',
            IMAGE_BACKREST  : 'IMAGE_PGBACKREST_COMMUNITY',
            IMAGE_UPGRADE   : "IMAGE_UPGRADE_${ubiVersion}_COMMUNITY",
            IMAGE_LOGCOLLECTOR: logcollectorKey
        ]
        return communityImages[imageName] ?: imageName
    }

    def ubiSuffix = (ubiVersion && ubiVersion != 'UBI9') ? "_${ubiVersion}" : ''
    def pgVersion = pillarVersion.replace('-postgis', '')
    def logcollectorKey = (ubiVersion == 'UBI10') ? 'IMAGE_LOGCOLLECTOR_UBI10' : 'IMAGE_LOGCOLLECTOR'

    def operatorImages = [
        psmdb: [
            IMAGE_MONGOD: "IMAGE_MONGOD${pillarVersion}"
        ],
        ps: [
            IMAGE_MYSQL : "IMAGE_MYSQL${pillarVersion}",
            IMAGE_BACKUP: "IMAGE_BACKUP${pillarVersion}",
            IMAGE_ROUTER: "IMAGE_ROUTER${pillarVersion}"
        ],
        pxc: [
            IMAGE_PXC   : "IMAGE_PXC${pillarVersion}",
            IMAGE_BACKUP: "IMAGE_BACKUP${pillarVersion}"
        ],
        pg: [
            IMAGE_POSTGRESQL: "IMAGE_POSTGRESQL${pgVersion}${ubiSuffix}",
            IMAGE_PGBOUNCER : "IMAGE_PGBOUNCER${pgVersion}",
            IMAGE_BACKREST  : "IMAGE_BACKREST${pgVersion}",
            IMAGE_UPGRADE   : "IMAGE_UPGRADE${ubiSuffix}",
            IMAGE_LOGCOLLECTOR: logcollectorKey
        ]
    ]

    if (operator?.equalsIgnoreCase('pg') &&
        imageName == 'IMAGE_POSTGRESQL' &&
        pillarVersion.endsWith('-postgis')) {
        return "IMAGE_POSTGIS${pgVersion}${ubiSuffix}"
        }

    return operatorImages[operator?.toLowerCase()]?.get(imageName) ?: imageName
}

Boolean isReleaseRun(Map testVariables) {
    return "${testVariables.pillar_version}" != 'none'
}

void validateTestVariables(Map testVariables) {
    def requiredKeys = [
        'libraries',
        'operator',
        'platform',
        'platform_version',
        'job_name',
        'git_branch',
        'cluster_wide',
        'pillar_version',
        'test_executor_type',
        'images'
    ]
    def missingKeys = requiredKeys.findAll { key ->
        def value = testVariables[key]
        value == null ||
            (value instanceof CharSequence && !value.toString().trim()) ||
            (value instanceof Map && value.isEmpty())
    }
    if (missingKeys) {
        error("Missing required test variables: ${missingKeys.join(', ')}")
    }

    def platform = testVariables.platform.toLowerCase()
    def validPlatforms = ['aks', 'doks', 'eks', 'gke', 'minikube', 'openshift', 'rancher']
    if (!(platform in validPlatforms)) {
        error("Unsupported platform: ${testVariables.platform}")
    }
    if (!testVariables.libraries.containsKey(platform)) {
        error("Library not found for platform: ${testVariables.platform}")
    }

    def validOperators = ['pg', 'ps', 'psmdb', 'pxc']
    if (!(testVariables.operator in validOperators)) {
        error("Unsupported operator: ${testVariables.operator}")
    }
    if (!(testVariables.cluster_wide in ['YES', 'NO'])) {
        error("cluster_wide must be YES or NO, got: ${testVariables.cluster_wide}")
    }
    if (testVariables.debug_tests && !(testVariables.debug_tests in ['YES', 'NO'])) {
        error("debug_tests must be YES or NO, got: ${testVariables.debug_tests}")
    }
    if (!(testVariables.test_executor_type in ['kuttl', 'make', 'script'])) {
        error("Unsupported test_executor_type: ${testVariables.test_executor_type}")
    }

    def supportedArchitectures = [
        gke    : ['amd64', 'arm64'],
        rancher: ['amd64', 'arm64']
    ]
    def architecture = testVariables.platform_arch?.toLowerCase()
    if (supportedArchitectures.containsKey(platform) && !architecture) {
        error("platform_arch is required for ${platform}")
    }
    if (architecture) {
        if (!(architecture in (supportedArchitectures[platform] ?: []))) {
            error("Architecture ${testVariables.platform_arch} is not supported for ${platform}")
        }
    }

    if (testVariables.worker_count != null && platform != 'rancher') {
        error('worker_count is supported only for rancher')
    }
    if (isReleaseRun(testVariables) && !testVariables.release_versions?.toString()?.trim()) {
        error('release_versions is required for release runs')
    }

    def knownKeys = [
        'allure',
        'cert_manager_version',
        'cluster_load',
        'cluster_suffix_prefix',
        'cluster_wide',
        'clusters',
        'db_tag',
        'db_version',
        'debug_tests',
        'default_operator_image',
        'extra_envs',
        'git_branch',
        'hugepages',
        'images',
        'jenkins_agent_label',
        'job_name',
        'kubeconfig',
        'kubeconfigPath',
        'libraries',
        'machine_type',
        'numClusters',
        'operator',
        'pillar_version',
        'platform',
        'platform_arch',
        'platform_channel',
        'platform_version',
        'pre_test_sh',
        'project_id',
        'rancher_version',
        'region',
        'release_versions',
        'retries',
        'skip_kubeconfig',
        'slot_start_delay_seconds',
        'source_repo',
        'test_executor_type',
        'test_timeout_minutes',
        'tests_per_cluster',
        'ubi_version',
        'worker_count',
        'zone'
    ]
    def unknownKeys = testVariables.keySet().findAll { !(it in knownKeys) }
    if (unknownKeys) {
        echo "Warning: unknown test variables: ${unknownKeys.sort().join(', ')}"
    }
}

void resolveReleaseRunParams(Map testVariables) {
    echo '=========================[ Getting parameters for release test ]========================='
    testVariables.platform_channel = 'stable'
    echo "Forcing channel=stable, because it's a release run!"

    testVariables.images = resolveImages(testVariables)

    if (testVariables.platform.toLowerCase() == 'rancher') {
        ['rancher_version': 'RANCHER', 'cert_manager_version': 'CERT_MANAGER'].each { field, key ->
            if (!testVariables[field] || testVariables[field] == 'latest') {
                testVariables[field] = getReleaseVersionsParam(testVariables.release_versions, key)
            }
        }
    }
}

// Kubernetes min/max versions are keyed by the distribution in release_versions (RKE2_MIN for Rancher,
// RANCHER itself is the Rancher chart version).
String platformVersionKeyPrefix(String platform) {
    return platform.toLowerCase() == 'rancher' ? 'RKE2' : platform.toUpperCase()
}

void resolvePlatformVersion(Map testVariables) {
    def library = testVariables.libraries[testVariables.platform.toLowerCase()]
    def platformVersion = testVariables.platform_version

    if (platformVersion?.toLowerCase() in ['min', 'max']) {
        platformVersion = getReleaseVersionsParam(
            testVariables.release_versions,
            "${platformVersionKeyPrefix(testVariables.platform)}_${platformVersion.toUpperCase()}"
        )
    } else if (platformVersion == 'latest') {
        platformVersion = library.getLatestPlatformVersion(
            // Each job sets either region (AKS, EKS, DOKS, OpenShift) or zone (GKE, Rancher).
            testVariables.region ?: testVariables.zone,
            testVariables.platform_channel,
            testVariables.libraries
        )

        testVariables.platform_version = platformVersion
        return
    }

    testVariables.platform_version = library.getPlatformVersion(platformVersion, testVariables.libraries)
}

void resolveMachineType(Map testVariables) {
    if (testVariables.platform_arch) {
        testVariables.machine_type = testVariables.libraries[testVariables.platform.toLowerCase()].getMachineType(
            testVariables.platform_arch
        )
    }
}

Map prepareVersions(Map testVariables) {
    validateTestVariables(testVariables)

    testVariables.clusters = testVariables.clusters ?: []
    testVariables.kubeconfigPath = testVariables.kubeconfigPath ?: '/tmp'
    testVariables.numClusters = testVariables.numClusters ?: 1
    testVariables.retries = testVariables.retries ?: 1

    if (isReleaseRun(testVariables)) {
        resolveReleaseRunParams(testVariables)
    } else {
        echo '=========================[ Not a release run. Using job params only! ]========================='
    }

    resolvePlatformVersion(testVariables)
    resolveMachineType(testVariables)

    if (!testVariables.db_tag) {
        testVariables.db_tag = getDbTag(testVariables)
    }

    if (testVariables.operator == 'ps') {
        testVariables.mysql_autoconfig_version = getMysqlAutoconfigVersion(testVariables.images?.IMAGE_MYSQL)
    }

    testVariables.git_short_commit = sh(
        script: 'git -C source rev-parse --short HEAD',
        returnStdout: true
    ).trim()

    def clusterNamePrefix = testVariables.platform.toLowerCase() == 'openshift' ? '' : 'jenkins-'
    testVariables.cluster_name = sh(
        script: "echo ${clusterNamePrefix}${testVariables.job_name}-${testVariables.git_short_commit} | tr '[:upper:]' '[:lower:]'",
        returnStdout: true
    ).trim()

    testVariables.params_hash = buildParamsHash(testVariables)

    return testVariables
}

List csvTestNames(String testSuite) {
    def suiteFileName = "source/e2e-tests/${testSuite}"
    echo "Loading tests from ${suiteFileName}"

    return readCSV(file: suiteFileName).collect { record -> record[0] }.findAll { it?.trim() }
}

String selectTestsPlatform(Map testVariables) {
    def platform = testVariables.platform ?: ''
    if (testVariables.platform_arch?.toLowerCase() == 'arm64' && platform) {
        return "${platform}-arm64"
    }
    return platform
}

String selectTestsOperatorMode(Map opts) {
    if (opts.operatorMode) {
        return opts.operatorMode
    }
    return (opts.clusterWide == 'YES') ? 'cluster-wide' : 'namespaced'
}

List selectedTestNames(String testSuite, Map opts) {
    def platformArg = opts.platform ? "--platform ${opts.platform}" : ''
    def mongoVersion = getMongoVersionFromPillar(
        "${opts.pillarVersion ?: ''}",
        "${opts.imageMongod ?: env.IMAGE_MONGOD ?: ''}"
    )
    def mongoVersionArg = mongoVersion ? "--mongo-version ${mongoVersion}" : ''
    def operatorMode = selectTestsOperatorMode(opts)
    def output = sh(
        script: """
            export PATH="\$HOME/.local/bin:\$PATH"
            cd source
            uv run e2e-tests/select_tests.py list --suite ${testSuite} ${platformArg} ${mongoVersionArg} --operator-mode ${operatorMode} --format lines
        """,
        returnStdout: true
    ).trim()

    return output.split('\n').findAll { it }
}

List loadTestNames(String testList, String testSuite, Map opts = [:]) {
    if (testList?.trim()) {
        def records = testList.split('\n').findAll { it.trim() }
        echo "Custom test suite contains following tests:\n${records.join('\n')}"
        return records
    }

    if (opts.operator == 'pg') {
        return pgTestNames(testSuite, opts)
    }

    if (testSuite?.endsWith('.csv')) {
        return csvTestNames(testSuite)
    }

    return selectedTestNames(testSuite, opts)
}

// PG branches with e2e-tests/select-tests.sh pick tests from e2e-tests/tests.yaml (CLOUD-1015);
// older release branches have only the run-<suite>.csv files. TEST_SUITE may be a suite name
// (release) or a csv name (run-release.csv): both work on both kinds of branch.
// Community images are picked by PILLAR_VERSION (16-community), not by the suite: select-tests.sh
// applies their skips through --image, and an older branch uses run-community.csv for them.
List pgTestNames(String testSuite, Map opts) {
    def suite = (testSuite ?: 'release').replaceFirst(/^run-/, '').replaceFirst(/\.csv$/, '')
    def image = pgImage(opts.pillarVersion)

    if (!fileExists('source/e2e-tests/select-tests.sh')) {
        if (suite == 'release' && image.endsWith('community') && fileExists('source/e2e-tests/run-community.csv')) {
            suite = 'community'
        }
        def csvName = "run-${suite}.csv"
        if (!fileExists("source/e2e-tests/${csvName}")) {
            error("Test suite '${testSuite}' not found: this branch has no e2e-tests/select-tests.sh and no e2e-tests/${csvName}")
        }
        return csvTestNames(csvName)
    }

    // tests.yaml has no community suite: run-community.csv on a newer branch means the release suite.
    def args = ['list', '--suite', suite == 'community' ? 'release' : suite, '--format', 'lines']
    if (opts.platform) {
        args += ['--platform', opts.platform]
    }
    if (opts.arch?.toLowerCase() == 'arm64') {
        args += ['--arch', 'arm64']
    }
    if (opts.ubiVersion) {
        args += ['--ubi', opts.ubiVersion]
    }
    if (image) {
        args += ['--image', image]
    }

    echo "Selecting tests: e2e-tests/select-tests.sh ${args.join(' ')}"
    def output = sh(
        script: """
            set -o pipefail
            if ! yq --version 2>/dev/null | grep -q 'mikefarah.* v4'; then
                echo "e2e-tests/select-tests.sh needs mikefarah yq v4, found: \$(yq --version 2>&1 || echo none)" >&2
                exit 1
            fi
            cd source
            bash e2e-tests/select-tests.sh ${args.collect { "'${it}'" }.join(' ')}
        """,
        returnStdout: true
    ).trim()

    def names = output.split('\n').findAll { it.trim() }
    if (!names) {
        error("e2e-tests/select-tests.sh returned no tests for: ${args.join(' ')}")
    }
    return names
}

// The --image value of select-tests.sh: the release pillar ('16', '16-postgis', '16-community'),
// which also sets the PostgreSQL version. 'none' or empty -> '' (no image skips).
String pgImage(String pillarVersion) {
    def pillar = (pillarVersion ?: '').toLowerCase()
    def major = pillar.tokenize('-')[0] ?: ''
    return major.isInteger() ? pillar : ''
}

List loadTestList(String testList, String testSuite, Map opts = [:]) {
    echo '=========================[ Loading tests ]========================='

    def tests = loadTestNames(testList, testSuite, opts).collect { name ->
        [
            name   : name,
            cluster: 'NA',
            result : 'skipped',
            time   : 0.0,
        ]
    }

    echo "Loaded ${tests.size()} tests:"
    echo tests.collect { " - ${it.name}" }.join('\n')

    return tests
}

void initTestRun(Map testVariables, Map config) {
    def isPg = testVariables.operator == 'pg'
    testVariables.tests = loadTestList(config.testList, config.testSuite, [
        operator      : testVariables.operator,
        // select-tests.sh takes the architecture as its own option; select_tests.py wants gke-arm64.
        platform      : isPg ? testVariables.platform : selectTestsPlatform(testVariables),
        arch          : testVariables.platform_arch,
        ubiVersion    : testVariables.ubi_version,
        clusterWide   : testVariables.cluster_wide,
        pillarVersion : testVariables.pillar_version,
        imageMongod   : testVariables.images?.IMAGE_MONGOD
    ])

    if (testsPerCluster(testVariables) > 1) {
        def placed = loadTestPlacement(testVariables.tests)
        if (placed == null) {
            // Without the tags, tests that change the CRD, cert-manager or other cluster-wide
            // resources would break the tests next to them: run one test at a time.
            echo "WARNING: select_tests.py placement is not available on this operator branch; running 1 test per cluster instead of ${testsPerCluster(testVariables)}"
            testVariables.tests_per_cluster = 1
        } else {
            testVariables.tests = placed
        }
    }

    if (config.ignorePreviousRun == 'NO') {
        updateListWithLastExecutionStatus(testVariables)
    } else {
        echo 'All tests will be re-run, ignoring previous execution results!'
        purgePreviousRunArtifacts(testVariables)
    }
// Cloud secrets are copied into the sources later, in prepareTestSources(), so that they are
// never part of the operator Docker build context.
}

// Reads ownCluster and locks from the operator's tests.yaml (select_tests.py placement) and returns
// the tests with ownCluster ones first, then tests with locks, so they spread over the clusters
// early. Returns null on an operator branch without the command.
List loadTestPlacement(List tests) {
    // One line per tagged test, "<name> <own|shared> <lock,lock|->", or NONE without the command.
    def output = sh(
        script: '''
            export PATH="$HOME/.local/bin:$PATH"
            cd source
            json=$(uv run e2e-tests/select_tests.py placement 2>/dev/null | tail -n 1) || json=''
            case "$json" in
                '{'*) echo "$json" | jq -r 'to_entries[] | [.key, (if .value.ownCluster then "own" else "shared" end), ((.value.locks // []) | if length == 0 then "-" else join(",") end)] | join(" ")' ;;
                *) echo NONE ;;
            esac
        ''',
        returnStdout: true
    ).trim()
    if (output == 'NONE') {
        return null
    }

    def placement = [:]
    for (line in output.split('\n')) {
        def fields = line.trim().split(' ')
        if (fields.size() == 3) {
            placement[fields[0]] = [own: fields[1] == 'own', locks: fields[2] == '-' ? [] : fields[2].split(',').toList()]
        }
    }

    def own = []
    def locked = []
    def free = []
    for (test in tests) {
        def entry = placement[test.name]
        test.ownCluster = entry ? entry.own : false
        test.locks = entry ? entry.locks : []
        if (test.ownCluster) {
            own << test
        } else if (test.locks) {
            locked << test
        } else {
            free << test
        }
    }
    def ordered = []
    for (group in [own, locked, free]) {
        for (test in group) {
            ordered << test
        }
    }

    echo "Placement: ${own.size()} tests run alone on a cluster, ${locked.size()} hold locks, ${free.size()} share freely"
    if (own) {
        echo "Own cluster: ${own.collect { it.name }.join(', ')}"
    }
    for (test in locked) {
        echo "Locks ${test.locks.join(', ')}: ${test.name}"
    }
    return ordered
}

// Copies the cloud secrets into the e2e-tests config and stashes the sources for the cluster agents.
void prepareTestSources(Map testVariables) {
    loadCloudSecret(testVariables.operator)
    testVariables.libraries.tools.stashClonedGitFiles()
}

Boolean hasPendingTests(Map testVariables) {
    return countSkippedTests(testVariables.tests ?: []) > 0
}

String artifactFileName(Map testVariables, String testName) {
    return [
        testVariables.git_branch,
        testVariables.git_short_commit,
        testName,
        testVariables.platform_version,
        getDbVersion(testVariables),
        "CW_${testVariables.cluster_wide}",
        testVariables.params_hash
    ].findAll { it?.toString()?.trim() }.join('-').replaceAll(/[^a-zA-Z0-9._-]/, '-')
}

String buildParamsHash(Map testVariables) {
    def hashValues = [
        testVariables.git_branch,
        testVariables.git_short_commit,
        testVariables.platform_version,
        testVariables.cluster_wide,
        testVariables.platform_arch,
        testVariables.platform_channel,
        getDbVersion(testVariables),
    ].findAll { it != null }

    testVariables.images.values().findAll { it }.each { imageValue ->
        hashValues << imageValue
    }

    return sh(
        script: "echo '${hashValues.join('-')}' | md5sum | cut -d' ' -f1",
        returnStdout: true
    ).trim()
}

void pushArtifactFile(String fileName, String gitShortCommit) {
    gitShortCommit = gitShortCommit ?: env.GIT_SHORT_COMMIT

    echo "Push ${fileName} file to S3!"

    withCredentials([aws(
        credentialsId: 'AMI/OVF',
        accessKeyVariable: 'AWS_ACCESS_KEY_ID',
        secretKeyVariable: 'AWS_SECRET_ACCESS_KEY'
    )]) {
        sh label: "Push the result marker ${fileName} to S3", script: """
            touch ${fileName}

            S3_PATH=s3://percona-jenkins-artifactory/${JOB_NAME}/${gitShortCommit}

            aws s3 ls \$S3_PATH/${fileName} || :
            aws s3 cp --quiet ${fileName} \$S3_PATH/${fileName} || :
        """
    }
}

void purgePreviousRunArtifacts(Map testVariables) {
    echo '=========================[ Removing artifacts of previous execution ]========================='

    withCredentials([aws(
        credentialsId: 'AMI/OVF',
        accessKeyVariable: 'AWS_ACCESS_KEY_ID',
        secretKeyVariable: 'AWS_SECRET_ACCESS_KEY'
    )]) {
        sh """
            aws s3 rm "s3://percona-jenkins-artifactory/${testVariables.job_name}/${testVariables.git_short_commit}/" \
                --recursive \
                --exclude "*" \
                --include "*-${testVariables.params_hash}" || :
        """
    }
}

void updateListWithLastExecutionStatus(Map testVariables) {
    echo '=========================[ Checking previous execution ]========================='

    def listing = ''
    withCredentials([aws(
        credentialsId: 'AMI/OVF',
        accessKeyVariable: 'AWS_ACCESS_KEY_ID',
        secretKeyVariable: 'AWS_SECRET_ACCESS_KEY'
    )]) {
        // One listing for the whole commit prefix instead of one head-object call per test.
        listing = sh(
            script: """
                aws s3 ls "s3://percona-jenkins-artifactory/${testVariables.job_name}/${testVariables.git_short_commit}/" \
                    | awk '{print \$4}' || :
            """,
            returnStdout: true
        ).trim()
    }

    def existingMarkers = listing ? (listing.split('\n').collect { it.trim() }.findAll { it } as Set) : ([] as Set)
    def passedCount = 0

    testVariables.tests.each { test ->
        if (artifactFileName(testVariables, test.name) in existingMarkers) {
            test.result = 'passed'
            passedCount++
        }
    }

    echo "${passedCount} of ${testVariables.tests.size()} tests already passed in a previous run"
}

Map resolveImages(Map testVariables) {
    def resolvedImages = [:]
    def releaseRun = "${testVariables.pillar_version}" != 'none'

    testVariables.images.each { imageName, imageValue ->
        if (!releaseRun) {
            resolvedImages[imageName] = imageValue
            return
        }

        def releaseParamName = getReleaseParamName(
            imageName,
            testVariables.pillar_version,
            testVariables.operator,
            testVariables.ubi_version
        )

        resolvedImages[imageName] = imageValue ?: getReleaseVersionsParam(
            testVariables.release_versions,
            imageName,
            releaseParamName
        )
    }

    return resolvedImages
}

Map buildPgExtraEnvs(Map cfg) {
    def envs = [SKIP_TEST_WARNINGS: cfg.skipTestWarnings]
    if (cfg.extra) {
        envs.putAll(cfg.extra)
    }

    def pillarVersion = "${cfg.pillarVersion ?: ''}"
    if (pillarVersion.endsWith('-community')) {
        if (pillarVersion == '19-community' && "${cfg.ubiVersion}" != 'UBI9') {
            error('PostgreSQL 19 community images support UBI9 only.')
        }
        envs.PG_VER = pillarVersion.replace('-community', '')
        envs.PG_DISTRIBUTION = 'community'
    } else if (pillarVersion == 'none' && !cfg.imagePostgresql && cfg.pgVer) {
        envs.PG_VER = cfg.pgVer
    }

    return envs
}

String getExportedVariablesForTests(Map testVariables, String clusterSuffix) {
    def exports = []

    if (testVariables.kubeconfig) {
        exports << "export KUBECONFIG=${testVariables.kubeconfig}"
    } else if (!testVariables.skip_kubeconfig) {
        exports << "export KUBECONFIG=${testVariables.kubeconfigPath}/${getClusterFullName(testVariables.cluster_name, clusterSuffix)}"
    }

    exports << "[[ '${testVariables.debug_tests}' == 'YES' ]] && export DEBUG_TESTS=1"
    exports << "[[ '${testVariables.cluster_wide}' == 'YES' ]] && export OPERATOR_NS='${testVariables.operator}-operator'"
    exports << """
        [[ '${testVariables.images.IMAGE_OPERATOR}' ]] && \
            export IMAGE='${testVariables.images.IMAGE_OPERATOR}' || \
            export IMAGE='${testVariables.default_operator_image}'
    """.stripIndent().trim()

    testVariables.images.each { imageName, imageValue ->
        exports << "export ${imageName}='${imageValue ?: ''}'"
    }

    // Unset keeps the e2e default from vars.sh.
    if (testVariables.mysql_autoconfig_version) {
        exports << "export MYSQL_AUTOCONFIG_VERSION='${testVariables.mysql_autoconfig_version}'"
    }

    if (testVariables.images.IMAGE_POSTGRESQL) {
        exports << "export PG_VER=\$(echo \$IMAGE_POSTGRESQL | sed -E 's/.*:(.*ppg)?([0-9]+).*/\\2/')"
    }

    if (testVariables.test_executor_type == 'make') {
        exports << 'export PATH="$HOME/.local/bin:$PATH"'
        exports << 'export SKIP_DELETE=0'
        exports << 'export COLUMNS=200'
    }

    if (testVariables.test_executor_type == 'kuttl') {
        exports << 'export PATH="${KREW_ROOT:-$HOME/.krew}/bin:$PATH"'
    }

    testVariables.extra_envs?.each { key, value ->
        exports << "export ${key}='${value ?: ''}'"
    }

    return exports.join('\n')
}

String defineTestCommand(Map testVariables, String testName) {
    switch (testVariables.test_executor_type) {
        case 'kuttl':
            return """
                export PATH="\${KREW_ROOT:-\$HOME/.krew}/bin:\$PATH"
                mkdir -p e2e-tests/{logs,reports}
                set -o pipefail
                kubectl kuttl test --config e2e-tests/kuttl.yaml --test '^${testName}\$' 2>&1 | tee e2e-tests/logs/${testName}.log
            """

        case 'make':
            return """
                mkdir -p e2e-tests/{logs,reports}
                set -o pipefail
                make e2e-test TEST=${testName} 2>&1 | tee e2e-tests/logs/${testName}.log
            """

        case 'script':
            return """
                mkdir -p e2e-tests/{logs,reports}
                set -o pipefail
                e2e-tests/${testName}/run 2>&1 | tee e2e-tests/logs/${testName}.log
            """

        default:
            error("Unsupported test_executor_type: ${testVariables.test_executor_type}")
    }
}

// Below functions are annotated with @NonCPS because they are called from parallel stages and manipulate shared state.
@com.cloudbees.groovy.cps.NonCPS
Integer claimNextSkippedTest(List tests, String clusterSuffix) {
    synchronized (tests) {
        def index = tests.findIndexOf { test ->
            test.result == 'skipped'
        }

        if (index < 0) {
            return null
        }

        tests[index].result = 'failure'
        tests[index].cluster = clusterSuffix

        return index
    }
}

// The next test id for a slot, null when no test is left, or a wait: -1 an ownCluster test or a
// lock, -2 the cluster load, -3 the ramp-up after the previous start.
// - A waiting ownCluster test stops busy clusters from starting others, so it is not starved.
// - The guard (startClusterLoad) applies only next to running tests: an empty cluster always
//   starts one. Without a guard the slots work as before.
@com.cloudbees.groovy.cps.NonCPS
Integer claimNextTestForSlot(List tests, String clusterSuffix, Map guard = null, Boolean loadChecked = false, String busyReason = null) {
    synchronized (tests) {
        def id = pickNextTestForSlot(tests, clusterSuffix, guard, loadChecked, busyReason)
        if (guard != null && id != -2 && id != -3 && guard.waitingSince != null) {
            guard.waitedMillis += System.currentTimeMillis() - guard.waitingSince
            guard.waitingSince = null
            guard.note = id == null ? 'stopped waiting for the load, no test left' :
                (id >= 0 ? 'starting tests again' : 'stopped waiting for the load, a lock or an ownCluster test is next')
        }
        return id
    }
}

// claimNextTestForSlot without the lock and the end of a load wait. The caller holds the tests lock.
@com.cloudbees.groovy.cps.NonCPS
Integer pickNextTestForSlot(List tests, String clusterSuffix, Map guard, Boolean loadChecked, String busyReason) {
    def running = []
    def runningNames = []
    def held = []
    def pending = false
    for (test in tests) {
        if (test.result == 'skipped') {
            pending = true
        } else if (test.running && test.cluster == clusterSuffix) {
            running << test
            runningNames << test.name
            for (lock in (test.locks ?: [])) {
                held << lock
            }
        }
    }
    if (!pending) {
        return null
    }
    for (test in running) {
        if (test.ownCluster) {
            return -1
        }
    }

    for (int i = 0; i < tests.size(); i++) {
        def test = tests[i]
        if (test.result != 'skipped') {
            continue
        }
        if (test.ownCluster) {
            if (running.size() > 0) {
                return -1
            }
        } else if (holdsAny(held, test.locks) || runningNames.contains(test.name)) {
            continue
        }
        if (guard != null) {
            def now = System.currentTimeMillis()
            if (running.size() > 0) {
                if (busyReason) {
                    if (guard.waitingSince == null) {
                        guard.waitingSince = now
                        guard.waits++
                        guard.note = "not starting a test, ${busyReason}".toString()
                    }
                    return -2
                }
                if (!loadChecked || now - guard.lastStart < guard.admitAfterStart * 1000L) {
                    return -3
                }
            }
            guard.lastStart = now
        }
        test.result = 'failure'
        test.cluster = clusterSuffix
        test.running = true
        return i
    }
    return -1
}

// True when a slot must read the cluster load before it claims: tests run on the cluster and the
// last start is guard.admitAfterStart seconds ago. Before that claimNextTestForSlot returns -3.
@com.cloudbees.groovy.cps.NonCPS
Boolean loadCheckDue(List tests, String clusterSuffix, Map guard) {
    synchronized (tests) {
        def since = System.currentTimeMillis() - guard.lastStart
        return since >= guard.admitAfterStart * 1000L && tests.any { it.running && it.cluster == clusterSuffix }
    }
}

// The line claimNextTestForSlot left for the log when the cluster started or stopped waiting.
@com.cloudbees.groovy.cps.NonCPS
String takeStartGuardNote(List tests, Map guard) {
    synchronized (tests) {
        def note = guard.note
        guard.note = null
        return note
    }
}

// True when the state changed between known and unknown (clusterBusyReason). Starts as known, so a
// cluster whose samples work never logs this.
@com.cloudbees.groovy.cps.NonCPS
Boolean startGuardUnknownChanged(List tests, Map guard, Boolean unknown) {
    synchronized (tests) {
        def changed = guard.unknown != unknown
        guard.unknown = unknown
        return changed
    }
}

// Seconds until the next start next to running tests is allowed on the cluster, at least 0.
@com.cloudbees.groovy.cps.NonCPS
Integer rampUpLeftSeconds(List tests, Map guard) {
    synchronized (tests) {
        def left = guard.admitAfterStart * 1000L - (System.currentTimeMillis() - guard.lastStart)
        return left > 0 ? ((left / 1000L) as Integer) + 1 : 0
    }
}

// Closes a wait still open when the tests ran out and returns the cluster's load waits.
@com.cloudbees.groovy.cps.NonCPS
Map finishStartGuard(List tests, Map guard) {
    synchronized (tests) {
        if (guard.waitingSince != null) {
            guard.waitedMillis += System.currentTimeMillis() - guard.waitingSince
            guard.waitingSince = null
        }
        return [count: guard.waits, seconds: (guard.waitedMillis / 1000L) as Integer]
    }
}

@com.cloudbees.groovy.cps.NonCPS
Boolean holdsAny(List held, List locks) {
    for (lock in (locks ?: [])) {
        if (held.contains(lock)) {
            return true
        }
    }
    return false
}

// A test that failed next to other tests (runTest with retryAlone) goes back to the queue as an
// ownCluster test, so its retry runs alone. Done here, under the lock and after `running` is
// cleared, so no slot can claim the retry while this slot still counts it as running.
@com.cloudbees.groovy.cps.NonCPS
void markTestFinished(List tests, Integer testId) {
    synchronized (tests) {
        def test = tests[testId]
        test.running = false
        if (test.requeueAlone) {
            test.requeueAlone = false
            test.retriedAlone = true
            test.ownCluster = true
            test.result = 'skipped'
        }
    }
}

@com.cloudbees.groovy.cps.NonCPS
void markTestForRetryAlone(List tests, Integer testId, Integer attemptsDone) {
    synchronized (tests) {
        tests[testId].requeueAlone = true
        tests[testId].attemptsDone = attemptsDone
    }
}

// The clusters the pending tests can use at the same time: one per ownCluster test, and the others
// perCluster to a cluster.
@com.cloudbees.groovy.cps.NonCPS
Integer clustersNeeded(List tests, Integer perCluster) {
    synchronized (tests) {
        def pending = tests.findAll { test -> test.result == 'skipped' }
        def own = pending.count { test -> test.ownCluster } as Integer
        def shared = pending.size() - own
        return own + (int) Math.ceil(shared / (double) perCluster)
    }
}

@com.cloudbees.groovy.cps.NonCPS
Integer countSkippedTests(List tests) {
    synchronized (tests) {
        return tests.count { test -> test.result == 'skipped' } as Integer
    }
}

@com.cloudbees.groovy.cps.NonCPS
void updateTestResult(List tests, Integer testId, String result) {
    synchronized (tests) {
        tests[testId].result = result
    }
}

@com.cloudbees.groovy.cps.NonCPS
void updateTestTime(List tests, Integer testId, Object time) {
    synchronized (tests) {
        tests[testId].time = time
    }
}

@com.cloudbees.groovy.cps.NonCPS
Double elapsedSeconds(Object elapsedMillis) {
    return String.format('%.1f', ((elapsedMillis ?: 0) as Double) / 1000) as Double
}

@com.cloudbees.groovy.cps.NonCPS
void addCluster(List clusters, String clusterSuffix) {
    synchronized (clusters) {
        if (!clusters.contains(clusterSuffix)) {
            clusters.add(clusterSuffix)
        }
    }
}

@com.cloudbees.groovy.cps.NonCPS
void removeCluster(List clusters, String clusterSuffix) {
    synchronized (clusters) {
        clusters.remove(clusterSuffix)
    }
}

void runTest(Map testConfig) {
    def testVariables = testConfig.testVariables
    def testId = testConfig.testId
    def testName = testVariables.tests[testId].name
    def clusterSuffix = testConfig.clusterSuffix
    def retries = (testConfig.retries ?: 1) as Integer
    def maxAttempts = retries + 1
    def testTimeoutMinutes = (testVariables.test_timeout_minutes ?: 60) as Integer
    def timeStart = System.currentTimeMillis()
    def finalResult = 'failure'
    // A retry that runs alone after a failure next to other tests continues the attempt count.
    def firstAttempt = ((testVariables.tests[testId].attemptsDone ?: 0) as Integer) + 1
    def timeBefore = (firstAttempt > 1) ? ((testVariables.tests[testId].time ?: 0) as Double) : 0
    def retriedAlone = testVariables.tests[testId].retriedAlone
    def requeued = false

    updateTestResult(testVariables.tests, testId, 'failure')
    if (testVariables.allure && firstAttempt > 1) {
        // The retry may run on another agent: keep the results of the earlier attempts.
        try {
            unstash "allure-${testName}"
        } catch (ignored) {
        }
    }

    try {
        if (testVariables.allure) {
            // Marks the results of this call: every attempt here runs on this cluster and slot.
            sh label: "${testName}: mark the start of its Allure results", script: "mkdir -p source/e2e-tests/allure-results && touch source/e2e-tests/allure-results/.${testName}.attempt"
        }
        for (int attempt = firstAttempt; attempt <= maxAttempts; attempt++) {
            echo "The ${testName} test was started on cluster ${getClusterFullName(testVariables.cluster_name, clusterSuffix)} (attempt ${attempt}/${maxAttempts}, timeout ${testTimeoutMinutes} min)!"

            def exitCode = 1
            def timedOut = false
            def attemptStart = System.currentTimeMillis()
            try {
                def exports = getExportedVariablesForTests(testVariables, clusterSuffix)
                def command = defineTestCommand(testVariables, testName)
                // One Allure results folder per test: slots on a cluster share one checkout.
                def allureExports = testVariables.allure ? "export ALLURE_RESULTS_DIR=e2e-tests/allure-results/${testName}" : ''

                timeout(time: testTimeoutMinutes, unit: 'MINUTES') {
                    exitCode = sh(
                        label: "${testName} on ${getClusterFullName(testVariables.cluster_name, clusterSuffix)} (attempt ${attempt}/${maxAttempts})",
                        script: """
                            cd source
                            ${exports}
                            ${testConfig.slotExports ?: ''}
                            ${allureExports}
                            ${testVariables.pre_test_sh ?: ''}
                            ${command}
                        """,
                        returnStatus: true
                    )
                }
            } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
                // Only the per-test timeout above can fire after testTimeoutMinutes. Anything earlier
                // is a user abort or an outer timeout, and must stop the runner instead of being
                // counted as a test failure.
                if (System.currentTimeMillis() - attemptStart < testTimeoutMinutes * 60000L) {
                    throw exc
                }
                timedOut = true
                echo "The ${testName} test timed out after ${testTimeoutMinutes} minutes"
            } catch (exc) {
                echo "Error occurred while running test ${testName}: ${exc}"
            }

            if (exitCode == 0) {
                pushArtifactFile(
                    artifactFileName(testVariables, testName),
                    testVariables.git_short_commit
                )
                updateTestResult(testVariables.tests, testId, 'passed')
                if (retriedAlone) {
                    echo "The ${testName} test passed alone after failing next to other tests. If this repeats, check the cluster load and the timeline; tag it ownCluster or with a lock in tests.yaml only for cluster-wide state."
                }
                return
            }

            if (!timedOut) {
                echo "The ${testName} test failed with exit code ${exitCode} on attempt ${attempt}/${maxAttempts}"
            }
            try {
                if (testConfig.sharedClusterKubeconfig) {
                    // Other tests run on this cluster: delete only this test's namespaces.
                    testVariables.libraries.tools.kubectlDeleteTestNamespaces(testConfig.sharedClusterKubeconfig, testName)
                } else {
                    testVariables.libraries.tools.kubectlCleanupFailedNamespaces(testVariables, testName, clusterSuffix)
                }
            } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
                throw exc
            } catch (cleanupErr) {
                echo "Warning: failed to cleanup namespaces for ${testName}: ${cleanupErr}"
            }

            if (timedOut) {
                // A hung test usually hangs again; retrying would hold the cluster for another full timeout.
                finalResult = 'error'
                break
            }

            if (attempt < maxAttempts && testConfig.retryAlone) {
                echo "The ${testName} test failed next to other tests: its retry will run alone on a cluster"
                markTestForRetryAlone(testVariables.tests, testId, attempt)
                requeued = true
                return
            }

            if (attempt < maxAttempts) {
                catchError(
                    buildResult: 'SUCCESS',
                    stageResult: 'SUCCESS',
                    message: "Retrying ${testName} on the same cluster"
                ) {
                    error("Retrying ${testName} on the same cluster")
                }
            }
        }

        updateTestResult(testVariables.tests, testId, finalResult)

        def failureMessage = finalResult == 'error' ?
            "Test ${testName} timed out after ${testTimeoutMinutes} minutes" :
            "Test ${testName} failed after ${maxAttempts} attempts"
        catchError(
            buildResult: 'FAILURE',
            stageResult: 'FAILURE',
            message: failureMessage
        ) {
            error(failureMessage)
        }
    } finally {
        updateTestTime(testVariables.tests, testId, timeBefore + elapsedSeconds(System.currentTimeMillis() - timeStart))
        try {
            pushLogFile(testName, [
                sourceDir     : 'source',
                gitShortCommit: testVariables.git_short_commit
            ])
        } catch (logErr) {
            echo "Warning: failed to push log for ${testName}: ${logErr}"
        }
        stash name: "report-${testName}", includes: "source/e2e-tests/reports/${testName}.*", allowEmpty: true
        if (testVariables.allure) {
            // As in the operator PR checks: the Allure timeline shows one row per cluster and one lane
            // per slot, instead of the agent's hostname and the pytest process. Done here so that an
            // attempt killed by the job timeout or an abort is labeled too.
            try {
                testVariables.libraries.tools.labelAllureResults(
                    "source/e2e-tests/allure-results/${testName}",
                    "source/e2e-tests/allure-results/.${testName}.attempt",
                    getClusterFullName(testVariables.cluster_name, clusterSuffix),
                    testConfig.slotName ?: "${clusterSuffix}-slot1",
                    // The slot waited for the cluster load before this call's first attempt.
                    testConfig.loadWaitSeconds ? formatDuration(testConfig.loadWaitSeconds) : ''
                )
            } catch (labelErr) {
                echo "Warning: failed to label the Allure results of ${testName}: ${labelErr}"
            }
            stash name: "allure-${testName}", includes: "source/e2e-tests/allure-results/${testName}/**", allowEmpty: true
        }
        if (!requeued) {
            echo "The ${testName} test was finished!"
        }
    }
}

// tests_per_cluster as a number of at least 1. The jobs pass the TESTS_PER_CLUSTER choice parameter
// as it comes, a String.
Integer testsPerCluster(Map testVariables) {
    def value = (testVariables.tests_per_cluster ?: 1) as Integer
    return value < 1 ? 1 : value
}

// Cluster load sampling settings from testVariables.cluster_load, or [:] when it is off. On by
// default, as in the operator PR checks; cluster_load: [enabled: false] turns it off. Defaults:
// [enabled: true, interval_seconds: 30, cpu_percent: 90, memory_percent: 70, high_after_seconds: 120,
//  admit_cpu_percent: 60, admit_memory_percent: 60, admit_after_start_seconds: 120]
// A cluster counts as highly loaded when its busiest node stays at the CPU or memory percent for
// high_after_seconds without a break. The load goes into the Allure report and one log line.
// With several tests per cluster the samples also drive the start guard (claimNextTestForSlot):
// next to running tests, a slot does not start a test while the busiest node is at
// admit_cpu_percent CPU or admit_memory_percent memory, a pod is Unschedulable for lack of room, or
// a node is lost, in the last two samples, nor within admit_after_start_seconds of the previous
// start on the cluster.
Map clusterLoadSettings(Map testVariables) {
    def cfg = testVariables.cluster_load
    if (cfg == false || (cfg instanceof Map && cfg.enabled == false)) {
        return [:]
    }
    if (!(cfg instanceof Map)) {
        cfg = [:]
    }
    return [
        interval       : (cfg.interval_seconds ?: 30) as Integer,
        cpu            : (cfg.cpu_percent ?: 90) as Integer,
        memory         : (cfg.memory_percent ?: 70) as Integer,
        highAfter      : (cfg.high_after_seconds ?: 120) as Integer,
        admitCpu       : (cfg.admit_cpu_percent ?: 60) as Integer,
        admitMemory    : (cfg.admit_memory_percent ?: 60) as Integer,
        admitAfterStart: (cfg.admit_after_start_seconds ?: 120) as Integer
    ]
}

String formatDuration(def seconds) {
    def total = (seconds ?: 0) as Integer
    def rest = total % 60
    def minutes = ((total - rest) / 60) as Integer
    return minutes > 0 ? (rest > 0 ? "${minutes}m${rest}s" : "${minutes}m") : "${rest}s"
}

@com.cloudbees.groovy.cps.NonCPS
void recordClusterLoad(Map testVariables, String clusterSuffix, String line) {
    synchronized (testVariables) {
        if (testVariables.cluster_load_summary == null) {
            testVariables.cluster_load_summary = [:]
        }
        testVariables.cluster_load_summary[clusterSuffix] = line
    }
}

// Runs up to tests_per_cluster tests at the same time on one cluster. Each slot takes the next test
// from the shared queue, so a slot that finishes a short test starts the next one at once. Tests
// tagged ownCluster or with locks in tests.yaml are kept apart, see claimNextTestForSlot. With
// load sampling on (load from startClusterLoad), the start guard holds new tests while the
// cluster is busy.
void runTestSlots(String clusterSuffix, Map testVariables, String clusterKubeconfig, Map load = [:]) {
    def slots = testsPerCluster(testVariables)
    def startDelay = (testVariables.slot_start_delay_seconds ?: 0) as Integer
    def branches = [:]
    def clusterName = getClusterFullName(testVariables.cluster_name, clusterSuffix)
    def guard = load?.guard
    // A slot that waits sleeps in one labeled step (waitForSlotChange). It wakes up when the guard
    // state says free or when a test on the cluster finished: every slot touches this file then.
    def stateFile = guard ? "${env.WORKSPACE}/${load.samples}.busy" : ''
    def staleSeconds = guard ? 3 * (load.settings.interval as Integer) + 40 : 0
    def finishedMarker = "${env.WORKSPACE}/slots-${clusterSuffix}.finished"

    echo "Running up to ${slots} tests at a time on ${clusterName}"

    for (int i = 1; i <= slots; i++) {
        def slotIndex = i
        def slotDir = "${clusterKubeconfig}-slot${slotIndex}"
        def slotName = "${clusterSuffix}-slot${slotIndex}"

        branches["${clusterSuffix}-slot${slotIndex}"] = {
            if (startDelay > 0 && slotIndex > 1) {
                sleep(time: startDelay * (slotIndex - 1), unit: 'SECONDS')
            }

            def loadWait = 0
            def lastState = null
            while (true) {
                def checked = guard ? loadCheckDue(testVariables.tests, clusterSuffix, guard) : false
                def busy = checked ? clusterBusyReason(testVariables, load, clusterName, lastState) : null
                lastState = null
                def testId = claimNextTestForSlot(testVariables.tests, clusterSuffix, guard, checked, busy)
                def note = guard ? takeStartGuardNote(testVariables.tests, guard) : null
                if (note) {
                    echo "${clusterName}: ${note}"
                }
                if (testId == null) {
                    break
                }
                if (testId < 0) {
                    // Tests are left, but an ownCluster test or a lock (-1), the cluster load (-2) or a
                    // test that just started (-3) keeps this slot waiting. loadWait counts this slot's
                    // own waits, so the tests' waits do not add up to the cluster's wait total.
                    if (testId == -3) {
                        def left = rampUpLeftSeconds(testVariables.tests, guard)
                        waitForSlotChange("${slotName}: waiting ${left}s after the previous start on ${clusterName}", left)
                        continue
                    }
                    if (testId == -2) {
                        def waitStart = System.currentTimeMillis()
                        lastState = waitForSlotChange("${slotName}: waiting for the cluster load (${busy})", 300,
                            stateFile, staleSeconds, finishedMarker)
                        loadWait += ((System.currentTimeMillis() - waitStart) / 1000L) as Integer
                        continue
                    }
                    // A lock can be held by a test on another cluster, which does not touch this
                    // cluster's marker: check again after a minute at most.
                    waitForSlotChange("${slotName}: waiting for an ownCluster test or a lock", 60, '', 0, finishedMarker)
                    continue
                }
                def waited = loadWait
                loadWait = 0
                try {
                    runSlotTest(testVariables, testId, clusterSuffix, clusterKubeconfig, slotDir, slotName, waited)
                } finally {
                    markTestFinished(testVariables.tests, testId)
                }
                sh(label: "${slotName}: ${testVariables.tests[testId].name} finished", script: "touch '${finishedMarker}'")
            }
        }
    }

    parallel branches
}

// Waits up to maxSeconds in one labeled step, so a waiting slot is one row in the step list
// instead of a Sleep and a Read file row every 30s. Ends early when stateFile holds a recent "free"
// or "unknown" state (newer than staleSeconds), or when finishedMarker changes. Returns the last
// state line for clusterBusyReason, or null.
String waitForSlotChange(String label, Integer maxSeconds, String stateFile = '', Integer staleSeconds = 0, String finishedMarker = '') {
    def output = ''
    withEnv(["WAIT_MAX=${maxSeconds > 0 ? maxSeconds : 1}", "WAIT_STATE=${stateFile}", "WAIT_STALE_SECONDS=${staleSeconds}", "WAIT_MARKER=${finishedMarker}"]) {
        output = sh(label: label, returnStdout: true, script: '''
            set +x
            ref=$(mktemp)
            end=$(($(date +%s) + WAIT_MAX))
            while :; do
                now=$(date +%s)
                if [ -n "$WAIT_STATE" ] && [ -f "$WAIT_STATE" ]; then
                    read -r epoch state < "$WAIT_STATE" || true
                    case "$epoch" in '' | *[!0-9]*) epoch=0 ;; esac
                    if [ "$epoch" -ge $((now - WAIT_STALE_SECONDS)) ] && { [ "$state" = free ] || [ "$state" = unknown ]; }; then
                        break
                    fi
                fi
                if [ -n "$WAIT_MARKER" ] && [ -n "$(find "$WAIT_MARKER" -newer "$ref" 2>/dev/null)" ]; then
                    break
                fi
                left=$((end - now))
                if [ "$left" -le 0 ]; then
                    break
                fi
                if [ "$left" -gt 10 ]; then
                    left=10
                fi
                sleep "$left"
            done
            rm -f "$ref"
            if [ -n "$WAIT_STATE" ]; then
                cat "$WAIT_STATE" 2>/dev/null || true
            fi
        ''').trim()
    }
    return output ?: null
}

// One test in a slot: its own kubeconfig and helm home, then only its own namespaces are deleted.
// loadWaitSeconds: how long the slot waited for the cluster load before it started the test.
void runSlotTest(Map testVariables, Integer testId, String clusterSuffix, String clusterKubeconfig, String slotDir, String slotName, Integer loadWaitSeconds = 0) {
    def testName = testVariables.tests[testId].name

    // A fresh kubeconfig per test: the harness writes the test namespace into its context.
    // A helm home per slot: deploy_s3_storage runs `helm repo remove/add`, which races in a shared one.
    sh label: "${slotName}: kubeconfig and helm home for ${testName}", script: """
        rm -rf '${slotDir}'
        mkdir -p '${slotDir}'
        cp '${clusterKubeconfig}' '${slotDir}/kubeconfig'
    """

    // CLEAN_NAMESPACE=1 would delete every namespace, including those of the running tests.
    def ownCluster = testVariables.tests[testId].ownCluster
    def clusterWide = testVariables.cluster_wide == 'YES'
    def operatorExports = (clusterWide && !ownCluster) ? """
            export OPERATOR_NS="${testName}-\$(head -c 3 /dev/urandom | od -An -tx1 | tr -d ' \\n')-op"
            export SHARED_CLUSTER=1
    """ : ''
    runTest(
        testId: testId,
        clusterSuffix: clusterSuffix,
        testVariables: testVariables,
        retries: testVariables.retries ?: 1,
        retryAlone: !ownCluster && testsPerCluster(testVariables) > 1,
        sharedClusterKubeconfig: clusterKubeconfig,
        slotName: slotName,
        loadWaitSeconds: loadWaitSeconds,
        slotExports: """
            export KUBECONFIG='${slotDir}/kubeconfig'
            export HELM_CONFIG_HOME='${slotDir}/helm'
            export HELM_CACHE_HOME='${slotDir}/helm-cache'
            export DELETE_CRD_ON_START=0
            export CLEAN_NAMESPACE=0
            export SKIP_DELETE=1
            ${operatorExports}
        """.stripIndent().trim()
    )

    try {
        testVariables.libraries.tools.kubectlDeleteTestNamespaces(clusterKubeconfig, testName)
        if (ownCluster) {
            if (!testVariables.platform_cert_manager) {
                testVariables.libraries.tools.kubectlDeleteCertManager(clusterKubeconfig)
            }
            if (clusterWide) {
                testVariables.libraries.tools.kubectlDeleteClusterWideOperator(clusterKubeconfig, "${testVariables.operator}-operator")
            }
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
        throw exc
    } catch (cleanupErr) {
        echo "Warning: failed to delete namespaces of ${testName}: ${cleanupErr}"
    }
}

// Starts load sampling on a new cluster. Returns the state that finishClusterLoad needs, or [:].
Map startClusterLoad(Map testVariables, String clusterSuffix, String kubeconfig) {
    def settings = clusterLoadSettings(testVariables)
    if (!settings) {
        return [:]
    }
    // Not *.txt: the pilot archives *.txt, and the samples belong in the Allure report only.
    // guard: the start guard state of the cluster, changed under the tests lock.
    def load = [
        tools   : testVariables.libraries.tools,
        limits  : [cpu: settings.cpu, memory: settings.memory, interval: settings.interval],
        settings: settings,
        samples : "cluster-load-${clusterSuffix}.samples",
        guard   : [admitAfterStart: settings.admitAfterStart, lastStart: 0L, waitingSince: null,
                   waits: 0, waitedMillis: 0L, note: null, unknown: false]
    ]
    try {
        load.tools.startNodeMetricsSampler(kubeconfig, "${env.WORKSPACE}/${load.samples}", settings.interval,
            settings.admitCpu, settings.admitMemory)
        return load
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
        throw exc
    } catch (loadErr) {
        echo "Warning: cluster load sampling did not start: ${loadErr}"
    }
    return [:]
}

// Why a slot must not start a test next to the running ones, or null when the cluster has room.
// Without node samples (no metrics-server) the guard checks only Unschedulable pods. Without a
// recent state from the sampler (it stopped or never wrote one) the cluster is busy.
// known: the state line a wait step already read, or null to read it now.
String clusterBusyReason(Map testVariables, Map load, String clusterName, String known = null) {
    def state = load.tools.clusterBusyState("${env.WORKSPACE}/${load.samples}", load.settings.interval, known)
    if (state == null) {
        return 'no recent state from the load sampler'
    }
    def unknown = state == 'unknown'
    // An Unschedulable reason says nothing about the node samples: keep the last known/unknown.
    if (!state.startsWith('unschedulable') && startGuardUnknownChanged(testVariables.tests, load.guard, unknown)) {
        echo unknown ?
            "${clusterName}: no node load samples (no metrics-server?), starting tests without the node load check" :
            "${clusterName}: node load samples are back"
    }
    return (unknown || state == 'free') ? null : state
}

// Stops sampling, prints one line with the cluster's load and stashes the samples, which
// publishAllureReport adds to each test case. Never fails the build.
void finishClusterLoad(Map testVariables, String clusterSuffix, Map load) {
    if (!load) {
        return
    }
    def clusterName = getClusterFullName(testVariables.cluster_name, clusterSuffix)
    try {
        load.tools.stopNodeMetricsSampler("${env.WORKSPACE}/${load.samples}")
        def s = load.tools.clusterLoadSummary("${env.WORKSPACE}/${load.samples}", load.limits)
        def waits = finishStartGuard(testVariables.tests, load.guard)
        def waitsText = "start waits: ${waits.count}" + (waits.count > 0 ? ", ${formatDuration(waits.seconds)} total" : '')
        if (s.samples == '0') {
            echo "Cluster load on ${clusterName}: no samples (is metrics-server running?), ${waitsText}"
            return
        }

        def settings = load.settings
        def high = (s.cpu_longest as Integer) >= settings.highAfter || (s.mem_longest as Integer) >= settings.highAfter
        def line = "${high ? 'HIGH ' : ''}busiest node CPU peak ${s.cpu_peak}% " +
            "(${formatDuration(s.cpu_over)} at ${settings.cpu}%+), memory peak ${s.mem_peak}% " +
            "(${formatDuration(s.mem_over)} at ${settings.memory}%+), cluster average CPU peak ${s.cluster_cpu_peak}%, ${waitsText}"
        echo "Cluster load on ${clusterName}: ${line}"
        recordClusterLoad(testVariables, clusterSuffix, line)
        stash name: "cluster-load-${clusterSuffix}", includes: "${load.samples}*", allowEmpty: true
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
        throw exc
    } catch (loadErr) {
        echo "Warning: cluster load report failed: ${loadErr}"
    }
}

void clusterRunner(String clusterSuffix, Map testVariables) {
    def createdClusters = []
    def clusterCreated = false
    def clusterCfg = [
        clusterName     : testVariables.cluster_name,
        clusterSuffix   : clusterSuffix,
        product         : "${testVariables.operator}-operator",
        platformVersion : testVariables.platform_version,
        platformChannel : testVariables.platform_channel,
        machineType     : testVariables.machine_type,
        region          : testVariables.region ?: '',
        zone            : testVariables.zone ?: '',
        hugepages       : testVariables.hugepages ?: false,
        kubeconfig      : "${testVariables.kubeconfigPath}/${getClusterFullName(testVariables.cluster_name, clusterSuffix)}",
        platformArch    : testVariables.platform_arch ?: ''
    ]

    def platform = testVariables.platform.toLowerCase()

    if (platform == 'rancher') {
        clusterCfg.rancherVersion = testVariables.rancher_version
        clusterCfg.certManagerVersion = testVariables.cert_manager_version
        clusterCfg.deleteAfterHours = 6
        clusterCfg.workerCount = testVariables.worker_count ?: 4
    }

    // Retries, and cleanup of a failed attempt, are done inside each provider's createCluster.
    def createCluster = { testVariables.libraries[platform].createCluster(clusterCfg, testVariables.libraries) }
    def clusterCleanup = {
        if (testVariables.skip_kubeconfig) {
            return
        }
        testVariables.libraries.tools.kubectlCleanupCluster(clusterCfg.kubeconfig)
    }
    def shutdownCluster = { testVariables.libraries[platform].shutdownCluster(clusterCfg, testVariables.libraries) }
    def load = [:]

    try {
        // The cluster is created before a test is claimed, so a failed creation leaves every test in
        // the queue for the other runners instead of recording one of them as failed.
        while (countSkippedTests(testVariables.tests) > 0) {
            if (!clusterCreated) {
                clusterCreated = true
                createdClusters.add(clusterSuffix)
                addCluster(testVariables.clusters, clusterSuffix)

                echo "=========================[ Cleanup existing cluster ${getClusterFullName(testVariables.cluster_name, clusterSuffix)} ]========================="
                try {
                    shutdownCluster.call()
                } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
                    throw e
                } catch (Exception e) {
                    echo "Cluster shutdown failed, maybe cluster does not exist or is already deleted: ${e.getMessage()}"
                }

                echo "=========================[ Creating cluster ${getClusterFullName(testVariables.cluster_name, clusterSuffix)} ]========================="
                createCluster.call()
                if (testVariables.skip_kubeconfig) {
                    sh(returnStatus: true, script: "kubectl config view --raw > '${clusterCfg.kubeconfig}'")
                }
                // cert-manager installed with the cluster (Rancher) belongs to the platform.
                testVariables.platform_cert_manager = testVariables.libraries.tools.kubectlHasCertManager(clusterCfg.kubeconfig)
                load = startClusterLoad(testVariables, clusterSuffix, clusterCfg.kubeconfig)
            }

            if (testsPerCluster(testVariables) > 1) {
                runTestSlots(clusterSuffix, testVariables, clusterCfg.kubeconfig, load)
                break
            }

            def testId = claimNextSkippedTest(testVariables.tests, clusterSuffix)
            if (testId == null) {
                break
            }

            runTest(
                testId: testId,
                clusterSuffix: clusterSuffix,
                testVariables: testVariables,
                retries: testVariables.retries ?: 1
            )
        }
    } finally {
        finishClusterLoad(testVariables, clusterSuffix, load)
        // Each cluster contains only suffix
        createdClusters.each { cluster ->
            try {
                clusterCleanup.call()
                shutdownCluster.call()
                removeCluster(testVariables.clusters, cluster)
            } catch (Exception e) {
                echo "Warning: Error cleaning up cluster ${cluster}: ${e.getMessage()}"
            }
        }
    }
}

void clusterRunnerWithProviderCredentials(String clusterSuffix, Map testVariables) {
    def platform = testVariables.platform.toLowerCase()

    if (platform == 'eks') {
        withCredentials([
            aws(
                credentialsId: 'eks-cicd',
                accessKeyVariable: 'AWS_ACCESS_KEY_ID',
                secretKeyVariable: 'AWS_SECRET_ACCESS_KEY'
            ),
            file(credentialsId: 'eks-conf-file', variable: 'EKS_CONF_FILE')
        ]) {
            clusterRunner(clusterSuffix, testVariables)
        }
        return
    }

    if (platform == 'doks') {
        testVariables.libraries.credentials.withDOKSCredentials {
            clusterRunner(clusterSuffix, testVariables)
        }
        return
    }

    clusterRunner(clusterSuffix, testVariables)
}

Map buildParallelClusterStages(Map testVariables) {
    def parallelStages = [:]
    def pendingTests = countSkippedTests(testVariables.tests ?: [])
    def perCluster = testsPerCluster(testVariables)

    // Never start more agents and clusters than the pending tests can use at the same time.
    def maxClusters = testVariables.numClusters as Integer
    def needed = clustersNeeded(testVariables.tests ?: [], perCluster)
    def clusterCount = needed < maxClusters ? needed : maxClusters
    echo "Starting ${clusterCount} of ${maxClusters} clusters for ${pendingTests} pending tests (${perCluster} per cluster)"

    if (clusterCount > 0) {
        prepareTestSources(testVariables)
    }

    // Always declare every cluster branch so the stage view keeps the same columns between builds;
    // branches that are not needed are shown as skipped instead of disappearing.
    for (int i = 1; i <= maxClusters; i++) {
        def clusterSuffix = "${testVariables.cluster_suffix_prefix ?: 'cluster'}${i}"

        if (i > clusterCount) {
            parallelStages[clusterSuffix] = {
                stage(clusterSuffix) {
                    echo "SKIP: ${clusterSuffix} is not needed, ${clusterCount} clusters run the ${pendingTests} pending tests."
                    org.jenkinsci.plugins.pipeline.modeldefinition.Utils.markStageSkippedForConditional(clusterSuffix)
                }
            }
            continue
        }

        parallelStages[clusterSuffix] = {
            stage(clusterSuffix) {
                if (testVariables.jenkins_agent_label) {
                    node(testVariables.jenkins_agent_label) {
                        testVariables.libraries.tools.unstashClonedGitFiles()
                        testVariables.libraries.dependencies.prepareNode(
                            testVariables.libraries,
                            testVariables.test_executor_type,
                            testVariables.operator,
                            testVariables.platform,
                            testVariables.platform_version
                        )
                        clusterRunnerWithProviderCredentials(clusterSuffix, testVariables)
                    }
                } else {
                    clusterRunnerWithProviderCredentials(clusterSuffix, testVariables)
                }
            }
        }
    }

    return parallelStages
}

String formatTime(def time) {
    if (!time || time == 'N/A') {
        return 'N/A'
    }

    try {
        def totalSeconds = time as Double
        def hours = (totalSeconds / 3600) as Integer
        def minutes = ((totalSeconds % 3600) / 60) as Integer
        def seconds = (totalSeconds % 60) as Integer

        return String.format('%02d:%02d:%02d', hours, minutes, seconds)
    } catch (Exception e) {
        println("Error converting time: ${e.message}")
        return time.toString()
    }
}

void pushLogFile(String testName, Map config = [:]) {
    def sourceDir = config.sourceDir ?: 'source'
    def gitShortCommit = config.gitShortCommit ?: env.GIT_SHORT_COMMIT
    def logFilePath = "${sourceDir}/e2e-tests/logs/${testName}.log"
    def logFileName = "${testName}.log"

    echo "Push logfile ${logFileName} to S3!"
    withCredentials([aws(credentialsId: 'AMI/OVF', accessKeyVariable: 'AWS_ACCESS_KEY_ID', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY')]) {
        sh label: "Push ${logFileName} to S3", script: """
            S3_PATH=s3://percona-jenkins-artifactory-public/\$JOB_NAME/${gitShortCommit}
            if [ ! -f ${logFilePath} ]; then
                mkdir -p ${sourceDir}/e2e-tests/logs
                cat > ${logFilePath} <<EOF
Log file ${logFileName} was not found in Jenkins workspace.
The test may have timed out or terminated before the test runner created/flushed the log.
Build URL: ${BUILD_URL}
EOF
            fi
            aws s3 ls \$S3_PATH/${logFileName} || :
            aws s3 cp --content-type text/plain --quiet ${logFilePath} \$S3_PATH/${logFileName}
        """
    }
}

void pushReportFile(String reportHtml, String gitShortCommit) {
    echo "Push ${reportHtml} to S3!"
    withCredentials([aws(credentialsId: 'AMI/OVF', accessKeyVariable: 'AWS_ACCESS_KEY_ID', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY')]) {
        sh """
            S3_PATH=s3://percona-jenkins-artifactory-public/\$JOB_NAME/${gitShortCommit}
            aws s3 cp --content-type text/html --quiet ${reportHtml} \$S3_PATH/${reportHtml} || :
        """
    }
}

void normalizeReports(List tests, String sourceDir = 'source') {
    def reportsDir = "${sourceDir}/e2e-tests/reports"
    sh "mkdir -p ${reportsDir}"

    for (int i = 0; i < tests.size(); i++) {
        def testName = tests[i]['name']
        def testResult = tests[i]['result']
        def testTime = tests[i]['time'] ?: 0

        if (testResult == 'skipped') {
            continue
        }

        try {
            unstash "report-${testName}"
        } catch (ignored) {
        }

        def xmlFile = "${reportsDir}/${testName}.xml"
        def htmlFile = "${reportsDir}/${testName}.html"

        // Always collapse to a single testcase per test so python (multi-method) and
        // bash-wrapper tests are counted identically in JUnit. Detail stays in the HTML.
        def failures = testResult == 'failure' ? 1 : 0
        def errors = testResult == 'error' ? 1 : 0
        def resultElement = ''
        if (testResult == 'failure') {
            resultElement = '<failure message="Jenkins reported test failure">Jenkins reported this test as failed. See the HTML report for details.</failure>'
        } else if (testResult == 'error') {
            resultElement = '<error message="Jenkins reported test error">Jenkins reported this test as errored (infrastructure/timeout). See the HTML report for details.</error>'
        }

        writeFile file: xmlFile, text: """<?xml version="1.0" encoding="utf-8"?>
<testsuites name="pytest tests">
<testsuite name="psmdb-e2e" errors="${errors}" failures="${failures}" skipped="0" tests="1" time="${testTime}">
<testcase classname="" name="${testName}" time="${testTime}">
${resultElement}
</testcase>
</testsuite>
</testsuites>"""

        if (!fileExists(htmlFile)) {
            def formattedTime = formatTime(testTime)
            def resultCapitalized
            def logMessage
            if (testResult == 'failure') {
                resultCapitalized = 'Failed'
                logMessage = 'Test did not produce a report'
            } else if (testResult == 'error') {
                resultCapitalized = 'Error'
                logMessage = 'Test errored (infrastructure/timeout) and did not produce a report'
            } else {
                resultCapitalized = 'Passed'
                logMessage = 'Test marked as passed (from previous run)'
            }

            writeFile file: htmlFile, text: """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8"/>
<title id="head-title">${testName}.html</title>
</head>
<body>
<div id="data-container" data-jsonblob='{"environment": {"Note": "Placeholder report generated because the test report was missing"}, "tests": {"${testName}": [{"extras": [], "result": "${resultCapitalized}", "testId": "${testName}", "duration": "${formattedTime}", "resultsTableRow": ["<td class=\\"col-result\\">${resultCapitalized}</td>", "<td>-</td>", "<td class=\\"col-testId\\">${testName}</td>", "<td class=\\"col-duration\\">${formattedTime}</td>", "<td>-</td>"], "log": "${logMessage}"}]}}'></div>
</body>
</html>"""
        }
    }
}

void formatReportDuration(String htmlFile) {
    def marker = ' tests ran in '
    def suffix = ' seconds'
    def html = readFile(htmlFile)

    def valueStart = html.indexOf(marker)
    if (valueStart < 0) {
        return
    }
    valueStart += marker.length()

    def valueEnd = html.indexOf(suffix, valueStart)
    if (valueEnd < 0) {
        return
    }

    def formatted = formatTime(html.substring(valueStart, valueEnd))
    writeFile file: htmlFile, text: html.substring(0, valueStart) + formatted + html.substring(valueEnd + suffix.length())
}

void writePipelineParameters(String pipelineParameters) {
    writeFile file: 'PipelineParameters.txt', text: pipelineParameters
    addSummary(icon: 'symbol-aperture-outline plugin-ionicons-api',
        text: "<pre>${pipelineParameters}</pre>"
    )
}

void publishPytestReports(Map config) {
    def tests = config.tests ?: []
    def sourceDir = config.sourceDir ?: 'source'
    def reportHtml = config.reportHtml ?: 'e2e-test-report.html'
    def gitShortCommit = config.gitShortCommit ?: env.GIT_SHORT_COMMIT
    def gitBranch = config.gitBranch ?: env.GIT_BRANCH
    def title = config.title ?: "PSMDB e2e tests - ${gitBranch} (${gitShortCommit})"
    def pushToS3 = config.containsKey('pushToS3') ? config.pushToS3 : true

    // HTML only. JUnit results come from TestsReport.xml (makeReportJUnit), which the pipelines publish;
    // publishing a second merged XML here counted every test twice.
    echo '=========================[ Publishing pytest HTML report ]========================='

    def startedTests = tests.findAll { test ->
        def result = test.containsKey('result') ? test.result : test['result']
        result && result != 'skipped'
    }

    if (!startedTests) {
        echo 'No started tests; skipping pytest report merge.'
        return
    }

    try {
        normalizeReports(tests, sourceDir)

        sh """
            export PATH="\$HOME/.local/bin:\$PATH"
            cd ${sourceDir}
            uv run pytest_html_merger -i e2e-tests/reports -o "\$WORKSPACE/${reportHtml}" -t "${title}"
        """

        if (fileExists(reportHtml)) {
            formatReportDuration(reportHtml)
        }

        archiveArtifacts artifacts: reportHtml, allowEmptyArchive: true

        if (pushToS3 && gitShortCommit && fileExists(reportHtml)) {
            pushReportFile(reportHtml, gitShortCommit)

            def reportUrl = "https://percona-jenkins-artifactory-public.s3.amazonaws.com/${env.JOB_NAME}/${gitShortCommit}/${reportHtml}"
            def reportLink = "<a href=\"${reportUrl}\">Test report</a>"
            currentBuild.description = currentBuild.description ? "${currentBuild.description} | ${reportLink}" : reportLink
        }
    } catch (err) {
        echo "Warning: optional HTML report publish failed: ${err}"
    }
}

void makeReport(List tests, Map testVariables) {
    echo '=========================[ Generating Parameters Report ]========================='

    def pipelineParameters = "testsuite name=${testVariables.job_name}\n"
    testVariables.images.each { key, value ->
        pipelineParameters += "${key}=${value ?: 'e2e_defaults'}\n"
    }

    pipelineParameters += "PLATFORM_VERSION=${testVariables.platform_version ?: 'e2e_defaults'}\n"
    pipelineParameters += "PLATFORM_CHANNEL=${testVariables.platform_channel ?: 'e2e_defaults'}\n"
    pipelineParameters += "PLATFORM_ARCH=${testVariables.platform_arch ?: 'e2e_defaults'}\n"
    pipelineParameters += "CLUSTER_WIDE=${testVariables.cluster_wide ?: 'e2e_defaults'}\n"

    writePipelineParameters(pipelineParameters)

    publishPytestReports(
        tests         : tests,
        gitShortCommit: testVariables.git_short_commit,
        gitBranch     : testVariables.git_branch,
        title         : "${testVariables.operator} e2e tests - ${testVariables.git_branch ?: env.GIT_BRANCH} (${testVariables.git_short_commit})"
    )
}

void makeReportJUnit(List tests, Map testVariables) {
    echo '=========================[ Generating Test Report ]========================='
    def testsReport = "<testsuite name=\"${testVariables.job_name}\">\n"
    tests.each { test ->
        testsReport += '<testcase name="' + test.name + '" time="' + test.time + '"><' + test.result + '/></testcase>\n'
    }
    testsReport += '</testsuite>\n'

    echo '=========================[ Generating Parameters Report ]========================='
    def pipelineParameters = "testsuite name=${testVariables.job_name}\n"
    testVariables.images.each { key, value ->
        pipelineParameters += "${key}=${value ?: 'e2e_defaults'}\n"
    }
    pipelineParameters += "PLATFORM_VER=${testVariables.platform_version}"
    if (testVariables.platform == 'gke') {
        pipelineParameters += "\nGKE_RELEASE_CHANNEL=${testVariables.platform_channel}"
    }

    writeFile file: 'TestsReport.xml', text: testsReport
    writeFile file: 'PipelineParameters.txt', text: pipelineParameters

    addSummary(icon: 'symbol-aperture-outline plugin-ionicons-api',
        text: "<pre>${pipelineParameters}</pre>"
    )
}

void shutdownLeftoverClusters(Map testVariables) {
    def libraries = testVariables.libraries

    testVariables.clusters.each { clusterSuffix ->
        try {
            def clusterCfg = [
                clusterName  : testVariables.cluster_name,
                clusterSuffix: clusterSuffix,
                region       : testVariables.region,
                zone         : testVariables.zone,
                projectId    : testVariables.project_id,
                kubeconfig   : "${testVariables.kubeconfigPath}/${getClusterFullName(testVariables.cluster_name, clusterSuffix)}"
            ]

            if (!testVariables.skip_kubeconfig) {
                libraries.tools.kubectlCleanupCluster(clusterCfg.kubeconfig)
            }

            libraries[testVariables.platform.toLowerCase()].shutdownCluster(clusterCfg, libraries)
        } catch (err) {
            echo "Cleanup failed for ${clusterSuffix}: ${err}"
        }
    }
}

// Adds the load of the cluster a test ran on to each of its Allure test cases. The samples of a
// cluster are unstashed once; loadSamples remembers which clusters have them.
void addTestClusterLoad(Map testVariables, String clusterSuffix, String resultsDir, Map settings, Map loadSamples) {
    if (!clusterSuffix || clusterSuffix == 'NA') {
        return
    }
    try {
        if (!loadSamples.containsKey(clusterSuffix)) {
            loadSamples[clusterSuffix] = false
            unstash "cluster-load-${clusterSuffix}"
            loadSamples[clusterSuffix] = true
        }
        if (loadSamples[clusterSuffix]) {
            testVariables.libraries.tools.addClusterLoadToAllure(
                resultsDir,
                "cluster-load-${clusterSuffix}.samples",
                [cpu: settings.cpu, memory: settings.memory, interval: settings.interval]
            )
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
        throw exc
    } catch (loadErr) {
        echo "Warning: no cluster load in the Allure report for ${resultsDir}: ${loadErr}"
    }
}

// One Environment entry per cluster on the Allure overview, with the line finishClusterLoad printed.
void writeClusterLoadEnvironment(Map testVariables, String resultsDir) {
    def summary = testVariables.cluster_load_summary ?: [:]
    if (!summary) {
        return
    }
    def lines = ["Tests.per.cluster=${testsPerCluster(testVariables)}"]
    for (clusterSuffix in summary.keySet().sort()) {
        lines << "Cluster.load.${clusterSuffix}=${summary[clusterSuffix]}"
    }
    def file = "${resultsDir}/environment.properties"
    def existing = fileExists(file) ? readFile(file).trim() : ''
    writeFile file: file, text: (existing ? existing + '\n' : '') + lines.join('\n') + '\n'
}

// Publishes one Allure report from the per-test results that runTest stashes when
// testVariables.allure is set. The per-test folders are merged into one before publishing:
// the plugin copies the previous build's history into every results path, so several paths
// would repeat each history entry in the trend. Tests skipped because they passed in an earlier
// build have no results here. A publishing problem does not fail the build.
void publishAllureReport(Map testVariables) {
    if (!testVariables?.allure || !testVariables.tests) {
        return
    }

    def merged = 'source/e2e-tests/allure-results-merged'
    sh "rm -rf ${merged} && mkdir -p ${merged}"
    def found = false
    def loadSettings = clusterLoadSettings(testVariables)
    def loadSamples = [:]
    for (int i = 0; i < testVariables.tests.size(); i++) {
        def testName = testVariables.tests[i].name
        if (testVariables.tests[i].result == 'skipped') {
            continue
        }
        try {
            unstash "allure-${testName}"
        } catch (ignored) {
            continue
        }
        def dir = "source/e2e-tests/allure-results/${testName}"
        if (sh(returnStatus: true, script: "ls ${dir}/*-result.json >/dev/null 2>&1") == 0) {
            if (loadSettings) {
                addTestClusterLoad(testVariables, testVariables.tests[i].cluster, dir, loadSettings, loadSamples)
            }
            // Result files have unique names; environment.properties is the same per run.
            sh "cp -R ${dir}/. ${merged}/"
            found = true
        }
    }

    if (!found) {
        echo 'No Allure results to publish (operator branches before PR #2726 write none)'
        return
    }
    writeClusterLoadEnvironment(testVariables, merged)
    try {
        allure includeProperties: false, results: [[path: merged]]
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
        throw exc
    } catch (Throwable exc) {
        // Throwable: a missing plugin raises NoSuchMethodError, which is not an Exception.
        echo "Warning: failed to publish the Allure report: ${exc}"
    }
}

void finalizeJob(Map testVariables) {
    if (!testVariables?.libraries) {
        echo 'Skipping finalize: libraries not loaded'
        return
    }

    echo 'CLUSTER ASSIGNMENTS\n' +
        (testVariables.tests ?: []).toString()
            .replace('], ', ']\n')
            .replace(']]', ']')
            .replaceFirst('\\[', '')

    if (testVariables.tests) {
        makeReportJUnit(testVariables.tests, testVariables)
        if (testVariables.test_executor_type == 'make') {
            makeReport(testVariables.tests, testVariables)
        }
        try {
            publishAllureReport(testVariables)
        } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
            throw exc
        } catch (Throwable exc) {
            echo "Warning: failed to collect or publish the Allure report: ${exc}"
        }
    }

    try {
        def sendJobSlack = load('cloud/common/sendJobSlackNotification.groovy')
        sendJobSlack.call(
            tests          : testVariables.tests,
            gitBranch      : testVariables.git_branch,
            platformVer    : testVariables.platform_version,
            platformChannel: testVariables.platform_channel,
            platformArch   : testVariables.platform_arch,
            clusterWide    : testVariables.cluster_wide,
            image          : testVariables.images?.IMAGE_MYSQL ?: testVariables.images?.IMAGE_MONGOD ?: testVariables.images?.IMAGE_PXC ?: testVariables.images?.IMAGE_POSTGRESQL,
            operatorImage  : testVariables.images?.IMAGE_OPERATOR
        )
    } catch (err) {
        echo "Slack helper load/call failed: ${err}"
    }

    shutdownLeftoverClusters(testVariables)
    testVariables.libraries.tools.dockerCleanupVolumes()
}

return this
