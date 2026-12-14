// CLOUD-1014 pilot: run several PG e2e tests at the same time on each GKE cluster and compare
// with one test per cluster. Same flow as pgo_gke.groovy, with these differences:
// - NUM_CLUSTERS, TESTS_PER_CLUSTER, SLOT_START_DELAY and the cluster load settings are parameters;
// - placement comes from OWN_CLUSTER_TESTS and TEST_LOCKS, because PG has no placement tags yet;
// - IMAGE_OPERATOR is required and the job never builds or pushes an operator image;
// - Allure report on.
// Temporary: delete this file and the pgo-par job after the pilot.
import groovy.transform.Field

@Field List clusters = []
@Field Map libraries = [:]
@Field Map testVariables = [:]
@Field String sourceRepo = 'https://github.com/percona/percona-postgresql-operator'
@Field String operatorImage = 'docker.io/perconalab/percona-postgresql-operator'

def getLibraries() {
    def loader = load('cloud/common/libraries.groovy')
    libraries = loader.loadLibraries()
}

// Map of test name to [own: Boolean, locks: List] from OWN_CLUSTER_TESTS and TEST_LOCKS.
Map pilotPlacement() {
    def placement = [:]
    for (name in (params.OWN_CLUSTER_TESTS ?: '').split('\\s+')) {
        if (name) {
            placement[name] = [own: true, locks: []]
        }
    }
    for (line in (params.TEST_LOCKS ?: '').split('\\n')) {
        def parts = line.split(':', 2)
        if (parts.size() != 2 || !parts[0].trim()) {
            continue
        }
        def lock = parts[0].trim()
        for (name in parts[1].trim().split('\\s+')) {
            if (!name) {
                continue
            }
            def entry = placement[name] ?: [own: false, locks: []]
            entry.locks = entry.locks + [lock]
            placement[name] = entry
        }
    }
    return placement
}

String jenkinsAgentLabel() {
    return params.JENKINS_AGENT == 'Hetzner' ? 'docker-x64-min' : 'docker'
}

pipeline {
    parameters {
        text(name: 'TEST_LIST', defaultValue: '', description: 'Tests to run, one per line. Empty: e2e-tests/run-release.csv')
        text(name: 'OWN_CLUSTER_TESTS', defaultValue: '''k8s-upgrade
huge-pages
upgrade-minor
operator-upgrade-cert-manager
operator-upgrade-extensions
migration-backup-s3
migration-data-volumes
migration-from-crunchy-backup-restore
migration-from-crunchy-pv
migration-from-crunchy-standby
cert-management-policy
cert-manager-tls
custom-tls
ldap-tls
logical-replica''', description: 'Tests that run alone on a cluster: they change CRDs, nodes, the cluster itself, or install cert-manager or the Crunchy operator. logical-replica fails next to other tests (state broken instead of invalidated after a restore).')
        text(name: 'TEST_LOCKS', defaultValue: '''vault: pg-tde pg-tde-wal-encrypt start-from-backup-tde major-upgrade-17-to-18 major-upgrade-18-to-19 standby-pgbackrest standby-streaming
chaos-mesh: operator-self-healing self-healing standby-pgbackrest standby-streaming''', description: 'One line per lock, "lock: test test ...". Tests holding the same lock never run at the same time on one cluster (shared Vault in the vault namespace, chaos-mesh CRDs).')
        string(name: 'NUM_CLUSTERS', defaultValue: '12', description: 'Number of GKE clusters')
        string(name: 'TESTS_PER_CLUSTER', defaultValue: '3', description: 'Tests running at the same time on each cluster. 1 gives the serial baseline.')
        string(name: 'SLOT_START_DELAY', defaultValue: '0', description: 'Seconds between the first test of each slot, so the startup load does not line up')
        choice(name: 'CLUSTER_LOAD', choices: ['YES', 'NO'], description: 'Sample kubectl top nodes during the run: load per test case in the Allure report, one line per cluster in the log')
        string(name: 'LOAD_HIGH_CPU', defaultValue: '90', description: 'Mark a cluster HIGH when its busiest node stays at this CPU % or more...')
        string(name: 'LOAD_HIGH_MEMORY', defaultValue: '70', description: '...or at this memory % or more...')
        string(name: 'LOAD_HIGH_AFTER', defaultValue: '120', description: '...for this many seconds without a break')
        string(name: 'ADMIT_CPU', defaultValue: '60', description: 'Start a test next to running ones only while the busiest node is below this CPU %...')
        string(name: 'ADMIT_MEMORY', defaultValue: '60', description: '...and below this memory %...')
        string(name: 'ADMIT_AFTER_START', defaultValue: '120', description: '...and this many seconds after the previous start on the cluster')
        choice(name: 'IGNORE_PREVIOUS_RUN', choices: ['YES', 'NO'], description: 'Ignore passed tests in previous run (run all)')
        choice(name: 'ARCH', choices: ['amd64', 'arm64'], description: 'Architecture')
        choice(name: 'PILLAR_VERSION', choices: ['none', '14', '14-postgis', '14-community', '15', '15-postgis', '15-community', '16', '16-postgis', '16-community', '17', '17-postgis', '17-community', '18', '18-postgis', '18-community', '19', '19-postgis', '19-community'], description: 'For release runs. PG version to test. Use -postgis or -community to select those images from release_versions. PostgreSQL 19 community supports UBI9 only.')
        choice(name: 'UBI_VERSION', choices: ['UBI9', 'UBI8', 'UBI10'], description: 'Base image for official, PostGIS, and community pillars. Official/PostGIS UBI9 uses unsuffixed keys; community is UBI8/UBI9 only.')
        string(name: 'GIT_BRANCH', defaultValue: 'main', description: 'Tag/Branch for percona/percona-postgresql-operator repository')
        string(name: 'GIT_REPO', defaultValue: 'https://github.com/percona/percona-postgresql-operator', description: 'percona-postgresql-operator repository')
        string(name: 'PLATFORM_VER', defaultValue: 'latest', description: 'GKE kubernetes version. If set to min or max, value will be automatically taken from release_versions file.')
        choice(name: 'GKE_RELEASE_CHANNEL', choices: ['rapid', 'stable', 'regular', 'None'], description: 'GKE release channel. Will be forced to stable for release run.')
        choice(name: 'CLUSTER_WIDE', choices: ['NO'], description: 'Pilot runs namespaced only: cluster-wide PG tests cannot share a cluster yet (WATCH_NAMESPACE is empty)')
        string(name: 'PG_VER', defaultValue: '', description: 'PG version')
        string(name: 'IMAGE_OPERATOR', defaultValue: 'perconalab/percona-postgresql-operator:main', description: 'Required. An existing operator image; this job does not build one.')
        string(name: 'IMAGE_POSTGRESQL', defaultValue: '', description: 'ex: perconalab/percona-postgresql-operator:main-ppg18-postgres')
        string(name: 'IMAGE_PGBOUNCER', defaultValue: '', description: 'ex: perconalab/percona-postgresql-operator:main-pgbouncer18')
        string(name: 'IMAGE_BACKREST', defaultValue: '', description: 'ex: perconalab/percona-postgresql-operator:main-pgbackrest18')
        string(name: 'IMAGE_PMM_CLIENT', defaultValue: '', description: 'ex: perconalab/pmm-client:3-dev-latest')
        string(name: 'IMAGE_PMM_SERVER', defaultValue: '', description: 'ex: perconalab/pmm-server:3-dev-latest')
        string(name: 'IMAGE_UPGRADE', defaultValue: '', description: 'ex: perconalab/percona-postgresql-operator:main-upgrade')
        string(name: 'IMAGE_LOGCOLLECTOR', defaultValue: '', description: 'ex: perconalab/percona-postgresql-operator:main-logcollector')
        string(name: 'GKE_REGION', defaultValue: 'us-central1-c', description: 'GKE region to use for cluster')
        choice(name: 'SKIP_TEST_WARNINGS', choices: ['false', 'true'], description: 'Skip test warnings that requires release documentation')
        choice(name: 'JENKINS_AGENT', choices: ['Hetzner', 'AWS'], description: 'Cloud infra for build')
    }
    agent {
        label jenkinsAgentLabel()
    }
    options {
        buildDiscarder(logRotator(daysToKeepStr: '-1', artifactDaysToKeepStr: '-1', numToKeepStr: '30', artifactNumToKeepStr: '30'))
        skipDefaultCheckout()
        disableConcurrentBuilds()
        timeout(time: 6, unit: 'HOURS')
    }
    stages {
        stage('Init Workspace') {
            steps {
                script {
                    if (!params.IMAGE_OPERATOR?.trim()) {
                        error('IMAGE_OPERATOR is required: this job does not build or push an operator image')
                    }
                    deleteDir()
                    checkout scm
                    getLibraries()
                    libraries.tools.gitClone([
                        repo: params.GIT_REPO ?: sourceRepo,
                        branch: GIT_BRANCH
                    ])
                }
            }
        }

        stage('Prepare Node') {
            steps {
                script {
                    libraries.dependencies.prepareNode(
                        libraries,
                        '',
                        'pg',
                        'gcloud'
                    )
                }
            }
        }

        stage('Prepare Test Variables') {
            steps {
                script {
                    testVariables = libraries.tests.prepareVersions([
                        libraries             : libraries,
                        release_versions      : 'source/e2e-tests/release_versions',
                        operator              : 'pg',
                        platform              : 'gke',
                        platform_channel      : GKE_RELEASE_CHANNEL,
                        platform_version      : PLATFORM_VER,
                        platform_arch         : ARCH,
                        zone                  : GKE_REGION,
                        hugepages             : true,
                        cluster_wide          : CLUSTER_WIDE,
                        pillar_version        : PILLAR_VERSION,
                        ubi_version           : UBI_VERSION,
                        git_branch            : GIT_BRANCH,
                        source_repo           : params.GIT_REPO ?: sourceRepo,
                        job_name              : JOB_NAME,
                        db_version            : PG_VER,
                        test_executor_type    : 'kuttl',
                        default_operator_image: "${operatorImage}:${GIT_BRANCH}",
                        extra_envs            : libraries.tests.buildPgExtraEnvs(
                            pillarVersion   : PILLAR_VERSION,
                            ubiVersion      : UBI_VERSION,
                            imagePostgresql : IMAGE_POSTGRESQL,
                            pgVer           : PG_VER,
                            skipTestWarnings: SKIP_TEST_WARNINGS
                        ),
                        clusters              : clusters,
                        numClusters           : NUM_CLUSTERS as Integer,
                        tests_per_cluster     : TESTS_PER_CLUSTER as Integer,
                        slot_start_delay_seconds: SLOT_START_DELAY as Integer,
                        placement             : pilotPlacement(),
                        allure                : true,
                        cluster_load          : [
                            enabled           : CLUSTER_LOAD == 'YES',
                            interval_seconds  : 30,
                            cpu_percent       : LOAD_HIGH_CPU as Integer,
                            memory_percent    : LOAD_HIGH_MEMORY as Integer,
                            high_after_seconds: LOAD_HIGH_AFTER as Integer,
                            admit_cpu_percent : (params.ADMIT_CPU ?: '60') as Integer,
                            admit_memory_percent: (params.ADMIT_MEMORY ?: '60') as Integer,
                            admit_after_start_seconds: (params.ADMIT_AFTER_START ?: '120') as Integer
                        ],
                        kubeconfigPath        : '/tmp',
                        retries               : 1,
                        jenkins_agent_label   : jenkinsAgentLabel(),
                        images: [
                            IMAGE_OPERATOR    : IMAGE_OPERATOR,
                            IMAGE_POSTGRESQL  : IMAGE_POSTGRESQL,
                            IMAGE_PGBOUNCER   : IMAGE_PGBOUNCER,
                            IMAGE_BACKREST    : IMAGE_BACKREST,
                            IMAGE_PMM_CLIENT  : IMAGE_PMM_CLIENT,
                            IMAGE_PMM_SERVER  : IMAGE_PMM_SERVER,
                            IMAGE_UPGRADE     : IMAGE_UPGRADE,
                            IMAGE_LOGCOLLECTOR: IMAGE_LOGCOLLECTOR
                        ]
                    ])

                    currentBuild.displayName = "#${currentBuild.number} ${NUM_CLUSTERS}x${TESTS_PER_CLUSTER} ${GIT_BRANCH}"
                    currentBuild.description = libraries.tests.buildJobDescription(testVariables)
                    libraries.tests.printTestVariables(testVariables)
                }
            }
        }

        stage('Init Tests') {
            steps {
                script {
                    libraries.tests.initTestRun(testVariables, [
                        testList          : TEST_LIST,
                        testSuite         : 'run-release.csv',
                        ignorePreviousRun : IGNORE_PREVIOUS_RUN
                    ])
                }
            }
        }

        stage('Run Tests') {
            options {
                timeout(time: 4, unit: 'HOURS')
            }
            steps {
                script {
                    parallel libraries.tests.buildParallelClusterStages(testVariables)
                }
            }
        }
    }
    post {
        always {
            script {
                libraries.tests.finalizeJob(testVariables)
            }

            junit testResults: 'TestsReport.xml', healthScaleFactor: 1.0, allowEmptyResults: true
            archiveArtifacts artifacts: '*.xml,*.txt', allowEmptyArchive: true
            deleteDir()
        }
    }
}
