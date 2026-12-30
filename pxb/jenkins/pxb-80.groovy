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
          pwd -P
          export build_dir=\$(pwd -P)
          docker run -u root -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
              set -o xtrace
              cd \${build_dir}
              bash -x ./percona-xtrabackup-8.0_builder.sh --builddir=\${build_dir}/test --install_deps=1
              if [ \${FIPSMODE} = "YES" ]; then
                  git clone --depth 1 --branch \${PRO_BRANCH} https://x-access-token:${TOKEN}@github.com/percona/percona-xtrabackup-private-build.git percona-xtrabackup-private-build
                  mv -f \${build_dir}/percona-xtrabackup-private-build \${build_dir}/test/.
                  ls \${build_dir}/test
              fi
              SBOM_PARAM=\"\"
              if [ \"${ENABLE_SBOM}\" = \"ON\" ]; then SBOM_PARAM=\"--sbom=1\"; fi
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

// Build steps of 'Build PXB RPMs/DEBs/Binary tarballs' grouped by what they produce
@Field List<String> RPM_STAGES = [
    'Oracle Linux 8', 'Oracle Linux 8 ARM', 'Oracle Linux 9', 'Oracle Linux 9 ARM',
    'Oracle Linux 10', 'Oracle Linux 10 ARM', 'Amazon Linux 2023', 'Amazon Linux 2023 ARM'
]
@Field List<String> DEB_STAGES = [
    'Ubuntu Jammy(22.04)', 'Ubuntu Jammy(22.04) ARM',
    'Ubuntu Noble(24.04)', 'Ubuntu Noble(24.04) ARM',
    'Ubuntu Resolute(26.04)', 'Ubuntu Resolute(26.04) ARM',
    'Debian Bullseye(11)', 'Debian Bullseye(11) ARM',
    'Debian Bookworm(12)', 'Debian Bookworm(12) ARM',
    'Debian Trixie(13)', 'Debian Trixie(13) ARM'
]
@Field List<String> TARBALL_STAGES = [
    'Oracle Linux 8 tarball', 'Oracle Linux 9 tarball',
    'Ubuntu Focal(20.04) tarball', 'Ubuntu Jammy(22.04) tarball', 'Ubuntu Noble(24.04) tarball',
    'Debian Bullseye(11) tarball', 'Debian Bookworm(12) tarball'
]

// True if BUILD_STAGES is empty (all steps run) or selects at least one of the given steps
boolean anyStageRequested(List<String> stages) {
    def requested = requestedBuildStages()
    return !requested || requested.any { stages.contains(it) }
}

// Debian 11 packages are built for 8.0 only. XB_VERSION_MINOR is set by the source tarball stage.
boolean bullseyePackagesSupported() {
    return XB_VERSION_MINOR == '0'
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
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    buildStage("oraclelinux:8", "--build_rpm=1")

                    pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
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

                    pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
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
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:9", "--build_rpm=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:9", "--build_rpm=1")
                }

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Oracle Linux 9 ARM'] = {
        stage('Oracle Linux 9 ARM') {
            if (!shouldRunStage('Oracle Linux 9 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-64gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:9", "--build_rpm=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:9", "--build_rpm=1")
                }

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Oracle Linux 10'] = {
        stage('Oracle Linux 10') {
            if (!shouldRunStage('Oracle Linux 10')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:10", "--build_rpm=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:10", "--build_rpm=1")
                }

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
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
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:10", "--build_rpm=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:10", "--build_rpm=1")
                }

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Amazon Linux 2023'] = {
        stage('Amazon Linux 2023') {
            if (!shouldRunStage('Amazon Linux 2023')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                buildStage("amazonlinux:2023", "--build_rpm=1")

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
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
                buildStage("amazonlinux:2023", "--build_rpm=1")

                pushArtifactFolder(params.CLOUD, "rpm/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04)'] = {
        stage('Ubuntu Jammy(22.04)') {
            if (!shouldRunStage('Ubuntu Jammy(22.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:jammy", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:jammy", "--build_deb=1")
                }

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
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
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04)'] = {
        stage('Ubuntu Noble(24.04)') {
            if (!shouldRunStage('Ubuntu Noble(24.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:noble", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:noble", "--build_deb=1")
                }

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04) ARM'] = {
        stage('Ubuntu Noble(24.04) ARM') {
            if (!shouldRunStage('Ubuntu Noble(24.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-64gb-aarch64') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:noble", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:noble", "--build_deb=1")
                }

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Resolute(26.04)'] = {
        stage('Ubuntu Resolute(26.04)') {
            if (!shouldRunStage('Ubuntu Resolute(26.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:resolute", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:resolute", "--build_deb=1")
                }

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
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

                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Debian Bullseye(11)'] = {
        stage('Debian Bullseye(11)') {
            if (!shouldRunStage('Debian Bullseye(11)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            if (!bullseyePackagesSupported()) {
                echo "Skipped: Debian 11 packages are built for 8.0 only, detected ${XB_VERSION_MAJOR}.${XB_VERSION_MINOR}"
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                    buildStage("debian:bullseye", "--build_deb=1")

                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
                }
            }
        }
    }

    stagesMap['Debian Bullseye(11) ARM'] = {
        stage('Debian Bullseye(11) ARM') {
            if (!shouldRunStage('Debian Bullseye(11) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            if (!bullseyePackagesSupported()) {
                echo "Skipped: Debian 11 packages are built for 8.0 only, detected ${XB_VERSION_MAJOR}.${XB_VERSION_MINOR}"
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                    buildStage("debian:bullseye", "--build_deb=1")

                    pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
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
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:bookworm", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:bookworm", "--build_deb=1")
                }
                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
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
                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Debian Trixie(13)'] = {
        stage('Debian Trixie(13)') {
            if (!shouldRunStage('Debian Trixie(13)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:trixie", "--build_deb=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:trixie", "--build_deb=1")
                }
                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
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
                pushArtifactFolder(params.CLOUD, "deb/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Oracle Linux 8 tarball'] = {
        stage('Oracle Linux 8 tarball') {
            if (!shouldRunStage('Oracle Linux 8 tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                    buildStage("oraclelinux:8", "--build_tarball=1")

                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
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
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("oraclelinux:9", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("oraclelinux:9", "--build_tarball=1")
                }

                pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Focal(20.04) tarball'] = {
        stage('Ubuntu Focal(20.04) tarball') {
            if (!shouldRunStage('Ubuntu Focal(20.04) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                    buildStage("ubuntu:focal", "--build_tarball=1")

                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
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
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:jammy", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:jammy", "--build_tarball=1")
                }

                pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04) tarball'] = {
        stage('Ubuntu Noble(24.04) tarball') {
            if (!shouldRunStage('Ubuntu Noble(24.04) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("ubuntu:noble", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("ubuntu:noble", "--build_tarball=1")
                }

                pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
            }
        }
    }

    stagesMap['Debian Bullseye(11) tarball'] = {
        stage('Debian Bullseye(11) tarball') {
            if (!shouldRunStage('Debian Bullseye(11) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (env.FIPSMODE == 'YES') {
                    echo "The step is skipped"
                } else {
                    cleanUpWS()
                    popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                    buildStage("debian:bullseye", "--build_tarball=1")

                    pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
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
            node(params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                if (env.FIPSMODE == 'YES') {
                    buildStage("debian:bookworm", "--build_tarball=1 --enable_fipsmode=1")
                } else {
                    buildStage("debian:bookworm", "--build_tarball=1")
                }

                pushArtifactFolder(params.CLOUD, "test/tarball/", AWS_STASH_PATH)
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
            defaultValue: '8.0',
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
            choices: 'OFF\nON',
            description: 'Enable SBOM generation',
            name: 'ENABLE_SBOM')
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
            steps {
                // slackNotify("", "#00FF00", "[${JOB_NAME}]: starting build for ${BRANCH} - [${BUILD_URL}]")
                cleanUpWS()
                script {
                   if (env.FIPSMODE == 'YES') {
                      buildStage("ubuntu:focal", "--get_sources=1 --enable_fipsmode=1")
                   } else {
                      buildStage("ubuntu:focal", "--get_sources=1")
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
                        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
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
                        label params.CLOUD == 'Hetzner' ? 'docker-x64' : 'docker-32gb'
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

        stage('Upload packages and tarballs from S3') {
            steps {
                script {
                    if (anyStageRequested(RPM_STAGES)) {
                        uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    }
                    if (anyStageRequested(DEB_STAGES)) {
                        uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                    }
                    if (anyStageRequested(TARBALL_STAGES)) {
                        uploadTarballfromAWS(params.CLOUD, "test/tarball/", AWS_STASH_PATH, 'binary')
                    }
                }
            }
        }
        stage('Sign packages') {
            steps {
                script {
                    // Sign only the package types that were built
                    if (anyStageRequested(RPM_STAGES)) {
                        signRPM()
                    }
                    if (anyStageRequested(DEB_STAGES)) {
                        signDEB()
                    }
                }
            }
        }
        stage('Push Tarballs to TESTING download area') {
            when {
                expression { anyStageRequested(TARBALL_STAGES) }
            }
            steps {
                script {
                    try {
                        // Tarballs built in FIPS mode or from a private repository (e.g. percona-xtrabackup-private)
                        // go to the gated (private) TESTING area
                        if (env.FIPSMODE == 'YES' || params.GIT_REPO.contains('-private')) {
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
                            sync2PrivateProdAutoBuild(params.CLOUD, "pxb-80-pro", COMPONENT)
                        } else {
                            sync2ProdAutoBuild(params.CLOUD, "pxb-80", COMPONENT)
                        }
                    } else {
                        if (env.FIPSMODE == 'YES') {
                            if ("${MYSQL_VERSION_MINOR}" == "4") {
                                sync2PrivateProdAutoBuild(params.CLOUD, "pxb-84-pro", COMPONENT)
                            } else {
                                sync2PrivateProdAutoBuild(params.CLOUD, "pxb-8x-innovation-pro", COMPONENT)
                            }
                        } else {
                            if ("${MYSQL_VERSION_MINOR}" == "4") {
                                sync2ProdAutoBuild(params.CLOUD, "pxb-84-lts", COMPONENT)
                            } else {
                                sync2ProdAutoBuild(params.CLOUD, "pxb-8x-innovation", COMPONENT)
                            }
                        }
                    }
                }
            }
        }
        stage('Build docker containers') {
            when {
                expression { env.FIPSMODE == 'NO' }
            }
            agent {
                label 'launcher-x64'
            }
            steps {
                sleep time: 20, unit: 'MINUTES'
                script {
                    build job: 'hetzner-pxb8.0-docker-build',
                          parameters: [
                              string(name: 'CLOUD', value: 'Hetzner'),
                              string(name: 'ORGANIZATION', value: 'perconalab'),
                              string(name: 'GIT_REPO', value: "${GIT_REPO}"),
                              string(name: 'BRANCH', value: "${BRANCH}"),
                              string(name: 'RPM_RELEASE', value: '1'),
                              string(name: 'COMPONENT', value: "${COMPONENT}")
                          ],
                          wait: false
                }
            }
        }
    }
    post {
        success {
            slackNotify("#releases-ci", "#00FF00", "[${JOB_NAME}]: build has been finished successfully for ${BRANCH} - [${BUILD_URL}]")
            unstash 'uploadPath'
            slackNotify("#dev-server-qa", "#00FF00", "[${JOB_NAME}]: Triggering Builds for Package Testing for ${BRANCH} - [${BUILD_URL}]")
            script {
                    XB_VERSION_MAJOR = sh(returnStdout: true, script: "grep 'XB_VERSION_MAJOR' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    XB_VERSION_MINOR = sh(returnStdout: true, script: "grep 'XB_VERSION_MINOR' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    XB_VERSION_PATCH = sh(returnStdout: true, script: "grep 'XB_VERSION_PATCH' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    XB_VERSION_EXTRA = sh(returnStdout: true, script: "grep 'XB_VERSION_EXTRA' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 | sed 's/-//g'").trim()
                    XB_REVISION = sh(returnStdout: true, script: "grep 'REVISION' ./test/percona-xtrabackup-8.0.properties | cut -d = -f 2 ").trim()
                    PXB_RELEASE_VERSION = sh(returnStdout: true, script: """ echo ${BRANCH} | sed -nE '/release-(8\\.[0-9]{1})\\..*/s//\\1/p' """).trim()

                if("${PXB_RELEASE_VERSION}"){
                    echo "Executing MINITESTS as VALID VALUES FOR PXB_RELEASE_VERSION:${PXB_RELEASE_VERSION}"
                    echo "Checking for the Github Repo VERSIONS file changes..."
                    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
                    sh """
                        set -x
                        git clone -b master https://jenkins-pxc-cd:$TOKEN@github.com/Percona-QA/package-testing.git
                        cd package-testing
                        git config user.name "jenkins-pxc-cd"
                        git config user.email "it+jenkins-pxc-cd@percona.com"
                        echo "${PXB_RELEASE_VERSION} is the VALUE!!@!"
                        export RELEASE_VER_VAL="${PXB_RELEASE_VERSION}"
                        if [[ "\$RELEASE_VER_VAL" =~ ^8.[0-9]{1}\$ ]]; then
                            echo "\$RELEASE_VER_VAL is a valid version"
                            OLD_PXB_INN_LTS_VER=\$(cat VERSIONS | grep PXB_INN_LTS_VER | cut -d '=' -f2- )
                            OLD_PXB_INN_LTS_REV=\$(cat VERSIONS | grep PXB_INN_LTS_REV | cut -d '=' -f2- )
                            OLD_PXB_INN_LTS_MAJ_VER=\$(cat VERSIONS | grep PXB_INN_LTS_MAJ_VER | cut -d '=' -f2- )
                            OLD_PXB_INN_LTS_PKG_VER=\$(cat VERSIONS | grep PXB_INN_LTS_PKG_VER | cut -d '=' -f2- )

                            sed -i s/PXB_INN_LTS_VER=\$OLD_PXB_INN_LTS_VER/PXB_INN_LTS_VER='"'${XB_VERSION_MAJOR}.${XB_VERSION_MINOR}.${XB_VERSION_PATCH}${XB_VERSION_EXTRA}'"'/g VERSIONS
                            sed -i s/PXB_INN_LTS_REV=\$OLD_PXB_INN_LTS_REV/PXB_INN_LTS_REV='"'${XB_REVISION}'"'/g VERSIONS
                            sed -i s/PXB_INN_LTS_MAJ_VER=\$OLD_PXB_INN_LTS_MAJ_VER/PXB_INN_LTS_MAJ_VER='"'${XB_VERSION_MAJOR}.${XB_VERSION_MINOR}.${XB_VERSION_PATCH}'"'/g VERSIONS
                            sed -i s/PXB_INN_LTS_PKG_VER=\$OLD_PXB_INN_LTS_PKG_VER/PXB_INN_LTS_PKG_VER='"'${XB_VERSION_EXTRA}'"'/g VERSIONS

                        else
                            echo "INVALID PXB_RELEASE_VERSION VALUE: ${PXB_RELEASE_VERSION}"
                        fi
                        git diff
                        if [[ -z \$(git diff) ]]; then
                            echo "No changes"
                        else
                            echo "There are changes"
                            git add -A
                        git commit -m "Autocommit: add ${XB_REVISION} and ${PXB_RELEASE_VERSION} for ${PXB_RELEASE_VERSION} package testing VERSIONS file."
                            git push
                        fi
                    """
                    }
                    echo "Start Minitests for PXB"                
                    package_tests_pxb(bullseyePackagesSupported() ? minitestNodes : minitestNodes - 'min-bullseye-x64')
                    if("${mini_test_error}" == "True"){
                        error "NOT TRIGGERING PACKAGE TESTS AND INTEGRATION TESTS DUE TO MINITEST FAILURE !!"
                    }else{
                        echo "TRIGGERING THE PACKAGE TESTING JOB!!!"
                        build job: 'pxb-package-testing-all', propagate: false, wait: false, parameters: [string(name: 'product_to_test', value: "${product_to_test}"),string(name: 'install_repo', value: "${install_repo}"),string(name: 'git_repo', value: "${git_repo}")]                                                                                                                                            
                    }
                }
                else{
                    error "Skipping MINITESTS and Other Triggers as invalid RELEASE VERSION FOR THIS JOB"
                    slackNotify( "#00FF00", "[${JOB_NAME}]: Skipping MINITESTS and Other Triggers as invalid RELEASE VERSION FOR THIS JOB ${BRANCH} - [${BUILD_URL}]")
                }
            }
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
