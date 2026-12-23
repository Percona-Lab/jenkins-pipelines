// Tests several PG images in one build (pgo_images.groovy). Every image gets its own test
// variables, test list and cluster; the test execution itself is tests.groovy.

// [image, label, flavor, pillar, ubi] for a PG image, or null when the flavor or the PostgreSQL
// version cannot be read from its name:
//   percona/percona-distribution-postgresql:18.7.1-4-ubi8                -> pg18-ubi8
//   percona/percona-distribution-postgresql-with-postgis:17.12.1-4       -> postgis17-ubi9
//   percona/percona-postgresql-operator:postgresql18.7-1-community-ubi8  -> pg18-community-ubi8
// Images without a UBI suffix are UBI9, as in e2e-tests/release_versions.
@com.cloudbees.groovy.cps.NonCPS
Map parseImage(String image) {
    if (!(image ==~ /[\w.\/:-]+:[\w.-]+/)) {
        return null
    }
    def repo = image.substring(0, image.lastIndexOf(':')).tokenize('/')[-1]
    def tag = image.substring(image.lastIndexOf(':') + 1)

    def flavor
    def version
    if (tag.contains('community')) {
        flavor = 'community'
        version = tag =~ /postgres(?:ql)?(\d+)/
    } else if (repo == 'percona-distribution-postgresql-with-postgis') {
        flavor = 'postgis'
        version = tag =~ /^(\d+)/
    } else if (repo == 'percona-distribution-postgresql') {
        flavor = 'official'
        version = tag =~ /^(\d+)/
    } else {
        return null
    }
    if (!version.find()) {
        return null
    }

    def major = version.group(1)
    def ubiMatcher = tag =~ /ubi(\d+)/
    def ubi = ubiMatcher.find() ? ubiMatcher.group(1) : '9'
    def pillarSuffix = flavor == 'official' ? '' : "-${flavor}"
    def label = "${flavor == 'postgis' ? 'postgis' : 'pg'}${major}${flavor == 'community' ? '-community' : ''}-ubi${ubi}"

    return [
        image : image,
        label : label.toString(),
        flavor: flavor,
        pillar: "${major}${pillarSuffix}".toString(),
        ubi   : "UBI${ubi}".toString()
    ]
}

List parseImages(String text) {
    def images = []
    def unknown = []
    def labels = []
    def duplicates = []

    for (line in (text ?: '').split('\n')) {
        def image = line.trim()
        if (!image) {
            continue
        }
        def parsed = parseImage(image)
        if (!parsed) {
            unknown << image
        } else if (labels.contains(parsed.label)) {
            duplicates << "${image} (${parsed.label})"
        } else {
            labels << parsed.label
            images << parsed
        }
    }

    if (unknown) {
        error("IMAGES: cannot read the image type and PostgreSQL version from:\n${unknown.join('\n')}")
    }
    if (duplicates) {
        error("IMAGES: more than one image for the same type, PostgreSQL version and UBI:\n${duplicates.join('\n')}")
    }
    if (!images) {
        error('IMAGES is empty: add one PG image per line')
    }
    return images
}

// [testList, testSuite] of an image in a hotfix release (rules in CLOUD-1015).
Map hotfixTests(Map image, String arch) {
    if (arch == 'arm64') {
        // select-tests.sh has no rule for this yet. Use it here once tests.yaml has one.
        return [testList: 'demand-backup']
    }
    if (image.flavor == 'postgis' || image.ubi != 'UBI9') {
        return [testSuite: 'pg-smoke']
    }
    error("${image.image} gets the full release suite on ${arch}, which is too long for one cluster. Use a pgo-gke job, or set TEST_SUITE or TEST_LIST.")
}

// One run per image: [label, image, vars], where vars are the test variables of tests.groovy.
// cfg: images (the IMAGES text), base (test variables common to all images), testList, testSuite
// ('auto' picks hotfixTests), ignorePreviousRun, skipTestWarnings.
// Everything is checked here, before the first cluster is created.
List prepareRuns(Map cfg) {
    def tests = cfg.base.libraries.tests
    def clusters = []
    def runs = []
    def platformVersion = cfg.base.platform_version

    for (image in parseImages(cfg.images)) {
        def selection = [testList: cfg.testList, testSuite: cfg.testSuite]
        if (cfg.testSuite == 'auto' && !cfg.testList?.trim()) {
            selection = hotfixTests(image, cfg.base.platform_arch)
        }

        echo "=========================[ ${image.label}: ${image.image} ]========================="
        def vars = cfg.base + [
            pillar_version  : image.pillar,
            ubi_version     : image.ubi,
            platform_version: platformVersion,
            images          : cfg.base.images + [IMAGE_POSTGRESQL: image.image],
            extra_envs      : tests.buildPgExtraEnvs(
                pillarVersion   : image.pillar,
                ubiVersion      : image.ubi,
                imagePostgresql : image.image,
                skipTestWarnings: cfg.skipTestWarnings
            )
        ]
        tests.prepareVersions(vars)
        // Resolved once, so that every image is tested on the same Kubernetes version.
        platformVersion = vars.platform_version
        // One list for the build: finalizeJob deletes the clusters that are still in it.
        vars.clusters = clusters
        // Images run the same tests, so the test name alone does not identify a log.
        vars.log_prefix = "${image.label}-".toString()

        tests.initTestRun(vars, [
            testList         : selection.testList,
            testSuite        : selection.testSuite,
            ignorePreviousRun: cfg.ignorePreviousRun
        ])
        runs << [label: image.label, image: image.image, vars: vars, claimed: false]
    }
    return runs
}

@com.cloudbees.groovy.cps.NonCPS
Map claimNextRun(List runs) {
    synchronized (runs) {
        for (run in runs) {
            if (!run.claimed) {
                run.claimed = true
                return run
            }
        }
        return null
    }
}

// Tests that never started because their cluster failed. No other cluster runs them, so they must
// not stay 'skipped' in the report.
@com.cloudbees.groovy.cps.NonCPS
void failPendingTests(List tests) {
    synchronized (tests) {
        for (test in tests) {
            if (test.result == 'skipped') {
                test.result = 'failure'
            }
        }
    }
}

// True for a timeout inside a run (cluster creation or deletion), false for a user abort and for
// the timeout of the whole build, which ends at deadline.
Boolean isStepTimeout(Object exc, Long deadline) {
    if (System.currentTimeMillis() >= deadline) {
        return false
    }
    try {
        for (cause in exc.causes) {
            if ("${cause.shortDescription}".startsWith('Timeout')) {
                return true
            }
        }
    } catch (ignored) {
        echo 'Cannot read the cause of the interruption, stopping'
    }
    return false
}

// Creates the cluster, runs the tests of one image and deletes the cluster. A failure is reported
// on the stage of the image and does not stop the other images.
void runImage(Map run, String clusterSuffix, Long deadline) {
    def problem = null
    try {
        run.vars.libraries.tests.clusterRunnerWithProviderCredentials(clusterSuffix, run.vars)
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException exc) {
        if (!isStepTimeout(exc, deadline)) {
            throw exc
        }
        problem = 'a cluster operation timed out'
    } catch (Exception exc) {
        problem = "${exc.message ?: exc}"
    }
    if (!problem) {
        return
    }

    failPendingTests(run.vars.tests)
    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE', message: "${run.label} failed") {
        error("${run.label}: ${problem}")
    }
    // Fails the branch when the agent is gone, so that the images left go to the other clusters.
    sh 'true'
}

// Branches for `parallel`, one per cluster running at the same time. Each branch takes the next
// image from the list until none is left and shows it as a stage named after the image. The
// branches keep the cluster1..N names because every GKE cluster needs the subnetwork
// jenkins-cluster<N>.
Map buildStages(List runs, Integer maxParallel, Long deadline) {
    def pending = []
    for (run in runs) {
        if (run.vars.libraries.tests.hasPendingTests(run.vars)) {
            pending << run
        } else {
            echo "SKIP: every test of ${run.label} passed in a previous build"
        }
    }
    def count = pending.size() < maxParallel ? pending.size() : maxParallel
    echo "Testing ${pending.size()} of ${runs.size()} images, up to ${count} clusters at the same time"

    def branches = [:]
    if (!pending) {
        return branches
    }

    def common = pending[0].vars
    def libraries = common.libraries
    libraries.tests.prepareTestSources(common)

    for (int i = 1; i <= count; i++) {
        def clusterSuffix = "cluster${i}".toString()
        branches[clusterSuffix] = {
            node(common.jenkins_agent_label) {
                libraries.tools.unstashClonedGitFiles()
                libraries.dependencies.prepareNode(
                    libraries,
                    common.test_executor_type,
                    common.operator,
                    common.platform,
                    common.platform_version
                )
                while (true) {
                    def run = claimNextRun(pending)
                    if (run == null) {
                        break
                    }
                    stage(run.label) {
                        runImage(run, clusterSuffix, deadline)
                    }
                }
            }
        }
    }
    return branches
}

// Test variables for tests.finalizeJob: one report with a row per image and test.
Map reportVariables(List runs) {
    if (!runs) {
        return [:]
    }
    def tests = []
    def images = [IMAGE_OPERATOR: runs[0].vars.images.IMAGE_OPERATOR]
    for (run in runs) {
        images[run.label] = run.image
        for (test in run.vars.tests) {
            tests << [
                name   : "${run.label}/${test.name}".toString(),
                cluster: test.cluster,
                result : test.result,
                time   : test.time
            ]
        }
    }
    return runs[0].vars + [tests: tests, images: images]
}

return this
