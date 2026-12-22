library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

pipeline {
    agent {
        label 'docker-x64-min'
    }
    parameters {
        string(
            defaultValue: 'https://github.com/percona/orchestrator.git',
            description: 'URL for orchestrator repository',
            name: 'GIT_REPO')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps ()
    }
    stages {
        stage('Get release tags') {
            steps {
                withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: 'AWS_STASH', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                    sh """
                        # Latest release tag in the vX.Y.Z-N (or vX.Y.Z-N.M) format, e.g. v3.2.6-26.1
                        get_latest_tag() {
                            git ls-remote --tags ${GIT_REPO} 'v*' \
                                | grep -v '\\^{}' \
                                | grep -E 'refs/tags/v[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+(\\.[0-9]+)*\$' \
                                | sort -V -k2 | tail -1
                        }

                        EC=0
                        aws s3 ls s3://percona-jenkins-artifactory/orchestrator/tag_commit_id.properties || EC=\$?

                        if [ \${EC} = 1 ]; then
                          LATEST_RELEASE_TAG=\$(get_latest_tag)
                          TAG_NAME=\$(echo \${LATEST_RELEASE_TAG} | cut -d "/" -f 3)
                          COMMIT_ID=\$(echo \${LATEST_RELEASE_TAG} | cut -d " " -f 1)

                          echo "TAG_NAME=\${TAG_NAME}" > tag_commit_id.properties
                          echo "COMMIT_ID=\${COMMIT_ID}" >> tag_commit_id.properties

                          aws s3 cp ./tag_commit_id.properties s3://percona-jenkins-artifactory/orchestrator/
                          echo "START_NEW_BUILD=NO" > startBuild
                        else
                          aws s3 cp s3://percona-jenkins-artifactory/orchestrator/tag_commit_id.properties .
                          . ./tag_commit_id.properties

                          LATEST_RELEASE_TAG=\$(get_latest_tag)
                          LATEST_TAG_NAME=\$(echo \${LATEST_RELEASE_TAG} | cut -d "/" -f 3)
                          LATEST_COMMIT_ID=\$(echo \${LATEST_RELEASE_TAG} | cut -d " " -f 1)

                          if [ -z "\${LATEST_TAG_NAME}" ]; then
                            echo "ERROR: no release tags were found in ${GIT_REPO}"
                            exit 1
                          fi

                          if [ "x\${COMMIT_ID}" != "x\${LATEST_COMMIT_ID}" ] || [ "x\${TAG_NAME}" != "x\${LATEST_TAG_NAME}" ]; then
                            echo "START_NEW_BUILD=YES" > startBuild
                          else
                            echo "START_NEW_BUILD=NO" > startBuild
                          fi

                          echo "TAG_NAME=\${LATEST_TAG_NAME}" > tag_commit_id.properties
                          echo "COMMIT_ID=\${LATEST_COMMIT_ID}" >> tag_commit_id.properties
                          aws s3 cp ./tag_commit_id.properties s3://percona-jenkins-artifactory/orchestrator/
                        fi
                    """
                }
                script {
                    START_NEW_BUILD = sh(returnStdout: true, script: ". ./startBuild; echo \${START_NEW_BUILD}").trim()
                    TAG_NAME = sh(returnStdout: true, script: ". ./tag_commit_id.properties; echo \${TAG_NAME}").trim()
                    COMMIT_ID = sh(returnStdout: true, script: ". ./tag_commit_id.properties; echo \${COMMIT_ID}").trim()
                    // v3.2.6-26.1 -> VERSION=3.2.6, RELEASE=26.1
                    VERSION = sh(returnStdout: true, script: ". ./tag_commit_id.properties; echo \${TAG_NAME} | sed 's/^v//' | cut -d - -f 1").trim()
                    RELEASE = sh(returnStdout: true, script: ". ./tag_commit_id.properties; echo \${TAG_NAME} | cut -d - -f 2").trim()
                }
            }
        }
        stage('Build needed') {
            when {
                expression { START_NEW_BUILD == 'YES' }
            }
            steps {
                sh """
                    echo ${START_NEW_BUILD}: build required
                """
                slackNotify("#releases-ci", "#00FF00", "🔔 [${JOB_NAME}]: new release tag ${TAG_NAME}[commit id: ${COMMIT_ID}] was detected, build will be started soon")
                build job: 'hetzner-orchestrator-RELEASE', parameters: [
                    string(name: 'CLOUD', value: 'Hetzner'),
                    string(name: 'BRANCH', value: TAG_NAME),
                    string(name: 'VERSION', value: VERSION),
                    string(name: 'RPM_RELEASE', value: RELEASE),
                    string(name: 'DEB_RELEASE', value: RELEASE),
                    string(name: 'COMPONENT', value: 'testing')
                ]
            }
        }
        stage('Build skipped') {
            when {
                expression { START_NEW_BUILD == 'NO' }
            }
            steps {
                sh """
                    echo ${START_NEW_BUILD} build required
                """
            }
        }
    }
    post {
        always {
            sh '''
                sudo rm -rf ./*
            '''
            deleteDir()
        }
    }
}
