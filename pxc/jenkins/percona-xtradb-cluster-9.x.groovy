library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/adivinho/jenkins-pipelines.git'
]) _

void buildStage(String DOCKER_OS, String STAGE_PARAM) {
    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
      sh """
          set -o xtrace
          mkdir -p test
          # GIT_REPO can be either a public (percona-xtradb-cluster) or a private (percona-xtradb-cluster-private) repository
          if echo "${GIT_REPO}" | grep -q -- '-private'; then
              IS_PRIVATE_REPO=1
          else
              IS_PRIVATE_REPO=0
          fi
          if [ \${FIPSMODE} = "YES" ]; then
              if [ \${IS_PRIVATE_REPO} = 1 ]; then
                  wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${GIT_BRANCH}
              else
                  curl -s -O \$(echo \${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/\${GIT_BRANCH}/MYSQL_VERSION
              fi
              PXC_VERSION_MINOR=\$(grep MYSQL_VERSION_MINOR MYSQL_VERSION | awk -F= '{print \$2}')
              if [ \${PXC_VERSION_MINOR} = "0" ]; then
                  PRO_BRANCH="8.0"
              elif [ \${PXC_VERSION_MINOR} = "4" ]; then
                  PRO_BRANCH="8.4"
              else
                  PRO_BRANCH="trunk"
              fi
              curl -L -H "Authorization: Bearer \${TOKEN}" \
                      -H "Accept: application/vnd.github.v3.raw" \
                      -o pxc_builder.sh \
                      "https://api.github.com/repos/percona/percona-xtradb-cluster-private-build/contents/build-ps/pxc_builder.sh?ref=\${PRO_BRANCH}"
          else
              if [ \${IS_PRIVATE_REPO} = 1 ]; then
                  wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O pxc_builder.sh \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/build-ps/pxc_builder.sh?ref=${GIT_BRANCH}
              else
                  wget \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${GIT_BRANCH}/build-ps/pxc_builder.sh -O pxc_builder.sh
              fi
          fi
          if [ \${IS_PRIVATE_REPO} = 1 ]; then
              # Private repository: clone with the token into the percona-xtradb-cluster directory expected by the builder
              sed -i "s|git clone --depth 1 --branch \\\$BRANCH \\\"\\\$REPO\\\"|git clone --depth 1 --branch \\\$BRANCH \$(echo ${GIT_REPO}| sed -re 's|github.com|${TOKEN}@github.com|') percona-xtradb-cluster|g" pxc_builder.sh
              grep "git clone" pxc_builder.sh
          fi
          pwd -P
          ls -laR
          export build_dir=\$(pwd -P)
          docker run --shm-size=16g --cap-add=SYS_NICE -u root -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
              set -o xtrace
              cd \${build_dir}
              bash -x ./pxc_builder.sh --builddir=\${build_dir}/test --install_deps=1
              if [ \${FIPSMODE} = "YES" ]; then
                  git clone --depth 1 --branch \${PRO_BRANCH} https://x-access-token:${TOKEN}@github.com/percona/percona-xtradb-cluster-private-build.git percona-xtradb-cluster-private-build
                  mv -f \${build_dir}/percona-xtradb-cluster-private-build/build-ps \${build_dir}/test/.
              fi
              SBOM_PARAM=\"\"
              if [ \"${ENABLE_SBOM}\" = \"ON\" ]; then SBOM_PARAM=\"--sbom=1\"; fi
              bash -x ./pxc_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${GIT_BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} --bin_release=${BIN_RELEASE} --enable_pgo=${ENABLE_PGO_INT} \${SBOM_PARAM} ${STAGE_PARAM}"
      """
    }
}

void cleanUpWS() {
    sh """
        sudo rm -rf ./*
    """
}

def AWS_STASH_PATH
def FAILED_BUILD_STAGES = []

pipeline {
    agent {
        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
    }
    parameters {
        choice(
             choices: [ 'Hetzner','AWS' ],
             description: 'Cloud infra for build',
             name: 'CLOUD' )
        string(
            defaultValue: 'https://github.com/percona/percona-xtradb-cluster.git',
            description: 'URL for percona-xtradb-cluster repository',
            name: 'GIT_REPO')
        string(
            defaultValue: '9.0',
            description: 'Tag/Branch for percona-xtradb-cluster repository',
            name: 'GIT_BRANCH')
        string(
            defaultValue: '1',
            description: 'RPM release value',
            name: 'RPM_RELEASE')
        string(
            defaultValue: '1',
            description: 'DEB release value',
            name: 'DEB_RELEASE')
        string(
            defaultValue: '1',
            description: 'BIN release value',
            name: 'BIN_RELEASE')
        choice(
            choices: 'pxc-97-lts\npxc-9x-innovation',
            description: 'PXC repo name',
            name: 'PXC_REPO')
        choice(
            choices: 'NO\nYES',
            description: 'Enable fipsmode',
            name: 'FIPSMODE')
        choice(
            choices: 'ON\nOFF',
            description: 'Enable SBOM generation',
            name: 'ENABLE_SBOM')
        booleanParam(
            defaultValue: true,
            description: 'Enable Profile-Guided Optimization (PGO) 3-pass build. Uncheck to skip PGO for faster iteration builds.',
            name: 'ENABLE_PGO')
        choice(
            choices: 'NO\nYES',
            description: 'Experimental packages only',
            name: 'EXPERIMENTALMODE')
        choice(
            choices: 'testing\nlaboratory\nexperimental',
            description: 'Repo component to push packages to',
            name: 'COMPONENT')
        choice(
            choices: '#releases-ci\n#releases',
            description: 'Channel for notifications',
            name: 'SLACKNOTIFY')
        string(defaultValue: 'https://github.com/percona/percona-docker', description: 'Dockerfiles source repository', name: 'REPO_DOCKER')
        string(defaultValue: 'main', description: 'Tag/Branch for the percona-docker repository', name: 'REPO_DOCKER_BRANCH')
        string(
            defaultValue: '',
            description: 'Comma-separated list of build stages to run (e.g. "Oracle Linux 9,Oracle Linux 9 ARM"). Leave empty to run all stages.',
            name: 'BUILD_STAGES')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps ()
    }
    environment {
        ENABLE_PGO_INT = "${params.ENABLE_PGO ? '1' : '0'}"
    }
    stages {
        stage('Create PXC source tarball') {
            agent {
               label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
            }
            steps {
                slackNotify("${SLACKNOTIFY}", "#00FF00", "🚀 [${JOB_NAME}]: starting build for ${GIT_BRANCH} - [${BUILD_URL}]")
                cleanUpWS()
                script {
                    if (env.FIPSMODE == 'YES') {
                        buildStage("ubuntu:jammy", "--get_sources=1 --enable_fipsmode=1")
                    } else {
                        buildStage("ubuntu:jammy", "--get_sources=1")
                    }
                }
                sh '''
                   REPO_UPLOAD_PATH=$(grep "DEST=UPLOAD" test/pxc-9x.properties | cut -d = -f 2 | sed "s:$:${BUILD_NUMBER}:")
                   AWS_STASH_PATH=$(echo ${REPO_UPLOAD_PATH} | sed  "s:UPLOAD/experimental/::")
                   echo ${REPO_UPLOAD_PATH} > uploadPath
                   echo ${AWS_STASH_PATH} > awsUploadPath
                   cat test/pxc-9x.properties
                   cat uploadPath
                   cat awsUploadPath
                '''
                script {
                    AWS_STASH_PATH = sh(returnStdout: true, script: "cat awsUploadPath").trim()
                }
                stash includes: 'test/pxc-9x.properties', name: 'pxc-9x.properties'
                stash includes: 'uploadPath', name: 'uploadPath'
                pushArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                uploadTarballfromAWS(params.CLOUD, "source_tarball/", AWS_STASH_PATH, 'source')
            }
        }
        stage('Build PXC generic source packages') {
            parallel {
                stage('Build PXC generic source rpm') {
                    agent {
                        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
                    }
                    steps {
                        cleanUpWS()
                        unstash 'pxc-9x.properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("centos:8", "--build_src_rpm=1 --enable_fipsmode=1")
                            } else {
                                buildStage("centos:8", "--build_src_rpm=1")
                            }
                        }
                        stash includes: 'test/pxc-9x.properties', name: 'pxc-9x.properties'
                        pushArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                        uploadRPMfromAWS(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    }
                }
                stage('Build PXC generic source deb') {
                    agent {
                        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
                    }
                    steps {
                        cleanUpWS()
                        unstash 'pxc-9x.properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("ubuntu:jammy", "--build_source_deb=1 --enable_fipsmode=1")
                            } else {
                                buildStage("ubuntu:jammy", "--build_source_deb=1")
                            }
                        }
                        sh '''
                            if [ -z "$(find test -name "*.dsc" 2>/dev/null)" ]; then
                                echo "ERROR: No source deb packages (.dsc) were produced"
                                exit 1
                            fi
                        '''
                        stash includes: 'test/pxc-9x.properties', name: 'pxc-9x.properties'
                        pushArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                        uploadDEBfromAWS(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                    }
                }
            }  //parallel
        } // stage
        stage('Build PXC RPMs/DEBs/Binary tarballs') {
            steps {
                // A failed platform build marks its stage red and the job UNSTABLE,
                // but the other platforms finish and the pipeline continues.
                catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE', message: 'One or more PXC package builds failed') {
                    script {
                        FAILED_BUILD_STAGES = pxc9xBuildMatrix(
                            cloud:            params.CLOUD,
                            awsStashPath:     AWS_STASH_PATH,
                            fipsMode:         env.FIPSMODE,
                            experimentalMode: env.EXPERIMENTALMODE,
                            git_repo:         env.GIT_REPO,
                            onlyStages:       params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                        )
                    }
                }
            }
        }

        stage('Sign packages') {
            steps {
                script {
                    def rpmStages = [
                        'Centos 8', 'Centos 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
                        'Oracle Linux 10', 'Oracle Linux 10 ARM', 'Amazon Linux 2023', 'Amazon Linux 2023 ARM',
                        'Centos 8 tarball', 'Oracle Linux 9 tarball'
                    ]
                    def debStages = [
                        'Ubuntu Jammy(22.04)', 'Ubuntu Jammy(22.04) ARM',
                        'Ubuntu Noble(24.04)', 'Ubuntu Noble(24.04) ARM',
                        'Ubuntu Resolute(26.04)', 'Ubuntu Resolute(26.04) ARM',
                        'Debian Bookworm(12)', 'Debian Bookworm(12) ARM',
                        'Debian Trixie(13)', 'Debian Trixie(13) ARM',
                        'Ubuntu Jammy(22.04) tarball', 'Ubuntu Noble(24.04) tarball'
                    ]
                    def requestedStages = params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() } : []
                    if (env.EXPERIMENTALMODE == 'NO' && (!requestedStages || requestedStages.any { rpmStages.contains(it) })) {
                        signRPM()
                    }
                    if (!requestedStages || requestedStages.any { debStages.contains(it) }) {
                        signDEB()
                    }
                }
            }
        }
        stage('Push to public repository') {
            steps {
                script {
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
                        sh """
                            if echo "${GIT_REPO}" | grep -q -- '-private'; then
                                wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${GIT_BRANCH}
                            else
                                curl -s \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${GIT_BRANCH}/MYSQL_VERSION -o MYSQL_VERSION
                            fi
                        """
                    }
                    PXC_VERSION_MINOR = sh(returnStdout: true, script: ''' cat MYSQL_VERSION | grep MYSQL_VERSION_MINOR | awk -F= '{print $2}' ''').trim()
                    if ("${PXC_VERSION_MINOR}" == "0") {
                    // sync packages
                        if (env.FIPSMODE == 'YES') {
                            sync2PrivateProdAutoBuild(params.CLOUD, "pxc-90-pro", COMPONENT)
                        } else {
                            sync2ProdAutoBuild(params.CLOUD, "pxc-90", COMPONENT)
                        }
                    } else {
                        if (env.FIPSMODE == 'YES') {
                            if ("${PXC_VERSION_MINOR}" == "7") {
                                sync2PrivateProdAutoBuild(params.CLOUD, "pxc-97-pro", COMPONENT)
                            } else {
                                sync2PrivateProdAutoBuild(params.CLOUD, "pxc-9x-innovation-pro", COMPONENT)
                            }
                        } else {
                            if ("${PXC_VERSION_MINOR}" == "7") {
                                sync2ProdAutoBuild(params.CLOUD, "pxc-97-lts", COMPONENT)
                            } else {
                                sync2ProdAutoBuild(params.CLOUD, "pxc-9x-innovation", COMPONENT)
                            }
                        }
                    }
                }
            }
        }
        stage('Push Tarballs to TESTING download area') {
            when {
                expression { !params.BUILD_STAGES || params.BUILD_STAGES.split(',').any { it.trim().toLowerCase().contains('tarball') } }
            }
            steps {
                script {
                    try {
                        // Tarballs built in FIPS mode or from a private repository (e.g. percona-xtradb-cluster-private)
                        // go to the gated (private) TESTING area
                        if (env.FIPSMODE == 'YES' || params.GIT_REPO.contains('-private')) {
                            uploadTarballToDownloadsTesting(params.CLOUD, "pxc-gated", "${GIT_BRANCH}")
                        } else {
                            uploadTarballToDownloadsTesting(params.CLOUD, "pxc", "${GIT_BRANCH}")
                        }
                    }
                    catch (err) {
                        echo "Caught: ${err}"
                        currentBuild.result = 'UNSTABLE'
                    }
                }
            }
        }
        stage('Build docker containers') {
            when {
                expression { env.FIPSMODE != 'YES' }
            }
            agent {
                label 'launcher-x64'
            }
            steps {
                sleep time: 20, unit: 'MINUTES'
                script {
                    build job: 'hetzner-pxc8.0-docker-build',
                          parameters: [
                              string(name: 'CLOUD', value: 'Hetzner'),
                              string(name: 'ORGANIZATION', value: 'perconalab'),
                              string(name: 'REPO_DOCKER', value: "${REPO_DOCKER}"),
                              string(name: 'REPO_DOCKER_BRANCH', value: "${REPO_DOCKER_BRANCH}"),
                              string(name: 'GIT_REPO', value: "${GIT_REPO}"),
                              string(name: 'GIT_BRANCH', value: "${GIT_BRANCH}"),
                              string(name: 'RPM_RELEASE', value: "${RPM_RELEASE}"),
                              string(name: 'COMPONENT', value: "${COMPONENT}")
                          ],
                          wait: false
                }
            }
        }
    }
    post {
        success {
            script {
                if (env.FIPSMODE == 'YES') {
                    slackNotify("${SLACKNOTIFY}", "#00FF00", "✅ 🔒 [${JOB_NAME}]: PRO build has been finished successfully for ${GIT_BRANCH} - [${BUILD_URL}]")
                } else {
                    slackNotify("${SLACKNOTIFY}", "#00FF00", "✅ [${JOB_NAME}]: build has been finished successfully for ${GIT_BRANCH} - [${BUILD_URL}]")
                }
            }
            deleteDir()
        }
        unstable {
            script {
                def failedList = FAILED_BUILD_STAGES ? FAILED_BUILD_STAGES.join(', ') : 'none (see build log)'
                if (env.FIPSMODE == 'YES') {
                    slackNotify("${SLACKNOTIFY}", "#FFA500", "⚠️ 🔒 [${JOB_NAME}]: PRO build has been finished with failures for ${GIT_BRANCH}. Failed stages: ${failedList} - [${BUILD_URL}]")
                } else {
                    slackNotify("${SLACKNOTIFY}", "#FFA500", "⚠️ [${JOB_NAME}]: build has been finished with failures for ${GIT_BRANCH}. Failed stages: ${failedList} - [${BUILD_URL}]")
                }
            }
            deleteDir()
        }
        failure {
            script {
                if (env.FIPSMODE == 'YES') {
                    slackNotify("${SLACKNOTIFY}", "#FF0000", "❌ 🔒 [${JOB_NAME}]: PRO build failed for ${GIT_BRANCH} - [${BUILD_URL}]")
                } else {
                    slackNotify("${SLACKNOTIFY}", "#FF0000", "❌ [${JOB_NAME}]: build failed for ${GIT_BRANCH} - [${BUILD_URL}]")
                }
            }
            deleteDir()
        }
        always {
            sh '''
                sudo rm -rf ./*
            '''
            script {
                if (env.FIPSMODE == 'YES') {
                    currentBuild.description = "PRO -> Built on ${GIT_BRANCH} - packages [${COMPONENT}/${AWS_STASH_PATH}]"
                } else {
                    currentBuild.description = "Built on ${GIT_BRANCH} - packages [${COMPONENT}/${AWS_STASH_PATH}]"
                }
            }
            deleteDir()
        }
    }
}
