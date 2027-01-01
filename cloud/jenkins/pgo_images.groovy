import groovy.transform.Field

// The jenkins-cluster1..12 subnetworks exist in jenkins-vpc.
@Field Integer maxClusters = 12
@Field Integer testsTimeoutHours = 11
@Field Map libraries = [:]
@Field List runs = []
@Field String sourceRepo = 'https://github.com/percona/percona-postgresql-operator'

def getLibraries() {
    def loader = load('cloud/common/libraries.groovy')
    libraries = loader.loadLibraries()
}

String jenkinsAgentLabel() {
    return params.JENKINS_AGENT == 'Hetzner' ? 'docker-x64-min' : 'docker'
}

pipeline {
    parameters {
        text(name: 'IMAGES', defaultValue: '', description: 'PG images to test, one per line: official, PostGIS or community. Each image gets its own cluster. ex: percona/percona-distribution-postgresql:18.7.1-4-ubi8')
        choice(name: 'ARCH', choices: ['arm64'], description: 'Architecture')
        choice(name: 'PLATFORM', choices: ['gke'], description: 'Kubernetes platform')
        string(name: 'IMAGE_OPERATOR', defaultValue: '', description: 'Operator image, not built by this job. Empty: IMAGE_OPERATOR from release_versions. ex: perconalab/percona-postgresql-operator:main')
        string(name: 'MAX_PARALLEL', defaultValue: '8', description: 'Clusters running at the same time, 1 to 12. The other images wait for a free one.')
        choice(name: 'TEST_SUITE', choices: ['auto', 'arm-smoke', 'pg-smoke', 'release'], description: 'Suite from e2e-tests/tests.yaml, used only if TEST_LIST is not specified. auto: only demand-backup, as in hotfix releases. arm-smoke and pg-smoke need a branch with e2e-tests/select-tests.sh. The tests of an image run one after another on one cluster, which GKE cleanup deletes after 6 hours, so use the pgo-gke jobs for the full release suite.')
        text(name: 'TEST_LIST', defaultValue: '', description: 'List of tests to run for every image, separated by new line')
        choice(name: 'IGNORE_PREVIOUS_RUN', choices: ['NO', 'YES'], description: 'NO: run only the image and test pairs that did not pass yet with the same parameters. YES: run all')
        string(name: 'GIT_BRANCH', defaultValue: 'main', description: 'Tag/Branch for percona/percona-postgresql-operator repository. The other images (pgBouncer, pgBackRest, upgrade, ...) come from its release_versions file.')
        string(name: 'GIT_REPO', defaultValue: 'https://github.com/percona/percona-postgresql-operator', description: 'percona-postgresql-operator repository')
        string(name: 'PLATFORM_VER', defaultValue: 'max', description: 'Kubernetes version. If set to min or max, value will be automatically taken from release_versions file.')
        choice(name: 'CLUSTER_WIDE', choices: ['YES', 'NO'], description: 'Run tests in cluster wide mode')
        string(name: 'GKE_REGION', defaultValue: 'us-central1-a', description: 'GKE region to use for cluster')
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
        timeout(time: 12, unit: 'HOURS')
    }
    stages {
        stage('Init Workspace') {
            steps {
                script {
                    def maxParallel = (params.MAX_PARALLEL ==~ /\d{1,2}/) ? params.MAX_PARALLEL as Integer : 0
                    if (maxParallel < 1 || maxParallel > maxClusters) {
                        error("MAX_PARALLEL must be a number from 1 to ${maxClusters}, got: ${params.MAX_PARALLEL}")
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

        stage('Prepare Images') {
            steps {
                script {
                    runs = libraries.pgImages.prepareRuns(
                        images           : IMAGES,
                        testList         : TEST_LIST,
                        testSuite        : TEST_SUITE,
                        ignorePreviousRun: IGNORE_PREVIOUS_RUN,
                        skipTestWarnings : SKIP_TEST_WARNINGS,
                        base             : [
                            libraries          : libraries,
                            release_versions   : 'source/e2e-tests/release_versions',
                            operator           : 'pg',
                            platform           : PLATFORM,
                            platform_channel   : 'stable',
                            platform_version   : PLATFORM_VER,
                            platform_arch      : ARCH,
                            zone               : GKE_REGION,
                            hugepages          : true,
                            cluster_wide       : CLUSTER_WIDE,
                            git_branch         : GIT_BRANCH,
                            source_repo        : params.GIT_REPO ?: sourceRepo,
                            job_name           : JOB_NAME,
                            test_executor_type : 'kuttl',
                            kubeconfigPath     : '/tmp',
                            retries            : 1,
                            jenkins_agent_label: jenkinsAgentLabel(),
                            images             : [
                                IMAGE_OPERATOR    : IMAGE_OPERATOR,
                                IMAGE_POSTGRESQL  : '',
                                IMAGE_PGBOUNCER   : '',
                                IMAGE_BACKREST    : '',
                                IMAGE_PMM_CLIENT  : '',
                                IMAGE_PMM_SERVER  : '',
                                IMAGE_UPGRADE     : '',
                                IMAGE_LOGCOLLECTOR: ''
                            ]
                        ]
                    )

                    currentBuild.displayName = "#${currentBuild.number} ${GIT_BRANCH}"
                    currentBuild.description = "${runs[0].vars.platform_version} ${ARCH} ${runs.size()} images ${CLUSTER_WIDE == 'YES' ? 'CW' : 'NON-CW'}"
                }
            }
        }

        stage('Run Tests') {
            steps {
                script {
                    def deadline = System.currentTimeMillis() + testsTimeoutHours * 3600000L
                    def branches = libraries.pgImages.buildStages(runs, MAX_PARALLEL as Integer, deadline)
                    if (branches) {
                        timeout(time: testsTimeoutHours, unit: 'HOURS') {
                            parallel branches
                        }
                    }
                }
            }
        }
    }
    post {
        always {
            script {
                if (runs) {
                    libraries.tests.finalizeJob(libraries.pgImages.reportVariables(runs))
                }
            }

            junit testResults: 'TestsReport.xml', healthScaleFactor: 1.0, allowEmptyResults: true
            archiveArtifacts artifacts: '*.xml,*.txt', allowEmptyArchive: true
            deleteDir()
        }
    }
}
