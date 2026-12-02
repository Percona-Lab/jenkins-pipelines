/* groovylint-disable DuplicateStringLiteral, GStringExpressionWithinString, LineLength */

void cleanUpWS() {
    sh 'sudo rm -rf ./*'
}

void installCli() {
    sh """
        free -h
        set -o xtrace
        if [ -d aws ]; then
            rm -rf aws
        fi
        cat /etc/os-release
        if command -v apt-get > /dev/null 2>&1; then
            sudo apt-get update
            sudo apt-get -y install wget curl unzip
        elif command -v yum > /dev/null 2>&1; then
            export RHVER=\$(rpm --eval %rhel)
            if [ \${RHVER} = "7" ]; then
                sudo sed -i 's/mirrorlist/#mirrorlist/g' /etc/yum.repos.d/CentOS-* || true
                sudo sed -i 's|#\\s*baseurl=http://mirror.centos.org|baseurl=http://vault.centos.org|g' /etc/yum.repos.d/CentOS-* || true
                if [ -e "/etc/yum.repos.d/CentOS-SCLo-scl.repo" ]; then
                    cat /etc/yum.repos.d/CentOS-SCLo-scl.repo
                fi
            fi
            sudo yum -y install unzip
        fi
        curl https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip -o awscliv2.zip
        unzip awscliv2.zip
        sudo ./aws/install || true
    """
}

void buildStage(String DOCKER_OS, String STAGE_PARAM) {
    withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'TOKEN')]) {
        sh """
            set -o xtrace
            mkdir -p test
            # GIT_REPO can be either a public (percona-server) or a private (percona-server-private) repository
            if echo "${env.GIT_REPO}" | grep -q -- '-private'; then
                wget --header="Authorization: token ${TOKEN}" --header="Accept: application/vnd.github.v3.raw" -O ps_builder.sh \$(echo ${env.GIT_REPO} | sed -re 's|github.com|api.github.com/repos|; s|\\.git\$||')/contents/build-ps/percona-server-9.0_builder.sh?ref=${env.BRANCH}
                # Private repository: clone with the token into the percona-server directory expected by the builder
                sed -i "s|git clone --depth 1 --branch \\\$BRANCH \\\"\\\$REPO\\\"|git clone --depth 1 --branch \\\$BRANCH \$(echo ${env.GIT_REPO}| sed -re 's|github.com|${TOKEN}@github.com|') percona-server|g" ps_builder.sh
                grep "git clone" ps_builder.sh
            else
                wget \$(echo ${env.GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${env.BRANCH}/build-ps/percona-server-9.0_builder.sh -O ps_builder.sh || curl \$(echo ${env.GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${env.BRANCH}/build-ps/percona-server-9.0_builder.sh -o ps_builder.sh
            fi
            # Use the GitHub mirror instead of git.savannah.gnu.org
            sed -i 's|git.savannah.gnu.org/git|github.com/cgitmirror|g' ps_builder.sh
            grep -n 'github.com/cgitmirror' ps_builder.sh || true
            # Rename *.ddeb debug packages to *.deb right before they are copied to the deb folders
            sed -i 's#^\\( *\\)cp \\\$WORKDIR/\\*\\.deb \\\$WORKDIR/deb\$#\\1for ddeb in \$WORKDIR/*.ddeb; do\\n\\1    [ -e "\${ddeb}" ] || continue\\n\\1    mv -v "\${ddeb}" "\${ddeb%.ddeb}.deb"\\n\\1done\\n&#' ps_builder.sh
            grep -n -B1 -A5 'for ddeb in' ps_builder.sh || true
            export build_dir=\$(pwd -P)
            SBOM_PARAM=""
            if [ "${ENABLE_SBOM}" = "ON" ]; then SBOM_PARAM="--sbom=1"; fi
            if [ "${DOCKER_OS}" = "none" ]; then
                set -o xtrace
                cd \${build_dir}
                if [ -f ./test/percona-server-9.0.properties ]; then
                    . ./test/percona-server-9.0.properties
                fi
                sudo bash -x ./ps_builder.sh --builddir=\${build_dir}/test --install_deps=1
                bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${env.GIT_REPO} --branch=${env.BRANCH} --rpm_release=${env.RPM_RELEASE} --deb_release=${env.DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}
            else
                docker run -u root --shm-size=16g --cap-add=SYS_NICE -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
                    set -o xtrace
                    cd \${build_dir}
                    if [ -f ./test/percona-server-9.0.properties ]; then
                        . ./test/percona-server-9.0.properties
                    fi
                    bash -x ./ps_builder.sh --builddir=\${build_dir}/test --install_deps=1
                    bash -x ./ps_builder.sh --builddir=\${build_dir}/test --repo=${env.GIT_REPO} --branch=${env.BRANCH} --rpm_release=${env.RPM_RELEASE} --deb_release=${env.DEB_RELEASE} \${SBOM_PARAM} ${STAGE_PARAM}"
            fi
        """
    }
}

def call(Map args) {
    def cloud            = args.cloud
    def awsStashPath     = args.awsStashPath
    def fipsMode         = args.fipsMode
    def experimentalMode = args.experimentalMode
    def onlyStages       = args.get('onlyStages', [])
    def failFast         = args.get('failFast', 'NO')

    def shouldRun = { String name -> !onlyStages || onlyStages.contains(name) }

    def stagesMap = [:]

    // ── RPM stages ────────────────────────────────────────────────────────────

    stagesMap['Oracle Linux 8'] = {
        stage('Oracle Linux 8') {
            if (!shouldRun('Oracle Linux 8')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (fipsMode == 'YES') {
                    echo 'The step is skipped'
                } else {
                    cleanUpWS()
                    installCli()
                    unstash 'properties'
                    popArtifactFolder(cloud, 'srpm/', awsStashPath)
                    buildStage('oraclelinux:8', '--build_rpm=1')
                    if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
                }
            }
        }
    }

    stagesMap['Oracle Linux 8 ARM'] = {
        stage('Oracle Linux 8 ARM') {
            if (!shouldRun('Oracle Linux 8 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                if (fipsMode == 'YES') {
                    echo 'The step is skipped'
                } else {
                    cleanUpWS()
                    installCli()
                    unstash 'properties'
                    popArtifactFolder(cloud, 'srpm/', awsStashPath)
                    buildStage('oraclelinux:8', '--build_rpm=1')
                    if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
                }
            }
        }
    }

    stagesMap['Oracle Linux 9'] = {
        stage('Oracle Linux 9') {
            if (!shouldRun('Oracle Linux 9')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'srpm/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:9', '--build_rpm=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:9', '--build_rpm=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
            }
        }
    }

    stagesMap['Oracle Linux 9 ARM'] = {
        stage('Oracle Linux 9 ARM') {
            if (!shouldRun('Oracle Linux 9 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'srpm/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:9', '--build_rpm=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:9', '--build_rpm=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
            }
        }
    }

    stagesMap['Amazon Linux 2023'] = {
        stage('Amazon Linux 2023') {
            if (!shouldRun('Amazon Linux 2023')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'srpm/', awsStashPath)
                buildStage('amazonlinux:2023', '--build_rpm=1')
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
            }
        }
    }

    stagesMap['Amazon Linux 2023 ARM'] = {
        stage('Amazon Linux 2023 ARM') {
            if (!shouldRun('Amazon Linux 2023 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'srpm/', awsStashPath)
                buildStage('amazonlinux:2023', '--build_rpm=1')
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
            }
        }
    }

    stagesMap['Oracle Linux 10'] = {
        stage('Oracle Linux 10') {
            if (!shouldRun('Oracle Linux 10')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'srpm/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:10', '--build_rpm=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:10', '--build_rpm=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
            }
        }
    }

    stagesMap['Oracle Linux 10 ARM'] = {
        stage('Oracle Linux 10 ARM') {
            if (!shouldRun('Oracle Linux 10 ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node('docker-64gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'srpm/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:10', '--build_rpm=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:10', '--build_rpm=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'rpm/', awsStashPath) }
            }
        }
    }

    // ── DEB stages ────────────────────────────────────────────────────────────

    stagesMap['Ubuntu Jammy(22.04)'] = {
        stage('Ubuntu Jammy(22.04)') {
            if (!shouldRun('Ubuntu Jammy(22.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:jammy', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:jammy', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04)'] = {
        stage('Ubuntu Noble(24.04)') {
            if (!shouldRun('Ubuntu Noble(24.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:noble', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:noble', '--build_deb=1 --with_zenfs=1')
                }
                pushArtifactFolder(cloud, 'deb/', awsStashPath)
            }
        }
    }

    stagesMap['Ubuntu Resolute(26.04)'] = {
        stage('Ubuntu Resolute(26.04)') {
            if (!shouldRun('Ubuntu Resolute(26.04)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:resolute', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:resolute', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Debian Bookworm(12)'] = {
        stage('Debian Bookworm(12)') {
            if (!shouldRun('Debian Bookworm(12)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('debian:bookworm', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('debian:bookworm', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Debian Trixie(13)'] = {
        stage('Debian Trixie(13)') {
            if (!shouldRun('Debian Trixie(13)')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('debian:trixie', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('debian:trixie', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04) ARM'] = {
        stage('Ubuntu Jammy(22.04) ARM') {
            if (!shouldRun('Ubuntu Jammy(22.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:jammy', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:jammy', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Ubuntu Noble(24.04) ARM'] = {
        stage('Ubuntu Noble(24.04) ARM') {
            if (!shouldRun('Ubuntu Noble(24.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:noble', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:noble', '--build_deb=1 --with_zenfs=1')
                }
                pushArtifactFolder(cloud, 'deb/', awsStashPath)
            }
        }
    }

    stagesMap['Ubuntu Resolute(26.04) ARM'] = {
        stage('Ubuntu Resolute(26.04) ARM') {
            if (!shouldRun('Ubuntu Resolute(26.04) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-64gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:resolute', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:resolute', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Debian Bookworm(12) ARM'] = {
        stage('Debian Bookworm(12) ARM') {
            if (!shouldRun('Debian Bookworm(12) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('debian:bookworm', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('debian:bookworm', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    stagesMap['Debian Trixie(13) ARM'] = {
        stage('Debian Trixie(13) ARM') {
            if (!shouldRun('Debian Trixie(13) ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_deb/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('debian:trixie', '--build_deb=1 --with_zenfs=1 --enable_fipsmode=1')
                } else {
                    buildStage('debian:trixie', '--build_deb=1 --with_zenfs=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'deb/', awsStashPath) }
            }
        }
    }

    // ── Tarball stages ────────────────────────────────────────────────────────

    stagesMap['Oracle Linux 8 binary tarball'] = {
        stage('Oracle Linux 8 binary tarball') {
            if (!shouldRun('Oracle Linux 8 binary tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (fipsMode == 'YES') {
                    echo 'The step is skipped'
                } else {
                    cleanUpWS()
                    installCli()
                    unstash 'properties'
                    popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                    buildStage('oraclelinux:8', '--build_tarball=1')
                    if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
                }
            }
        }
    }

    stagesMap['Oracle Linux 8 debug tarball'] = {
        stage('Oracle Linux 8 debug tarball') {
            if (!shouldRun('Oracle Linux 8 debug tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                if (fipsMode == 'YES') {
                    echo 'The step is skipped'
                } else {
                    cleanUpWS()
                    installCli()
                    unstash 'properties'
                    popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                    buildStage('oraclelinux:8', '--debug=1 --build_tarball=1')
                    if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
                }
            }
        }
    }

    stagesMap['Oracle Linux 9 tarball'] = {
        stage('Oracle Linux 9 tarball') {
            if (!shouldRun('Oracle Linux 9 tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:9', '--build_tarball=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:9', '--build_tarball=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
            }
        }
    }

    stagesMap['Oracle Linux 9 debug tarball'] = {
        stage('Oracle Linux 9 debug tarball') {
            if (!shouldRun('Oracle Linux 9 debug tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:9', '--debug=1 --build_tarball=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:9', '--debug=1 --build_tarball=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
            }
        }
    }

    stagesMap['Oracle Linux 9 tarball ARM'] = {
        stage('Oracle Linux 9 tarball ARM') {
            if (!shouldRun('Oracle Linux 9 tarball ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('oraclelinux:9', '--build_tarball=1 --enable_fipsmode=1')
                } else {
                    buildStage('oraclelinux:9', '--build_tarball=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04) tarball'] = {
        stage('Ubuntu Jammy(22.04) tarball') {
            if (!shouldRun('Ubuntu Jammy(22.04) tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:jammy', '--build_tarball=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:jammy', '--build_tarball=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04) tarball ARM'] = {
        stage('Ubuntu Jammy(22.04) tarball ARM') {
            if (!shouldRun('Ubuntu Jammy(22.04) tarball ARM')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-aarch64' : 'docker-32gb-aarch64') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:jammy', '--build_tarball=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:jammy', '--build_tarball=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
            }
        }
    }

    stagesMap['Ubuntu Jammy(22.04) debug tarball'] = {
        stage('Ubuntu Jammy(22.04) debug tarball') {
            if (!shouldRun('Ubuntu Jammy(22.04) debug tarball')) {
                echo 'Skipped: not in BUILD_STAGES filter'
                return
            }
            node(cloud == 'Hetzner' ? 'docker-x64' : 'docker-32gb') {
                cleanUpWS()
                installCli()
                unstash 'properties'
                popArtifactFolder(cloud, 'source_tarball/', awsStashPath)
                if (fipsMode == 'YES') {
                    buildStage('ubuntu:jammy', '--debug=1 --build_tarball=1 --enable_fipsmode=1')
                } else {
                    buildStage('ubuntu:jammy', '--debug=1 --build_tarball=1')
                }
                if (experimentalMode == 'NO') { pushArtifactFolder(cloud, 'tarball/', awsStashPath) }
            }
        }
    }

    if (failFast == 'YES') {
        stagesMap['failFast'] = true
    }

    parallel stagesMap
}
