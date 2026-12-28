library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

import groovy.transform.Field

void buildStage(String DOCKER_OS, String STAGE_PARAM) {
    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
      sh """
          set -o xtrace
          mkdir test
          # GIT_REPO can be either a public (percona-xtrabackup) or a private (percona-xtrabackup-private) repository
          if echo "${GIT_REPO}" | grep -q -- '-private'; then
              IS_PRIVATE_REPO=1
          else
              IS_PRIVATE_REPO=0
          fi
          if [ \${FIPSMODE} = "YES" ]; then
              if [ \${IS_PRIVATE_REPO} = 1 ]; then
                  wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${BRANCH}
              else
                  curl -s -O \$(echo \${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/\${BRANCH}/MYSQL_VERSION
              fi
              MYSQL_VERSION_MINOR=\$(grep MYSQL_VERSION_MINOR MYSQL_VERSION | awk -F= '{print \$2}')
              if [ \${MYSQL_VERSION_MINOR} = "0" ]; then
                  PRO_BRANCH="8.0"
              elif [ \${MYSQL_VERSION_MINOR} = "4" ]; then
                  PRO_BRANCH="8.4"
              else
                  PRO_BRANCH="trunk"
              fi
              curl -L -H "Authorization: Bearer \${TOKEN}" \
                      -H "Accept: application/vnd.github.v3.raw" \
                      -o percona-xtrabackup-8.0_builder.sh \
                      "https://api.github.com/repos/percona/percona-xtrabackup-private-build/contents/percona-xtrabackup-8.0_builder.sh?ref=\${PRO_BRANCH}"
          else
              if [ \${IS_PRIVATE_REPO} = 1 ]; then
                  wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O percona-xtrabackup-8.0_builder.sh \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/storage/innobase/xtrabackup/utils/percona-xtrabackup-8.0_builder.sh?ref=${BRANCH}
              else
                  wget \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/storage/innobase/xtrabackup/utils/percona-xtrabackup-8.0_builder.sh -O percona-xtrabackup-8.0_builder.sh
              fi
          fi
          if [ \${IS_PRIVATE_REPO} = 1 ]; then
              # Private repository: clone with the token into the percona-xtrabackup directory expected by the builder
              sed -i "s|git clone --depth 1 --branch \\\$BRANCH \\\"\\\$REPO\\\"|git clone --depth 1 --branch \\\$BRANCH \$(echo ${GIT_REPO}| sed -re 's|github.com|${TOKEN}@github.com|') percona-xtrabackup|g" percona-xtrabackup-8.0_builder.sh
              grep "git clone" percona-xtrabackup-8.0_builder.sh
          fi
          sed -i 's#-o "\${OS_NAME}" == "trixie"#-o "\${OS_NAME}" == "trixie" -o "\${OS_NAME}" == "resolute"#' percona-xtrabackup-8.0_builder.sh
          pwd -P
          export build_dir=\$(pwd -P)
          SBOM_PARAM=""
          if [ "${ENABLE_SBOM}" = "ON" ]; then SBOM_PARAM="--sbom=1"; fi
          docker run -u root -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
              set -o xtrace
              cd \${build_dir}
              bash -x ./percona-xtrabackup-8.0_builder.sh --builddir=\${build_dir}/test --install_deps=1
              if [ \${FIPSMODE} = "YES" ]; then
                  git clone --depth 1 --branch \${PRO_BRANCH} https://x-access-token:${TOKEN}@github.com/percona/percona-xtrabackup-private-build.git percona-xtrabackup-private-build
                  mv -f \${build_dir}/percona-xtrabackup-private-build \${build_dir}/test/.
                  ls \${build_dir}/test
              fi
              bash -x ./percona-xtrabackup-8.0_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${BRANCH} --rpm_release=${RPM_RELEASE} --deb_release=${DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}"
      """
    }
}

// BUILD_STAGES: comma-separated list of steps to run in 'Build PXB RPMs/DEBs/Binary tarballs' (empty = all)
List<String> requestedBuildStages() {
    return params.BUILD_STAGES ? params.BUILD_STAGES.split(',').collect { it.trim() }.findAll { it } : []
}

boolean shouldRunStage(String stageName) {
    def requested = requestedBuildStages()
    return !requested || requested.contains(stageName)
}

// Parallel steps of the stage 'Build PXB RPMs/DEBs/Binary tarballs'.
// They are created here, outside of the declarative pipeline block, to keep that block
// below the JVM method size limit ("Method too large").
def buildPxbPackagesStages(String AWS_STASH_PATH) {
    def stagesMap = [:]

    stagesMap['Oracle Linux 8'] = {
        stage('Oracle Linux 8') {
            if (!shouldRunStage('Oracle Linux 8')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    buildStage("oraclelinux:8", "--build_rpm=1")

                    if (env.EXPERIMENTALMODE == 'NO') {
                        pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                        uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    }
                }
            }
        }
    }

    stagesMap['Oracle Linux 8 ARM'] = {
        stage('Oracle Linux 8 ARM') {
            if (!shouldRunStage('Oracle Linux 8 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    buildStage("oraclelinux:8", "--build_rpm=1")

                    if (env.EXPERIMENTALMODE == 'NO') {
                        pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                        uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    }
                }
            }
        }
    }

    stagesMap['Oracle Linux 9'] = {
        stage('Oracle Linux 9') {
            if (!shouldRunStage('Oracle Linux 9')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:9", "--build_rpm=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:9", "--build_rpm=1")
                }

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Oracle Linux 9 ARM'] = {
        stage('Oracle Linux 9 ARM') {
            if (!shouldRunStage('Oracle Linux 9 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:9", "--build_rpm=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:9", "--build_rpm=1")
                }

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Amazon Linux 2023'] = {
        stage('Amazon Linux 2023') {
            if (!shouldRunStage('Amazon Linux 2023')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                buildStage("amazonlinux:2023", "--build_rpm=1 --enable_fipsmode=1")

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Amazon Linux 2023 ARM'] = {
        stage('Amazon Linux 2023 ARM') {
            if (!shouldRunStage('Amazon Linux 2023 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                buildStage("amazonlinux:2023", "--build_rpm=1 --enable_fipsmode=1")

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Oracle Linux 10'] = {
        stage('Oracle Linux 10') {
            if (!shouldRunStage('Oracle Linux 10')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                buildStage("oraclelinux:10", "--build_rpm=1 --enable_fipsmode=1")

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Oracle Linux 10 ARM'] = {
        stage('Oracle Linux 10 ARM') {
            if (!shouldRunStage('Oracle Linux 10 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                buildStage("oraclelinux:10", "--build_rpm=1 --enable_fipsmode=1")

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04)'] = {
        stage('Ubuntu Jammy(22.04)') {
            if (!shouldRunStage('Ubuntu Jammy(22.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:jammy", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:jammy", "--build_deb=1")
                }

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04) ARM'] = {
        stage('Ubuntu Jammy(22.04) ARM') {
            if (!shouldRunStage('Ubuntu Jammy(22.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:jammy", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:jammy", "--build_deb=1")
                }

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04)'] = {
        stage('Ubuntu Noble(24.04)') {
            if (!shouldRunStage('Ubuntu Noble(24.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:noble", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:noble", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04) ARM'] = {
        stage('Ubuntu Noble(24.04) ARM') {
            if (!shouldRunStage('Ubuntu Noble(24.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:noble", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:noble", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Ubuntu Resolute(26.04)'] = {
        stage('Ubuntu Resolute(26.04)') {
            if (!shouldRunStage('Ubuntu Resolute(26.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:resolute", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:resolute", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Ubuntu Resolute(26.04) ARM'] = {
        stage('Ubuntu Resolute(26.04) ARM') {
            if (!shouldRunStage('Ubuntu Resolute(26.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:resolute", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:resolute", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Debian Bookworm(12)'] = {
        stage('Debian Bookworm(12)') {
            if (!shouldRunStage('Debian Bookworm(12)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:bookworm", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:bookworm", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Debian Bookworm(12) ARM'] = {
        stage('Debian Bookworm(12) ARM') {
            if (!shouldRunStage('Debian Bookworm(12) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:bookworm", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:bookworm", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Debian Trixie(13)'] = {
        stage('Debian Trixie(13)') {
            if (!shouldRunStage('Debian Trixie(13)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:trixie", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:trixie", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Debian Trixie(13) ARM'] = {
        stage('Debian Trixie(13) ARM') {
            if (!shouldRunStage('Debian Trixie(13) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:trixie", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:trixie", "--build_deb=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                    uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Oracle Linux 8 tarball'] = {
        stage('Oracle Linux 8 tarball') {
            if (!shouldRunStage('Oracle Linux 8 tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                    buildStage("oraclelinux:8", "--build_tarball=1")

                    if (env.EXPERIMENTALMODE == 'NO') {
                        pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
                        uploadTarballfromAWS(params.CLOUD,  "test/tarball/", AWS_STASH_PATH, 'binary')
                    }
                }
            }
        }
    }

    stagesMap['Oracle Linux 9 tarball'] = {
        stage('Oracle Linux 9 tarball') {
            if (!shouldRunStage('Oracle Linux 9 tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:9", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:9", "--build_tarball=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
                    uploadTarballfromAWS(params.CLOUD,  "test/tarball/", AWS_STASH_PATH, 'binary')
                }
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04) tarball'] = {
        stage('Ubuntu Jammy(22.04) tarball') {
            if (!shouldRunStage('Ubuntu Jammy(22.04) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:jammy", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:jammy", "--build_tarball=1")
                }

                pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
                uploadTarballfromAWS(params.CLOUD,  "test/tarball/", AWS_STASH_PATH, 'binary')
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04) tarball'] = {
        stage('Ubuntu Noble(24.04) tarball') {
            if (!shouldRunStage('Ubuntu Noble(24.04) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:noble", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:noble", "--build_tarball=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
                    uploadTarballfromAWS(params.CLOUD,  "test/tarball/", AWS_STASH_PATH, 'binary')
                }
            }
        }
    }

    stagesMap['Debian Bookworm(12) tarball'] = {
        stage('Debian Bookworm(12) tarball') {
            if (!shouldRunStage('Debian Bookworm(12) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:bookworm", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:bookworm", "--build_tarball=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
                    uploadTarballfromAWS(params.CLOUD,  "test/tarball/", AWS_STASH_PATH, 'binary')
                }
            }
        }
    }

    stagesMap['Debian Trixie(13) tarball'] = {
        stage('Debian Trixie(13) tarball') {
            if (!shouldRunStage('Debian Trixie(13) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:trixie", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:trixie", "--build_tarball=1")
                }

                if (env.EXPERIMENTALMODE == 'NO') {
                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
                    uploadTarballfromAWS(params.CLOUD,  "test/tarball/", AWS_STASH_PATH, 'binary')
                }
            }
        }
    }

    return stagesMap
}

void cleanUpWS() {
    sh """
        sudo rm -rf ./*
    """
}

def AWS_STASH_PATH

def installDependencies(def nodeName) {
    def aptNodes = ['min-bullseye-x64', 'min-bookworm-x64', 'min-focal-x64', 'min-jammy-x64']
    def yumNodes = ['min-ol-8-x64', 'min-centos-7-x64', 'min-ol-9-x64', 'min-amazon-2-x64']
    try{
        if (aptNodes.contains(nodeName)) {
            if(nodeName == "min-bullseye-x64" || nodeName == "min-bookworm-x64"){            
                sh '''
                    sudo apt-get update
                    sudo apt-get install -y ansible git wget
                '''
            }else if(nodeName == "min-focal-x64" || nodeName == "min-jammy-x64"){
                sh '''
                    sudo apt-get update
                    sudo apt-get install -y software-properties-common
                    sudo apt-add-repository --yes --update ppa:ansible/ansible
                    sudo apt-get install -y ansible git wget
                '''
            }else {
                error "Node Not Listed in APT"
            }
        } else if (yumNodes.contains(nodeName)) {

            if(nodeName == "min-centos-7-x64" || nodeName == "min-ol-9-x64"){            
                sh '''
                    sudo yum install -y epel-release
                    sudo yum -y update
                    sudo yum install -y ansible git wget tar
                '''
            }else if(nodeName == "min-ol-8-x64"){
                sh '''
                    sudo yum install -y epel-release
                    sudo yum -y update
                    sudo yum install -y ansible-2.9.27 git wget tar
                '''
            }else if(nodeName == "min-amazon-2-x64"){
                sh '''
                    sudo amazon-linux-extras install epel
                    sudo yum -y update
                    sudo yum install -y ansible git wget
                '''
            }
            else {
                error "Node Not Listed in YUM"
            }
        } else {
            echo "Unexpected node name: ${nodeName}"
        }
    } catch (Exception e) {
        slackNotify( "#FF0000", "[${JOB_NAME}]: Server Provision for Mini Package Testing for ${nodeName} at ${BRANCH}  FAILED !!")
    }

}

def runPlaybook(def nodeName) {

    try {
        def playbook = "pxb_innovation_lts.yml"
        def playbook_path = "package-testing/playbooks/${playbook}"

        sh '''
            set -xe
            git clone --depth 1 -b master https://github.com/Percona-QA/package-testing
        '''
        sh """
            set -xe
            export install_repo="\${install_repo}"
            export client_to_test="ps80"
            export check_warning="\${check_warnings}"
            export install_mysql_shell="\${install_mysql_shell}"
            ansible-playbook \
            --connection=local \
            --inventory 127.0.0.1, \
            --limit 127.0.0.1 \
            ${playbook_path}
        """
    } catch (Exception e) {
        slackNotify( "#FF0000", "[${JOB_NAME}]: Mini Package Testing for ${nodeName} at ${BRANCH}  FAILED !!!")
        mini_test_error="True"
    }
}

def minitestNodes = [  "min-bullseye-x64",
                       "min-bookworm-x64",
                       "min-centos-7-x64",
                       "min-ol-8-x64",
                       "min-focal-x64",
                       "min-jammy-x64",
                       "min-ol-9-x64"     ]

def package_tests_pxb(def nodes) {
    def stepsForParallel = [:]
    for (int i = 0; i < nodes.size(); i++) {
        def nodeName = nodes[i]
        stepsForParallel[nodeName] = {
            stage("Minitest run on ${nodeName}") {
                node(nodeName) {
                        installDependencies(nodeName)
                        runPlaybook(nodeName)
                }
            }
        }
    }
    parallel stepsForParallel
}

@Field def mini_test_error = "False"
def product_to_test = "pxb_innovation_lts"
def install_repo = "testing"
def git_repo = "https://github.com/Percona-QA/package-testing.git"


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
            defaultValue: 'https://github.com/percona/percona-xtrabackup.git',
            description: 'URL for PXB git repository',
            name: 'GIT_REPO')
        string(
            defaultValue: '9.0',
            description: 'Tag/Branch for PXB repository',
            name: 'BRANCH')
        string(
            defaultValue: '1',
            description: 'RPM release value',
            name: 'RPM_RELEASE')
        string(
            defaultValue: '1',
            description: 'DEB release value',
            name: 'DEB_RELEASE')
        choice(
            choices: 'NO\nYES',
            description: 'Enable fipsmode',
            name: 'FIPSMODE')
        choice(
            choices: 'ON\nOFF',
            description: 'Enable SBOM generation',
            name: 'ENABLE_SBOM')
        choice(
            choices: 'NO\nYES',
            description: 'Experimental packages only',
            name: 'EXPERIMENTALMODE')
        choice(
            choices: 'testing\nlaboratory\nexperimental',
            description: 'Repo component to push packages to',
            name: 'COMPONENT')
        string(
            defaultValue: '',
            description: 'Comma-separated list of build stages to run in "Build PXB RPMs/DEBs/Binary tarballs" (e.g. "Oracle Linux 9,Oracle Linux 9 ARM"). Leave empty to run all stages.',
            name: 'BUILD_STAGES')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
    }
    stages {
        stage('Create PXB source tarball') {
            agent {
               label params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb'
            }
            steps {
                // slackNotify("", "#00FF00", "[${JOB_NAME}]: starting build for ${BRANCH} - [${BUILD_URL}]")
                cleanUpWS()
                script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("ubuntu:jammy", "--get_sources=1 --enable_fipsmode=1")
                            } else {
                                buildStage("ubuntu:jammy", "--get_sources=1")
                            }
                       }
                sh '''
                   REPO_UPLOAD_PATH=$(grep "UPLOAD" test/percona-xtrabackup-8.0.properties | cut -d = -f 2 | sed "s:$:${BUILD_NUMBER}:")
                   AWS_STASH_PATH=$(echo ${REPO_UPLOAD_PATH} | sed  "s:UPLOAD/experimental/::")
                   echo ${REPO_UPLOAD_PATH} > uploadPath
                   echo ${AWS_STASH_PATH} > awsUploadPath
                   cat test/percona-xtrabackup-8.0.properties
                   cat uploadPath
                '''
                script {
                    AWS_STASH_PATH = sh(returnStdout: true, script: "cat awsUploadPath").trim()
                    XB_VERSION_MAJOR = sh(returnStdout: true, script: "grep 'XB_VERSION_MAJOR' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    XB_VERSION_MINOR = sh(returnStdout: true, script: "grep 'XB_VERSION_MINOR' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    XB_VERSION_PATCH = sh(returnStdout: true, script: "grep 'XB_VERSION_PATCH' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    XB_VERSION_EXTRA = sh(returnStdout: true, script: "grep 'XB_VERSION_EXTRA' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 | sed 's/-//g'").trim()
                }
                stash includes: 'uploadPath', name: 'uploadPath'
                pushArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                uploadTarballfromAWS(params.CLOUD, "source_tarball/", AWS_STASH_PATH, 'source')
            }
        }

        stage('Build PXB generic source packages') {
            parallel {
                stage('Build PXB generic source rpm') {
                    agent {
                        label params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb'
                    }
                    steps {
                        cleanUpWS()
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("oraclelinux:8", "--build_src_rpm=1 --enable_fipsmode=1")
                            } else {
                                buildStage("oraclelinux:8", "--build_src_rpm=1")
                            }
                        }

                        pushArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                        uploadRPMfromAWS(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    }
                }
                stage('Build PXB generic source deb') {
                    agent {
                        label params.CLOUD == 'Hetzner' ? 'deb12-x64' : 'docker-32gb'
                    }
                    steps {
                        cleanUpWS()
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            if (env.FIPSMODE == 'YES') {
                                buildStage("ubuntu:focal", "--build_source_deb=1 --enable_fipsmode=1")
                            } else {
                                buildStage("ubuntu:focal", "--build_source_deb=1")
                            }
                        }

                        pushArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                        uploadDEBfromAWS(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                    }
                }
            }  //parallel
        }

        stage('Build PXB RPMs/DEBs/Binary tarballs') {
            steps {
                script {
                    parallel buildPxbPackagesStages(AWS_STASH_PATH)
                }
            }
        }

        stage('Sign packages') {
            steps {
                script {
                    def rpmStages = [
                        'Oracle Linux 8', 'Oracle Linux 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
                        'Oracle Linux 10', 'Oracle Linux 10 ARM', 'Amazon Linux 2023', 'Amazon Linux 2023 ARM'
                    ]
                    def requested = requestedBuildStages()
                    // Sign RPMs only if at least one RPM build step was run
                    def rpmBuilt = !requested || requested.any { rpmStages.contains(it) }
                    if (env.EXPERIMENTALMODE == 'NO' && rpmBuilt) {
                        signRPM()
                    }
                    def debStages = [
                        'Ubuntu Jammy(22.04)', 'Ubuntu Jammy(22.04) ARM',
                        'Ubuntu Noble(24.04)', 'Ubuntu Noble(24.04) ARM',
                        'Ubuntu Resolute(26.04)', 'Ubuntu Resolute(26.04) ARM',
                        'Debian Bookworm(12)', 'Debian Bookworm(12) ARM',
                        'Debian Trixie(13)', 'Debian Trixie(13) ARM'
                    ]
                    // Sign DEBs only if at least one DEB build step was run
                    def debBuilt = !requested || requested.any { debStages.contains(it) }
                    if (debBuilt) {
                        signDEB()
                    }
                }
            }
        }
        stage('Push Tarballs to TESTING download area') {
            steps {
                script {
                    try {
                        // Tarballs from a private repository (e.g. percona-xtrabackup-private) go to the gated (private) TESTING area
                        if (params.GIT_REPO.contains('-private')) {
                            uploadTarballToDownloadsTesting(params.CLOUD, "pxb-gated", "${BRANCH}")
                        } else {
                            uploadTarballToDownloadsTesting(params.CLOUD, "pxb", "${BRANCH}")
                        }
                    }
                    catch (err) {
                        echo "Caught: ${err}"
                        currentBuild.result = 'UNSTABLE'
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
                                wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O MYSQL_VERSION \$(echo ${GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/MYSQL_VERSION?ref=${BRANCH}
                            else
                                curl -s \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${BRANCH}/MYSQL_VERSION -o MYSQL_VERSION
                            fi
                        """
                    }
                    MYSQL_VERSION_MINOR = sh(returnStdout: true, script: ''' cat MYSQL_VERSION | grep MYSQL_VERSION_MINOR | awk -F= '{print $2}' ''').trim()
                    PS_MAJOR_RELEASE = sh(returnStdout: true, script: ''' echo ${BRANCH} | sed "s/release-//g" | sed "s/\\.//g" | awk '{print substr($0, 0, 2)}' ''').trim()
                    // sync packages
                    if ("${MYSQL_VERSION_MINOR}" == "0") {
                        if (env.FIPSMODE == 'YES') {
                            sync2PrivateProdAutoBuild(params.CLOUD,"pxb-90-pro", COMPONENT)
                        } else {
                            sync2ProdAutoBuild(params.CLOUD, "pxb-90", COMPONENT)
                        }
                    } else {
                        if (env.FIPSMODE == 'YES') {
                            if ("${MYSQL_VERSION_MINOR}" == "7") {
                                sync2PrivateProdAutoBuild(params.CLOUD, "pxb-97-pro", COMPONENT)
                            } else {
                                sync2PrivateProdAutoBuild(params.CLOUD, "pxb-9x-innovation-pro", COMPONENT)
                            }
                        } else {
                            if ("${MYSQL_VERSION_MINOR}" == "7") {
                                sync2ProdAutoBuild(params.CLOUD, "pxb-97-lts", COMPONENT)
                            } else {
                                sync2ProdAutoBuild(params.CLOUD, "pxb-9x-innovation", COMPONENT)
                            }
                        }
                    }
                }
            }
        }
    }
    post {
        success {
            slackNotify("#releases-ci", "#00FF00", "[${JOB_NAME}]: build has been finished successfully for ${BRANCH} - [${BUILD_URL}]")
            unstash 'uploadPath'
            deleteDir()
        }
        failure {
           // slackNotify("", "#FF0000", "[${JOB_NAME}]: build failed for ${BRANCH} - [${BUILD_URL}]")
            deleteDir()
        }
        always {
            // Build description for every result (success, failure, unstable, aborted)
            script {
                def description = (env.FIPSMODE == 'YES' ? 'PRO -> ' : '') + "Built on ${BRANCH}"
                if (AWS_STASH_PATH) {
                    description += "; path to packages: [${COMPONENT}/${AWS_STASH_PATH}]"
                }
                currentBuild.description = description
            }
            sh '''
                sudo rm -rf ./*
            '''
            deleteDir()
        }
    }
}
