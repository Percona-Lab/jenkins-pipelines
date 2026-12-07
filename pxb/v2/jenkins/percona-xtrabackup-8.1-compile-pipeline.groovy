// Worker labels: x86_64 is docker-x64 on Hetzner and docker-32gb on AWS.
// aarch64 is docker-32gb-aarch64 on AWS for both CLOUD values. MICRO_LABEL (small orchestrator
// worker) is always x86_64; it just drives the build, the actual docker build
// runs on LABEL.
if (!(params.ARCH in ['x86_64', 'aarch64'])) {
    error("Unsupported ARCH '${params.ARCH}'; expected x86_64 or aarch64")
}

String LABEL
if (params.ARCH == 'aarch64') {
    LABEL = 'docker-32gb-aarch64'
} else {
    LABEL = (params.CLOUD == 'AWS') ? 'docker-32gb' : 'docker-x64'
}
String MICRO_LABEL = (params.CLOUD == 'AWS') ? 'micro-amazon' : 'launcher-x64'

pipeline {
    parameters {
        string(
            defaultValue: 'https://github.com/percona/percona-xtrabackup',
            description: 'URL to percona-xtrabackup repository',
            name: 'GIT_REPO',
            trim: true)
        string(
            defaultValue: 'trunk',
            description: 'Tag/Branch for percona-xtrabackup repository',
            name: 'BRANCH',
            trim: true)
        choice(
            choices: 'centos:8\noraclelinux:9\nubuntu:focal\nubuntu:jammy\nubuntu:noble\ndebian:bullseye\ndebian:bookworm\nasan',
            description: 'OS version for compilation',
            name: 'DOCKER_OS')
        choice(
            choices: 'x86_64\naarch64',
            description: 'CPU architecture; selects the pxc-build image variant and the worker label.',
            name: 'ARCH')
        choice(
            choices: 'RelWithDebInfo\nDebug',
            description: 'Type of build to produce',
            name: 'CMAKE_BUILD_TYPE')
        string(
            defaultValue: '',
            description: 'cmake options',
            name: 'CMAKE_OPTS')
        string(
            defaultValue: '',
            description: 'make options, like VERBOSE=1',
            name: 'MAKE_OPTS')
        choice(
            choices: 'Hetzner\nAWS',
            description: 'Host provider for Jenkins workers',
            name: 'CLOUD')
    }
    agent {
        label MICRO_LABEL
    }
    options {
        skipDefaultCheckout()
        skipStagesAfterUnstable()
        timeout(time: 180, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '200', artifactNumToKeepStr: '200'))
    }
    stages {
        stage('Build') {
            agent { label LABEL }
            steps {
                timeout(time: 60, unit: 'MINUTES')  {
                    script {
                        currentBuild.displayName = "${BUILD_NUMBER} ${CMAKE_BUILD_TYPE}/${DOCKER_OS}"
                    }
                    sh 'echo Prepare: \$(date -u "+%s")'
                    echo 'Checking Percona XtraBackup branch version, JEN-913 prevent wrong version run'
                    withCredentials([string(credentialsId: 'JNKPercona', variable: 'JNKPercona_token')]) {
                        sh '''#!/bin/bash
                            GIT_REPO_LINK=${GIT_REPO%.git}
                            # A private repository is read with the JNKPercona token
                            if [[ "${GIT_REPO_LINK}" =~ (post-eol|private|eol-dev) ]]; then
                                GIT_REPO_LINK=$(echo ${GIT_REPO_LINK} | sed -e "s|github|x-access-token:${JNKPercona_token}@github|")
                            fi
                            RAW_VERSION_LINK=$(echo ${GIT_REPO_LINK} | sed -e "s:github.com:raw.githubusercontent.com:g")
                            curl -fsSL ${RAW_VERSION_LINK}/${BRANCH}/XB_VERSION --output ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                        '''
                    }
                    sh '''#!/bin/bash
                        MY_BRANCH_BASE_MAJOR=8
                        MY_BRANCH_BASE_MINOR=0
                        source ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                        if ! [[ ${XB_VERSION_MAJOR}${XB_VERSION_MINOR} -gt ${MY_BRANCH_BASE_MAJOR}${MY_BRANCH_BASE_MINOR} ]] ; then
                            echo "Are you trying to build wrong branch?"
                            echo "You are trying to build ${XB_VERSION_MAJOR}.${XB_VERSION_MINOR} instead of higer than ${MY_BRANCH_BASE_MAJOR}.${MY_BRANCH_BASE_MINOR}!"
                            rm -f ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                            exit 1
                        fi
                        rm -f ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                    '''
                    checkout scm
                    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: '24e68886-c552-4033-8503-ed85bbaa31f3', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY'], string(credentialsId: 'JNKPercona', variable: 'JNKPercona_token')]) {
                        sh '''#!/bin/bash
                            # sudo is needed for better node recovery after compilation failure
                            # if building failed on compilation stage directory will have files owned by docker user
                            sudo git reset --hard
                            sudo git clean -xdf
                            cd pxb/v2
                            sudo rm -rf sources
                            ./local/checkout

                            aws ecr-public get-login-password --region us-east-1 | docker login -u AWS --password-stdin public.ecr.aws/e7j3v3n0
                            echo Build: \$(date -u "+%s")
                            sg docker -c "
                                if [ \$(docker ps -q | wc -l) -ne 0 ]; then
                                    docker ps -q | xargs docker stop --time 1 || :
                                fi
                                ./docker/run-build ${DOCKER_OS} ${ARCH}
                            " 2>&1 | tee build.log

                            echo Archive build: \$(date -u "+%s")
                            sed -i -e '
                                s^/tmp/pxb/^sources/^;
                                s^/tmp/results/^sources/^;
                            ' build.log
                            gzip build.log

                            if [[ -f build.log.gz ]]; then
                                until aws s3 cp --no-progress build.log.gz s3://pxb-build-cache/${BUILD_TAG}/build.log.gz; do
                                    sleep 5
                                done
                            fi

                            if [[ -f \$(ls sources/results/*.tar.gz | head -1) ]]; then
                                until aws s3 cp --no-progress sources/results/*.tar.gz s3://pxb-build-cache/${BUILD_TAG}/; do
                                    sleep 5
                                done
                            else
                                echo cannot find compiled archive
                                exit 1
                            fi
                            echo ${BUILD_TAG} > ${WORKSPACE}/COMPILE_BUILD_TAG
                        '''
                        archiveArtifacts artifacts: 'COMPILE_BUILD_TAG', followSymlinks: false, onlyIfSuccessful: true
                    }
                }
            }
        }
        stage('Archive Build') {
            agent { label MICRO_LABEL }
            steps {
                timeout(time: 60, unit: 'MINUTES')  {
                    retry(3) {
                        deleteDir()
                        withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: '24e68886-c552-4033-8503-ed85bbaa31f3', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                            sh '''
                                aws s3 cp --no-progress s3://pxb-build-cache/${BUILD_TAG}/build.log.gz ./build.log.gz
                                gunzip < build.log.gz > build.log
                                set +x
                                : > public_url
                                # A build of a private repository lists only the authenticated download command
                                PRESIGN=yes
                                if echo "${GIT_REPO}" | grep -Eq 'post-eol|private|eol-dev'; then
                                    PRESIGN=no
                                fi
                                for KEY in $(aws s3 ls s3://pxb-build-cache/${BUILD_TAG}/ | awk '{print $4}'); do
                                    URL="aws s3 cp s3://pxb-build-cache/${BUILD_TAG}/${KEY} ."
                                    if [ "${PRESIGN}" = yes ]; then
                                        URL=$(aws s3 presign --region us-west-2 --expires-in 604800 s3://pxb-build-cache/${BUILD_TAG}/${KEY} 2>/dev/null) || URL="aws s3 cp s3://pxb-build-cache/${BUILD_TAG}/${KEY} ."
                                    fi
                                    echo "${KEY} - ${URL}" >> public_url
                                done
                            '''
                        }
                        recordIssues enabledForFailure: true, tools: [gcc(pattern: 'build.log')]
                        archiveArtifacts 'build.log.gz,public_url'
                    }
                }
            }
        }
    }
    post {
        always {
            sh '''
                echo Finish: \$(date -u "+%s")
            '''
        }
    }
}
