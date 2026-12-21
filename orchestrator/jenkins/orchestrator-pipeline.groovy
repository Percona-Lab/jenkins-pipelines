import groovy.transform.Field

@Field String LABEL = 'docker-32gb'
@Field String MICRO_LABEL = 'micro-amazon'

void checkoutProduct(String kind) {
    deleteDir()
    def scripts = checkout scm
    def branch = params.JENKINS_SCRIPTS_BRANCH
    if (scripts.GIT_URL != params.JENKINS_SCRIPTS_REPO ||
        !(scripts.GIT_BRANCH in [branch, "origin/${branch}".toString(), "refs/heads/${branch}".toString()])) {
        error 'The pipeline source differs from the requested scripts repository or branch'
    }
    if (!scripts.GIT_COMMIT || (env.SCRIPTS_SHA && env.SCRIPTS_SHA != scripts.GIT_COMMIT)) {
        error 'The scripts revision is missing or changed between checkouts'
    }
    env.SCRIPTS_SHA = scripts.GIT_COMMIT
    // The token is bound only while the product is cloned. Tests never see it.
    withCredentials([string(credentialsId: 'JNKPercona', variable: 'JNKPercona_token')]) {
        sh "./orchestrator/local/checkout ${kind}"
    }
    archiveArtifacts artifacts: "checkout-proof/${kind}.json", followSymlinks: false
}

if (params.CLOUD == 'Hetzner') {
    LABEL = 'docker-x64'
    MICRO_LABEL = 'launcher-x64'
} else if (params.CLOUD == 'AWS') {
    LABEL = 'docker-32gb'
    MICRO_LABEL = 'micro-amazon'
} else {
    // by default fallback to AWS
    LABEL = 'docker-32gb'
    MICRO_LABEL = 'micro-amazon'
}

pipeline {
    agent { label MICRO_LABEL }
    options {
        skipDefaultCheckout()
        skipStagesAfterUnstable()
        timeout(time: 6, unit: 'DAYS')
        buildDiscarder(logRotator(numToKeepStr: '200', artifactNumToKeepStr: '200'))
    }
    stages {
        stage('Integration Tests') {
            agent { label LABEL }
            steps {
                checkoutProduct('integration')
                sh './orchestrator/local/run-integration-tests'
                script {
                    def result = readFile('integration-tests.result').trim()
                    echo "INTEGRATION_TESTS_RESULT: ${result}"
                    if (result == 'UNSTABLE') {
                        unstable('integration tests were unstable')
                    } else if (result != 'SUCCESS') {
                        error 'integration tests failed'
                    }
                }
            }
        }

        stage('System Tests') {
            agent { label LABEL }
            steps {
                checkoutProduct('system')
                sh './orchestrator/local/run-system-tests'
                script {
                    def result = readFile('system-tests.result').trim()
                    echo "SYSTEM_TESTS_RESULT: ${result}"
                    if (result == 'UNSTABLE') {
                        unstable('system tests were unstable')
                    } else if (result != 'SUCCESS') {
                        error 'system tests failed'
                    }
                }
            }
        }
    }
}
