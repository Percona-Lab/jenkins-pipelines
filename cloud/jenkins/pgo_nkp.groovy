import groovy.transform.Field

@Field Integer numClusters = 2
@Field List clusters = []
@Field Map libraries = [:]
@Field Map testVariables = [:]
@Field String sourceRepo = 'https://github.com/percona/percona-postgresql-operator'
@Field String defaultOperatorImage = 'docker.io/perconalab/percona-postgresql-operator:main'

def getLibraries() {
    def loader = load('cloud/common/libraries.groovy')
    libraries = loader.loadLibraries()
}

pipeline {
    agent {
        label params.JENKINS_AGENT_LABEL
    }

    parameters {
        string(name: 'JENKINS_AGENT_LABEL', defaultValue: 'docker-x64-min', description: 'Jenkins agent label used to run the NKP tests')
        string(name: 'GIT_BRANCH', defaultValue: 'main', description: 'PG Operator branch or tag')
        choice(name: 'TEST_SUITE', choices: ['run-release.csv', 'run-community.csv'], description: 'Suite used when TEST_LIST is empty')
        text(name: 'TEST_LIST', defaultValue: 'init-deploy', description: 'Test names, one per line; distributed once across the two clusters')
        choice(name: 'IGNORE_PREVIOUS_RUN', choices: ['NO', 'YES'], description: 'Ignore passed tests in previous run (run all)')
        choice(name: 'PLATFORM_VERSION', choices: ['v1.35.2'], description: 'Kubernetes version of the NKP lab (fixed)')
        choice(name: 'PILLAR_VERSION', choices: ['none', '14', '14-postgis', '14-community', '15', '15-postgis', '15-community', '16', '16-postgis', '16-community', '17', '17-postgis', '17-community', '18', '18-postgis', '18-community', '19', '19-postgis', '19-community'], description: 'For release runs. PG version to test. Images not set below are loaded from source/e2e-tests/release_versions. Use -postgis or -community to select those images. PostgreSQL 19 community supports UBI9 only.')
        choice(name: 'UBI_VERSION', choices: ['UBI9', 'UBI8', 'UBI10'], description: 'Base image for official, PostGIS, and community pillars. Official/PostGIS UBI9 uses unsuffixed keys; community is UBI8/UBI9 only.')
        string(name: 'PG_VERSION', defaultValue: '18', description: 'PostgreSQL major version for non-release runs (PILLAR_VERSION=none). Ignored when PILLAR_VERSION is set.')
        choice(name: 'CLUSTER_WIDE', choices: ['NO', 'YES'], description: 'Operator installation mode')
        choice(name: 'DEBUG_TESTS', choices: ['NO', 'YES'], description: 'Enable test debugging')
        choice(name: 'SKIP_TEST_WARNINGS', choices: ['true', 'false'], description: 'Skip warnings requiring release documentation')
        string(name: 'IMAGE_OPERATOR', defaultValue: '', description: 'Existing operator image; no image is built by this job. Empty: IMAGE_OPERATOR from release_versions on release runs, otherwise docker.io/perconalab/percona-postgresql-operator:main')
        string(name: 'IMAGE_POSTGRESQL', defaultValue: '', description: 'Optional PostgreSQL image override')
        string(name: 'IMAGE_PGBOUNCER', defaultValue: '', description: 'Optional PgBouncer image override')
        string(name: 'IMAGE_BACKREST', defaultValue: '', description: 'Optional pgBackRest image override')
        string(name: 'IMAGE_UPGRADE', defaultValue: '', description: 'Optional upgrade image override')
        string(name: 'IMAGE_PMM_CLIENT', defaultValue: '', description: 'Optional PMM client image override')
        string(name: 'IMAGE_PMM_SERVER', defaultValue: '', description: 'Optional PMM server image override')
        string(name: 'IMAGE_LOGCOLLECTOR', defaultValue: '', description: 'Optional log collector image override')
    }

    options {
        buildDiscarder(logRotator(numToKeepStr: '30'))
        skipDefaultCheckout()
        disableConcurrentBuilds()
        timeout(time: 6, unit: 'HOURS')
    }

    stages {
        stage('Init Workspace') {
            steps {
                script {
                    deleteDir()
                    checkout scm
                    getLibraries()
                    libraries.tools.gitClone([
                        repo: sourceRepo,
                        branch: params.GIT_BRANCH
                    ])
                }
            }
        }

        stage('Prepare Node') {
            steps {
                script {
                    libraries.dependencies.prepareNode(libraries, '', 'pg', 'nkp')
                }
            }
        }

        stage('Prepare Test Variables') {
            steps {
                script {
                    def pillarVersion = params.PILLAR_VERSION ?: 'none'
                    def releaseRun = pillarVersion != 'none'

                    testVariables = libraries.tests.prepareVersions([
                        libraries             : libraries,
                        release_versions      : 'source/e2e-tests/release_versions',
                        operator              : 'pg',
                        platform              : 'nkp',
                        platform_version      : params.PLATFORM_VERSION,
                        platform_channel      : 'existing',
                        cluster_wide          : params.CLUSTER_WIDE,
                        pillar_version        : pillarVersion,
                        ubi_version           : params.UBI_VERSION,
                        git_branch            : params.GIT_BRANCH,
                        source_repo           : sourceRepo,
                        job_name              : env.JOB_BASE_NAME,
                        db_version            : releaseRun ? pillarVersion.replace('-postgis', '').replace('-community', '') : params.PG_VERSION,
                        debug_tests           : params.DEBUG_TESTS,
                        test_executor_type    : 'kuttl',
                        default_operator_image: params.IMAGE_OPERATOR ?: defaultOperatorImage,
                        extra_envs            : libraries.tests.buildPgExtraEnvs(
                            pillarVersion   : pillarVersion,
                            ubiVersion      : params.UBI_VERSION,
                            imagePostgresql : params.IMAGE_POSTGRESQL,
                            pgVer           : params.PG_VERSION,
                            skipTestWarnings: params.SKIP_TEST_WARNINGS,
                            extra           : [PLATFORM: 'nkp']
                        ),
                        clusters              : clusters,
                        numClusters           : numClusters,
                        kubeconfigPath        : "/tmp/nkp-${env.BUILD_TAG.replaceAll(/[^a-zA-Z0-9._-]/, '-')}",
                        retries               : 1,
                        jenkins_agent_label   : params.JENKINS_AGENT_LABEL,
                        images: [
                            IMAGE_OPERATOR    : params.IMAGE_OPERATOR,
                            IMAGE_POSTGRESQL  : params.IMAGE_POSTGRESQL,
                            IMAGE_PGBOUNCER   : params.IMAGE_PGBOUNCER,
                            IMAGE_BACKREST    : params.IMAGE_BACKREST,
                            IMAGE_UPGRADE     : params.IMAGE_UPGRADE,
                            IMAGE_PMM_CLIENT  : params.IMAGE_PMM_CLIENT,
                            IMAGE_PMM_SERVER  : params.IMAGE_PMM_SERVER,
                            IMAGE_LOGCOLLECTOR: params.IMAGE_LOGCOLLECTOR
                        ]
                    ])

                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${params.GIT_BRANCH} NKP"
                    currentBuild.description = libraries.tests.buildJobDescription(testVariables)
                    libraries.tests.printTestVariables(testVariables)
                }
            }
        }

        stage('Init Tests') {
            steps {
                script {
                    libraries.tests.initTestRun(testVariables, [
                        testList         : params.TEST_LIST,
                        testSuite        : params.TEST_SUITE,
                        ignorePreviousRun: params.IGNORE_PREVIOUS_RUN
                    ])
                    if (!testVariables.tests) {
                        error('Select at least one PG test')
                    }
                }
            }
        }

        stage('Run Tests') {
            steps {
                script {
                    lock(resource: 'nkp-percona-cluster-1', extra: [[resource: 'nkp-percona-cluster-2']]) {
                        parallel libraries.tests.buildParallelClusterStages(testVariables)
                    }
                }
            }
        }
    }

    post {
        always {
            script {
                libraries.tests.finalizeJob(testVariables)
            }
            junit testResults: 'TestsReport.xml', allowEmptyResults: true
            archiveArtifacts artifacts: '*.xml,*.txt', allowEmptyArchive: true
            deleteDir()
        }
    }
}
