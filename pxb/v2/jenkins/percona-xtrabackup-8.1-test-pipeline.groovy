// Worker labels: x86_64 is docker-x64 on Hetzner and docker-32gb on AWS.
// aarch64 is docker-32gb-aarch64 on AWS for both CLOUD values. MICRO_LABEL (small orchestrator
// worker) is always x86_64; it just drives the build, the actual docker run
// happens on LABEL.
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
        choice(
            choices: 'innodb80\nxtradb80',
            description: 'MySQL version for QA run',
            name: 'XTRABACKUP_TARGET')
        string(
            defaultValue: '8.4.11',
            description: 'Version of MySQL InnoDB80 which will be used for bootstrap.sh script',
            name: 'INNODB80_VERSION')
        string(
            defaultValue: '8.4.11-11',
            description: 'Version of Percona XtraDB80 which will be used for bootstrap.sh script',
            name: 'XTRADB80_VERSION')
        string(
            defaultValue: '',
            description: './run.sh options, for options like: -j N Run tests in N parallel processes, -T seconds, -x options  Extra options to pass to xtrabackup',
            name: 'XBTR_ARGS')
        string(
            defaultValue: '',
            description: 'Pass an URL for downloading bootstrap.sh, If empty will use from repository you specified in PXB24_REPO',
            name: 'BOOTSTRAP_URL')
        string(
            defaultValue: '',
            description: 'URL of a Percona Server tarball with one top directory, for example the binary.tar.gz of a percona-server pipeline-parallel-mtr build. The xtradb target uses it in place of the bootstrap.sh download, the innodb target keeps bootstrap.sh. DOCKER_OS must match the OS of that build',
            name: 'SERVER_TARBALL_URL')
        text(
            defaultValue: '',
            description: 'Percona Server tarballs for the xtradb target, one line per OS and build type as DOCKER_OS CMAKE_BUILD_TYPE URL, for example ubuntu:noble Debug https://.../binary.tar.gz. A line for aarch64 is DOCKER_OS CMAKE_BUILD_TYPE aarch64 URL. Each URL is the binary.tar.gz of a percona-server pipeline-parallel-mtr build of that OS, build type and architecture. The asan runs use the oraclelinux:9 lines. An xtradb run with no line for its OS, build type and architecture fails. The innodb target keeps bootstrap.sh. A set SERVER_TARBALL_URL wins over this list',
            name: 'SERVER_TARBALL_URLS')
        booleanParam(
            defaultValue: false,
            description: 'Starts Microsoft Azurite emulator and tests xbcloud against it',
            name: 'WITH_AZURITE')
        booleanParam(
            name: 'WITH_XBCLOUD_TESTS',
            defaultValue: true,
            description: 'Run xbcloud tests')
        booleanParam(
            name: 'WITH_VAULT_TESTS',
            defaultValue: true,
            description: 'Run vault tests')
        booleanParam(
            name: 'WITH_KMIP_TESTS',
            defaultValue: true,
            description: 'Run kmip tests')
        booleanParam(
            name: 'WITH_KEYCLOAK_TESTS',
            defaultValue: true,
            description: 'Run OIDC tests against a Keycloak container (xtradb targets only)')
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
        timeout(time: 10, unit: 'HOURS')
        buildDiscarder(logRotator(numToKeepStr: '200', artifactNumToKeepStr: '200'))
    }
    stages {
        stage('Test') {
            agent { label LABEL }
            steps {
                timeout(time: 240, unit: 'MINUTES')  {
                    script {
                        currentBuild.displayName = "${BUILD_NUMBER} ${CMAKE_BUILD_TYPE}/${DOCKER_OS}"
                    }
                    sh 'echo Prepare: \$(date -u "+%s")'
                    checkout scm
                    sh '''#!/bin/bash
                        # sudo is needed for better node recovery after compilation failure
                        # if building failed on compilation stage directory will have files owned by docker user
                        sudo git reset --hard
                        sudo git clean -xdf
                        cd pxb/v2
                        rm -rf sources/results
                        sudo git -C sources reset --hard || :
                        sudo git -C sources clean -xdf   || :
                        '''
                    copyArtifacts filter: 'COMPILE_BUILD_TAG', projectName: 'percona-xtrabackup-8.1-compile-param', selector: specific("${USE_BINARIES_FROM_BUILD_ID}")
                    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: '24e68886-c552-4033-8503-ed85bbaa31f3', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                        sh '''#!/bin/bash
                            for file in $(find . -name "COMPILE_BUILD_TAG"); do
                                COMPILE_BUILD_TAG_VAR+=" $(cat $file)"
                            done

                            for tarball in $(echo $COMPILE_BUILD_TAG_VAR); do
                                if [[ $CMAKE_BUILD_TYPE == "Debug" ]] && [[ ${DOCKER_OS} != "asan" ]]; then
                                    TARBALL=$(aws s3 ls pxb-build-cache/$tarball/ | grep ${ARCH}-${DOCKER_OS//:/-}-debug | awk {'print $4'})
                                    if [[ ! -z $TARBALL ]]; then
                                        break
                                    fi
                                elif [[ $CMAKE_BUILD_TYPE == "RelWithDebInfo" ]] && [[ ${DOCKER_OS} != "asan" ]]; then
                                    TARBALL+=$(aws s3 ls pxb-build-cache/$tarball/ | grep ${ARCH}-${DOCKER_OS//:/-}.tar.gz | awk {'print $4'})
                                    if [[ ! -z $TARBALL ]]; then
                                        break
                                    fi
                                elif [[ $CMAKE_BUILD_TYPE == "Debug" ]] && [[ ${DOCKER_OS} == "asan" ]]; then
                                    TARBALL+=$(aws s3 ls pxb-build-cache/$tarball/ | grep ${ARCH}-${DOCKER_OS//:/-}-asan-debug | awk {'print $4'})
                                    if [[ ! -z $TARBALL ]]; then
                                        break
                                    fi
                                elif [[ $CMAKE_BUILD_TYPE == "RelWithDebInfo" ]] && [[ ${DOCKER_OS} == "asan" ]]; then
                                    TARBALL+=$(aws s3 ls pxb-build-cache/$tarball/ | grep ${ARCH}-${DOCKER_OS//:/-}-asan | awk {'print $4'})
                                    if [[ ! -z $TARBALL ]]; then
                                        break
                                    fi
                                fi
                            done
                            PATH_TO_TARBALL=$tarball

                            cd pxb/v2

                            until aws s3 cp --no-progress s3://pxb-build-cache/$PATH_TO_TARBALL/$TARBALL ./sources/results/binary.tar.gz; do
                                sleep 5
                            done
                            aws ecr-public get-login-password --region us-east-1 | docker login -u AWS --password-stdin public.ecr.aws/e7j3v3n0
                            echo Test: \$(date -u "+%s")
                            sg docker -c "
                                if [ \$(docker ps -q | wc -l) -ne 0 ]; then
                                    docker ps -q | xargs docker stop --time 1 || :
                                    docker rm --force azurite || :
                                fi
                                ulimit -a
                                ./docker/run-test ${DOCKER_OS} ${ARCH}
                            "
                            echo Archive test: \$(date -u "+%s")
                            gzip sources/results/* || true
                            if [[ -d sources/results/results/ ]]; then
                                tar -zcvf results.tar.gz sources/results/results/
                                mv results.tar.gz sources/results/
                            fi
                            # The results are published only when the tested build is
                            S3_ACL=""
                            if [[ $(curl -q -s -o /dev/null -I -w '%{http_code}' "https://pxb-build-cache.s3.amazonaws.com/$PATH_TO_TARBALL/$TARBALL") == 200 ]]; then
                                S3_ACL="--acl public-read"
                            fi
                            until aws s3 sync --no-progress ${S3_ACL} --exclude 'binary.tar.gz' ./sources/results/ s3://pxb-build-cache/${BUILD_TAG}/; do
                                sleep 5
                            done
                        '''
                    }
                }
            }
        }
        stage('Archive Test Results') {
            agent { label MICRO_LABEL }
            steps {
                retry(3) {
                deleteDir()
                withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: '24e68886-c552-4033-8503-ed85bbaa31f3', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                    sh '''
                        aws s3 cp --no-progress s3://pxb-build-cache/${BUILD_TAG}/xbtr.output.gz ./ || true
                        aws s3 cp --no-progress s3://pxb-build-cache/${BUILD_TAG}/junit.xml.gz ./ || true
                        # Older run.sh versions write test_results.subunit, current ones write junit.xml
                        if aws s3 ls s3://pxb-build-cache/${BUILD_TAG}/test_results.subunit.gz > /dev/null; then
                            aws s3 cp --no-progress s3://pxb-build-cache/${BUILD_TAG}/test_results.subunit.gz ./
                            gunzip < test_results.subunit.gz > test_results.subunit
                        fi
                        aws s3 cp --no-progress s3://pxb-build-cache/${BUILD_TAG}/results.tar.gz ./ || true
                        gunzip < xbtr.output.gz > xbtr.output || true
                        gunzip < junit.xml.gz > junit.xml || true
                    '''
                }
                archiveArtifacts allowEmptyArchive: true, followSymlinks: false, onlyIfSuccessful: true, artifacts: 'xbtr.output,junit.xml,test_results.subunit,results.tar.gz'
                step([$class: 'JUnitResultArchiver', testResults: 'junit.xml', healthScaleFactor: 1.0])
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
