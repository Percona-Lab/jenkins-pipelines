// Worker labels: x86_64 is docker-x64 on Hetzner and docker-32gb on AWS.
// aarch64 is docker-32gb-aarch64 on AWS for both CLOUD values. MICRO_LABEL (small orchestrator
// worker) is always x86_64; it just drives the build, the actual docker build
// + test happen on LABEL.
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
            description: 'URL to PXB repository',
            name: 'GIT_REPO',
            trim: true)
        string(
            defaultValue: 'trunk',
            description: 'Tag/Branch for PXB repository',
            name: 'BRANCH',
            trim: true)
        choice(
            choices: 'oraclelinux:9\nubuntu:jammy\nubuntu:noble\ndebian:bookworm\ndebian:trixie\namazonlinux:2023',
            description: 'OS version for compilation and testing',
            name: 'DOCKER_OS')
        choice(
            choices: 'x86_64\naarch64',
            description: 'CPU architecture; selects the pxc-build image variant and the worker label.',
            name: 'ARCH')
        choice(
            choices: 'both\ninnodb9x\nxtradb9x',
            description: 'MySQL server flavour for QA run (both runs innodb9x then xtradb9x)',
            name: 'XTRABACKUP_TARGET')
        string(
            defaultValue: '9.7.2',
            description: 'Version of MySQL InnoDB which will be used for bootstrap.sh script',
            name: 'INNODB9X_VERSION')
        string(
            defaultValue: '9.7.2-2',
            description: 'Version of Percona XtraDB which will be used for bootstrap.sh script',
            name: 'XTRADB9X_VERSION')
        string(
            defaultValue: '',
            description: 'Pass an URL for downloading bootstrap.sh, If empty will use from repository you specified',
            name: 'BOOTSTRAP_URL')
        string(
            defaultValue: '',
            description: 'URL of a Percona Server tarball with one top directory, for example the binary.tar.gz of a percona-server pipeline-parallel-mtr build. The xtradb target uses it in place of the bootstrap.sh download, the innodb target keeps bootstrap.sh. DOCKER_OS must match the OS of that build',
            name: 'SERVER_TARBALL_URL')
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
        string(
            defaultValue: '-j 2',
            description: './run.sh options, for options like: -j N Run tests in N parallel processes, -T seconds, -x options  Extra options to pass to xtrabackup',
            name: 'XBTR_ARGS')
        booleanParam(
            defaultValue: false,
            description: 'Starts Microsoft Azurite emulator and tests xbcloud against it',
            name: 'WITH_AZURITE')
        booleanParam(
            name: 'WITH_XBCLOUD_TESTS',
            defaultValue: false,
            description: 'Run xbcloud tests')
        booleanParam(
            name: 'WITH_VAULT_TESTS',
            defaultValue: false,
            description: 'Run vault tests')
        booleanParam(
            name: 'WITH_KMIP_TESTS',
            defaultValue: false,
            description: 'Run kmip tests')
        booleanParam(
            name: 'WITH_KEYCLOAK_TESTS',
            defaultValue: false,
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
        timeout(time: 6, unit: 'DAYS')
        buildDiscarder(logRotator(numToKeepStr: '200', artifactNumToKeepStr: '200'))
    }
    stages {
        stage('Build PXB 9.x') {
            agent { label LABEL }
            steps {
                timeout(time: 60, unit: 'MINUTES') {
                    script {
                        currentBuild.displayName = "${BUILD_NUMBER} ${CMAKE_BUILD_TYPE}/${DOCKER_OS}"
                    }
                    sh 'echo Prepare: \$(date -u "+%s")'
                    echo 'Checking Percona XtraBackup branch version'
                    script {
                        def downloadVersion = '''#!/bin/bash
                            RAW_VERSION_LINK=$(echo ${GIT_REPO%.git} | sed -e "s:github.com:raw.githubusercontent.com:g")
                            XB_VERSION_LINK="${RAW_VERSION_LINK}/${BRANCH}/XB_VERSION"
                            AUTH=()
                            # The token is sent to GitHub only
                            if [[ -n "${GITHUB_TOKEN}" && "${XB_VERSION_LINK}" == https://raw.githubusercontent.com/* ]]; then
                                AUTH=(-H "Authorization: token ${GITHUB_TOKEN}")
                            fi
                            curl -fsS "${AUTH[@]}" "${XB_VERSION_LINK}" --output "${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}"
                        '''
                        // A private repository cannot be read anonymously: retry with a token
                        if (sh(returnStatus: true, script: downloadVersion) != 0) {
                            withCredentials([string(credentialsId: 'JNKPercona', variable: 'GITHUB_TOKEN')]) {
                                sh downloadVersion
                            }
                        }
                    }
                    sh '''#!/bin/bash
                        MY_BRANCH_BASE_MAJOR=9
                        source ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                        if [[ ${XB_VERSION_MAJOR} -lt ${MY_BRANCH_BASE_MAJOR} ]]; then
                            echo "Are you trying to build wrong branch?"
                            echo "You are trying to build ${XB_VERSION_MAJOR}.${XB_VERSION_MINOR} instead of ${MY_BRANCH_BASE_MAJOR}.x!"
                            rm -f ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                            exit 1
                        fi
                        rm -f ${WORKSPACE}/XB_VERSION-${BUILD_NUMBER}
                    '''
                    checkout scm
                    script {
                        def checkoutSources = '''#!/bin/bash
                            sudo git reset --hard
                            sudo git clean -xdf
                            cd pxb/v2
                            sudo rm -rf sources
                            ./local/checkout
                        '''
                        // A private repository cannot be cloned anonymously: use a token
                        if (sh(returnStatus: true, script: './pxb/v2/local/repo-is-public "${GIT_REPO}"') == 0) {
                            sh checkoutSources
                        } else {
                            withCredentials([string(credentialsId: 'JNKPercona', variable: 'GITHUB_TOKEN')]) {
                                sh checkoutSources
                            }
                        }
                    }
                    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: '24e68886-c552-4033-8503-ed85bbaa31f3', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                        sh '''#!/bin/bash
                            cd pxb/v2
                            # The results of a private repository are not published
                            S3_ACL="--acl public-read"
                            ./local/repo-is-public "${GIT_REPO}" || S3_ACL=""

                            aws ecr-public get-login-password --region us-east-1 | docker login -u AWS --password-stdin public.ecr.aws/e7j3v3n0
                            echo Build: \$(date -u "+%s")
                            sg docker -c "
                                if [ \$(docker ps -q | wc -l) -ne 0 ]; then
                                    docker ps -q | xargs docker stop --time 1 || :
                                fi
                                ./docker/run-build ${DOCKER_OS} ${ARCH}
                            " 2>&1 | tee build.log

                            if [[ -f \$(ls sources/results/*.tar.gz | head -1) ]]; then
                                until aws s3 cp --no-progress ${S3_ACL} sources/results/*.tar.gz s3://pxb-build-cache/${BUILD_TAG}/pxb9x.tar.gz; do
                                    sleep 5
                                done
                            else
                                echo cannot find compiled archive
                                exit 1
                            fi
                        '''
                    }
                }
            }
        }
        stage('Test PXB 9.x') {
            agent { label LABEL }
            steps {
                timeout(time: 480, unit: 'MINUTES') {
                    checkout scm
                    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: '24e68886-c552-4033-8503-ed85bbaa31f3', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                        sh '''#!/bin/bash
                            sudo git reset --hard
                            sudo git clean -xdf
                            cd pxb/v2
                            sudo rm -rf sources/results
                            mkdir -p sources/results

                            until aws s3 cp --no-progress s3://pxb-build-cache/${BUILD_TAG}/pxb9x.tar.gz ./sources/results/binary.tar.gz; do
                                sleep 5
                            done

                            aws ecr-public get-login-password --region us-east-1 | docker login -u AWS --password-stdin public.ecr.aws/e7j3v3n0

                            run_test_for_target() {
                                local target=$1
                                echo "Testing target: ${target} at $(date -u '+%s')"
                                export XTRABACKUP_TARGET="${target}"
                                sg docker -c "
                                    if [ \$(docker ps -q | wc -l) -ne 0 ]; then
                                        docker ps -q | xargs docker stop --time 1 || :
                                        docker rm --force azurite || :
                                    fi
                                    ulimit -a
                                    ./docker/run-test ${DOCKER_OS} ${ARCH}
                                "
                            }

                            if [[ "${XTRABACKUP_TARGET}" == "both" ]]; then
                                run_test_for_target innodb9x
                                run_test_for_target xtradb9x
                            else
                                run_test_for_target "${XTRABACKUP_TARGET}"
                            fi

                            echo Archive test: \$(date -u "+%s")
                            gzip sources/results/* || true
                            if [[ -d sources/results/results/ ]]; then
                                tar -zcvf results.tar.gz sources/results/results/
                                mv results.tar.gz sources/results/
                            fi
                        '''
                    }
                }
            }
            post {
                always {
                    sh '''
                        cd pxb/v2
                        if [[ -f sources/results/junit.xml.gz ]]; then
                            gunzip < sources/results/junit.xml.gz > ${WORKSPACE}/junit.xml || true
                        elif [[ -f sources/results/junit.xml ]]; then
                            cp sources/results/junit.xml ${WORKSPACE}/junit.xml || true
                        fi
                    '''
                    step([$class: 'JUnitResultArchiver', testResults: 'junit.xml', healthScaleFactor: 1.0])
                    archiveArtifacts allowEmptyArchive: true, artifacts: 'junit.xml'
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
