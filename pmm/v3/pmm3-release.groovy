library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

pipeline {
    agent {
        label 'master'
    }

    environment {
        CLIENT_IMAGE            = "perconalab/pmm-client:${VERSION}-rc"
        SERVER_IMAGE            = "perconalab/pmm-server:${VERSION}-rc"
        PATH_TO_CLIENT_AMD64    = "testing/pmm3-client-autobuild-amd/pmm3/${VERSION}/pmm-${VERSION}/${PATH_TO_CLIENT_AMD64}"
        PATH_TO_CLIENT_ARM64    = "testing/pmm3-client-autobuild-arm/pmm3/${VERSION}/pmm-${VERSION}/${PATH_TO_CLIENT_ARM64}"
    }

    parameters {
        string(
            defaultValue: '3.0.0',
            description: 'PMM3 Server version',
            name: 'VERSION')
        string(
            defaultValue: '',
            description: 'Path to amd64 client packages in testing repo. Example: 12aec0c9/3052',
            name: 'PATH_TO_CLIENT_AMD64')
        string(
            defaultValue: '',
            description: 'Path to arm64 client packages in testing repo. Example: 12aec0c9/3052',
            name: 'PATH_TO_CLIENT_ARM64')
    }

    stages {
        stage('Push RPM client to public repository') {
            steps {
                script {
                    slackSend botUser: true,
                        channel: '#pmm-internal',
                        color: '#0000FF',
                        message: "[${JOB_NAME}]: PMM ${VERSION} release has started. \nYou can check progress at: ${BUILD_URL}"                    
                    
                    currentBuild.description = "VERSION: ${VERSION}<br>CLIENT: ${CLIENT_IMAGE}<br>SERVER: ${SERVER_IMAGE}<br>PATH_TO_CLIENT_AMD64: ${PATH_TO_CLIENT_AMD64}<br>PATH_TO_CLIENT_ARM64: ${PATH_TO_CLIENT_ARM64}"
                    if (!params.PATH_TO_CLIENT_AMD64 || !params.PATH_TO_CLIENT_ARM64) {
                        error("ERROR: empty parameter(s) PATH_TO_CLIENT_AMD64 or PATH_TO_CLIENT_ARM64")
                    }
                }
                withCredentials([string(credentialsId: 'SIGN_PASSWORD', variable: 'SIGN_PASSWORD')]) {
                    withCredentials([sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', passphraseVariable: '', usernameVariable: 'USER')]) {
                        sh """
                            ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com << 'ENDSSH'
                                set -x
                                set -e

                                # We are only pushing to 'pmm3-client' repository
                                REPOPATH=repo-copy/pmm3-client/yum

                                # List of architectures and their corresponding paths
                                for ARCH_PATH in ${PATH_TO_CLIENT_AMD64} ${PATH_TO_CLIENT_ARM64}; do

                                    cd /srv/UPLOAD/\${ARCH_PATH}

                                    # getting the list of RH systems
                                    RHVERS=\$(ls -1 binary/redhat | grep -v 6 | grep -v 7)

                                    # source processing
                                    if [ -d source/redhat ]; then
                                        SRCRPM=\$(find source/redhat -name '*.src.rpm')
                                        for rhel in \${RHVERS}; do
                                            mkdir -p /srv/\${REPOPATH}/release/\${rhel}/SRPMS
                                            cp -v \${SRCRPM} /srv/\${REPOPATH}/release/\${rhel}/SRPMS
                                            createrepo --update /srv/\${REPOPATH}/release/\${rhel}/SRPMS
                                            if [ -f /srv/\${REPOPATH}/release/\${rhel}/SRPMS/repodata/repomd.xml.asc ]; then
                                                rm -f /srv/\${REPOPATH}/release/\${rhel}/SRPMS/repodata/repomd.xml.asc
                                            fi
                                            gpg --detach-sign --armor --passphrase $SIGN_PASSWORD /srv/\${REPOPATH}/release/\${rhel}/SRPMS/repodata/repomd.xml
                                        done
                                    fi

                                    # binary processing
                                    pushd binary
                                    for rhel in \${RHVERS}; do
                                        mkdir -p /srv/\${REPOPATH}/release/\${rhel}/RPMS
                                        for arch in \$(ls -1 redhat/\${rhel}); do
                                            mkdir -p /srv/\${REPOPATH}/release/\${rhel}/RPMS/\${arch}
                                            cp -av redhat/\${rhel}/\${arch}/*.rpm /srv/\${REPOPATH}/release/\${rhel}/RPMS/\${arch}/
                                            createrepo --update /srv/\${REPOPATH}/release/\${rhel}/RPMS/\${arch}/
                                            if [ -f  /srv/\${REPOPATH}/release/\${rhel}/RPMS/\${arch}/repodata/repomd.xml.asc ]; then
                                                rm -f  /srv/\${REPOPATH}/release/\${rhel}/RPMS/\${arch}/repodata/repomd.xml.asc
                                            fi
                                            gpg --detach-sign --armor --passphrase $SIGN_PASSWORD /srv/\${REPOPATH}/release/\${rhel}/RPMS/\${arch}/repodata/repomd.xml
                                        done
                                    done
                                done
ENDSSH
                        """
                    }
                }
            }
        }

        stage('Push DEB client to public repository') {
            steps {
                withCredentials([string(credentialsId: 'SIGN_PASSWORD', variable: 'SIGN_PASSWORD')]) {
                    withCredentials([sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', passphraseVariable: '', usernameVariable: 'USER')]) {
                        sh """
                            ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com << 'ENDSSH'
                                set -e

                                # We are only pushing to 'pmm3-client' repository
                                REPOPATH=/srv/repo-copy/pmm3-client/apt
                                export PATH=/usr/local/reprepro5/bin:\${PATH}

                                echo reprepro binary is \$(which reprepro)

                                # List of architectures and their corresponding paths
                                for ARCH_PATH in ${PATH_TO_CLIENT_AMD64} ${PATH_TO_CLIENT_ARM64}; do

                                    pushd /srv/UPLOAD/\${ARCH_PATH}/binary/debian
                                        echo Looking for Debian build directories...
                                        CODENAMES=\$(ls -1 | egrep -v 'cosmic|disco')
                                        echo Distributions are: \${CODENAMES}
                                    popd

                                    #######################################
                                    # source pushing, it's a bit specific #
                                    #######################################

                                    # pushing sources
                                    if  [ -d /srv/UPLOAD/\${ARCH_PATH}/source/debian ]; then
                                        cd /srv/UPLOAD/\${ARCH_PATH}/source/debian
                                        DSC=\$(find . -type f -name '*.dsc')
                                        for DSC_FILE in \${DSC}; do
                                            echo DSC file is \${DSC_FILE}
                                            for _codename in \${CODENAMES}; do
                                                echo ===>DSC \$DSC_FILE
                                                repopush --gpg-pass=${SIGN_PASSWORD} --package=\${DSC_FILE} --repo-path=\${REPOPATH} --component=main  --codename=\${_codename} --verbose || true
                                                if [ -f \${REPOPATH}/db/lockfile ]; then
                                                    sudo rm -vf \${REPOPATH}/db/lockfile
                                                fi
                                                sleep 1
                                            done
                                        done
                                    fi

                                    #######################################
                                    # binary pushing                      #
                                    #######################################
                                    cd /srv/UPLOAD/\${ARCH_PATH}/binary/debian

                                    for _codename in \${CODENAMES}; do
                                        pushd \${_codename}
                                            DEBS=\$(find . -type f -name '*.*deb')
                                            for _deb in \${DEBS}; do
                                                repopush --gpg-pass=${SIGN_PASSWORD} --package=\${_deb} --repo-path=\${REPOPATH} --component=main --codename=\${_codename} --verbose
                                            done
                                        popd
                                    done
                                done
ENDSSH
                        """
                    }
                }
            }
        }

        stage('Sync repos to production') {
            steps {
                withCredentials([sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', usernameVariable: 'USER')]) {
                    sh """
                        ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com << 'ENDSSH'
                        set -x
                        set -e

                        cd /srv/repo-copy
                        REPO=pmm3-client
                        date +%s > /srv/repo-copy/version
                        RSYNC_TRANSFER_OPTS=" -avt --delete --delete-excluded --delete-after --progress"
                        rsync \${RSYNC_TRANSFER_OPTS} --exclude=*.sh --exclude=*.bak /srv/repo-copy/\${REPO}/* 10.30.9.32:/www/repo.percona.com/htdocs/\${REPO}/
                        rsync \${RSYNC_TRANSFER_OPTS} --exclude=*.sh --exclude=*.bak /srv/repo-copy/version 10.30.9.32:/www/repo.percona.com/htdocs/
                        cd -
ENDSSH
                    """
                }
            }
        }

        stage('Upload client to percona.com') {
            steps {
                withCredentials([sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', usernameVariable: 'USER')]) {
                    sh """
                        ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com << 'ENDSSH'
                            set -e

                            # Loop through both architectures
                            for ARCH_PATH in ${PATH_TO_CLIENT_AMD64} ${PATH_TO_CLIENT_ARM64}; do

                                cd /srv/UPLOAD/\${ARCH_PATH}/

                                PRODUCT=\$(echo \${ARCH_PATH} | awk -F '/' '{print \$3}')
                                RELEASE=\$(echo \${ARCH_PATH} | awk -F '/' '{print \$4}')
                                REVISION=\$(echo \${ARCH_PATH} | awk -F '/' '{print \$6}')

                                RELEASEDIR="/srv/UPLOAD/\${ARCH_PATH}/.tmp/\${PRODUCT}/\${RELEASE}"
                                rm -fr /srv/UPLOAD/\${ARCH_PATH}/.tmp
                                mkdir -p \${RELEASEDIR}
                                cp -av ./* \${RELEASEDIR}

                                #######################################
                                # create RedHat tar bundles           #
                                #######################################

                                cd \${RELEASEDIR}/binary/redhat
                                for _dist in *; do
                                    cd \${_dist}
                                    for _arch in *; do
                                        cd \${_arch}
                                        # don't create bundle if there's only 1 package inside directory
                                        NUM_PACKAGES=\$(find . -maxdepth 1 -type f -name '*.rpm' | wc -l)
                                        if [ \${NUM_PACKAGES} -gt 1 ]; then
                                            tar --owner=0 --group=0 -cf \${RELEASE}-r\${REVISION}-el\${_dist}-\${_arch}-bundle.tar *.rpm
                                        fi
                                        cd ..
                                    done
                                    cd ..
                                done

                                #######################################
                                # create Debian tar bundles           #
                                #######################################

                                cd \${RELEASEDIR}/binary/debian
                                for _dist in *; do
                                    cd \${_dist}
                                    for _arch in *; do
                                        cd \${_arch}
                                        # don't create bundle if there's only 1 package inside directory
                                        NUM_PACKAGES=\$(find . -maxdepth 1 -type f -name '*.deb' | wc -l)
                                        if [ \${NUM_PACKAGES} -gt 1 ]; then
                                            tar --owner=0 --group=0 -cf \${RELEASE}-r\${REVISION}-\${_dist}-\${_arch}-bundle.tar *.deb
                                        fi
                                        cd ..
                                    done
                                    cd ..
                                done

                                #######################################
                                # generate sha256sum for sources      #
                                #######################################

                                cd \${RELEASEDIR}/source/tarball
                                if [ -d source_tarball ]; then
                                    mv source_tarball/* ./
                                    rm -rf source_tarball
                                fi
                                for _tar in *tar.*; do
                                    sha256sum \${_tar} > \${_tar}.sha256sum
                                done

                                #######################################
                                # generate sha256sum for binary       #
                                #######################################

                                if [ -d \${RELEASEDIR}/binary/tarball ]; then
                                    if [ "\${ARCH_PATH}" == "${PATH_TO_CLIENT_AMD64}" ]; then
                                        ARCH_SUFFIX="x86_64"
                                    elif [ "\${ARCH_PATH}" == "${PATH_TO_CLIENT_ARM64}" ]; then
                                        ARCH_SUFFIX="aarch64"
                                    fi

                                    cd \${RELEASEDIR}/binary/tarball

                                    for _tar in *.tar.*; do
                                        # don't do it for symlinks (we have those in percona-agent)
                                        if [ ! -h \${_tar} ]; then
                                            # Rename the tarball with architecture-specific suffix
                                            TAR_NAME=\$(basename \${_tar} .tar.gz)-\${ARCH_SUFFIX}.tar.gz
                                            mv \${_tar} \${TAR_NAME}

                                            # Generate sha256sum for the renamed tarball
                                            sha256sum \${TAR_NAME} > \${TAR_NAME}.sha256sum
                                        fi
                                    done
                                fi

                                cd \${RELEASEDIR}/..

                                ln -s \${RELEASE} LATEST

                                cd /srv/UPLOAD/\${ARCH_PATH}/.tmp

                                rsync -avt -e "ssh -p 2222" --bwlimit=50000 --exclude="*yassl*" --progress \${PRODUCT} jenkins-deploy.jenkins-deploy.web.r.int.percona.com:/data/downloads/

                                rm -fr /srv/UPLOAD/\${ARCH_PATH}/.tmp
                            done
ENDSSH
                """
                }
            }
        }

        stage('Upload private client tarballs to percona.com') {
            steps {
                withCredentials([sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', usernameVariable: 'USER')]) {
                    sh """
                        ssh -o StrictHostKeyChecking=no -i ${KEY_PATH} ${USER}@repo.ci.percona.com << 'ENDSSH'
                            set -e
                            set -x

                            # Only process AMD64 architecture (private tarballs only exist for amd64)
                            cd /srv/UPLOAD/${PATH_TO_CLIENT_AMD64}/

                            # Create temporary directory for flat structure
                            TMPDIR="/srv/UPLOAD/${PATH_TO_CLIENT_AMD64}/.tmp-private"
                            rm -fr \${TMPDIR} && mkdir -p \${TMPDIR}

                            # Copy and process binary tarballs from different OS versions
                            for os_dir in binary.ol8 binary.ol9; do
                                if [ -f \${os_dir}/tarball/*.tar.gz ]; then
                                    # Get the tarball name
                                    _tar=\$(ls \${os_dir}/tarball/*.tar.gz)
                                    TAR_BASENAME=\$(basename \${_tar})

                                    # Rename with x86_64 suffix
                                    TAR_NAME=\$(basename \${TAR_BASENAME} .tar.gz)-x86_64.tar.gz

                                    # Copy to flat directory and generate checksum
                                    cp \${_tar} \${TMPDIR}/\${TAR_NAME}
                                    sha256sum \${TMPDIR}/\${TAR_NAME} > \${TMPDIR}/\${TAR_NAME}.sha256sum
                                fi
                            done

                            # Upload to private downloads area (flat structure)
                            rsync -avt -e "ssh -p 2222" --bwlimit=50000 --progress \${TMPDIR}/* jenkins-deploy.jenkins-deploy.web.r.int.percona.com:/data/downloads/private/pmm3-client-gssapi-tarballs/

                            # Cleanup
                            rm -fr \${TMPDIR}
ENDSSH
                """
                }
            }
        }

        stage('Set Docker Tag') {
            agent {
                label 'min-ol-9-x64'
            }
            steps {
                installDocker()
                withCredentials([usernamePassword(credentialsId: 'hub.docker.com', passwordVariable: 'PASS', usernameVariable: 'USER')]) {
                    sh """
                        sg docker -c "
                            echo "${PASS}" | docker login -u "${USER}" --password-stdin
                        "
                    """
                }
                sh """
                    echo ${VERSION} > VERSION
                    VERSION=\$(cat VERSION)
                    TOP_TAG=\$(cat VERSION | cut -d. -f1)
                    MID_TAG=\$(cat VERSION | cut -d. -f2)
                    MID_TAG="\$TOP_TAG.\$MID_TAG"
                    sg docker -c "
                        set -ex
                        # push pmm-server
                        docker buildx imagetools create \${SERVER_IMAGE} --tag percona/pmm-server:latest

                        docker buildx imagetools create \${SERVER_IMAGE} --tag percona/pmm-server:\${TOP_TAG}
                        docker buildx imagetools create \${SERVER_IMAGE} --tag percona/pmm-server:\${MID_TAG}
                        docker buildx imagetools create \${SERVER_IMAGE} --tag percona/pmm-server:\${VERSION}

                        docker buildx imagetools create \${SERVER_IMAGE} --tag perconalab/pmm-server:\${TOP_TAG}
                        docker buildx imagetools create \${SERVER_IMAGE} --tag perconalab/pmm-server:\${MID_TAG}
                        docker buildx imagetools create \${SERVER_IMAGE} --tag perconalab/pmm-server:\${VERSION}

                        docker pull --platform linux/amd64 percona/pmm-server:\${VERSION}
                        docker save percona/pmm-server:\${VERSION} | xz > pmm-server-\${VERSION}-amd64.docker
                        cp pmm-server-\${VERSION}-amd64.docker pmm-server-\${VERSION}.docker

                        docker pull --platform linux/arm64 percona/pmm-server:\${VERSION}
                        docker save percona/pmm-server:\${VERSION} | xz > pmm-server-\${VERSION}-arm64.docker

                        # push pmm-client
                        docker buildx imagetools create \${CLIENT_IMAGE} --tag percona/pmm-client:latest

                        docker buildx imagetools create \${CLIENT_IMAGE} --tag percona/pmm-client:\${TOP_TAG}
                        docker buildx imagetools create \${CLIENT_IMAGE} --tag percona/pmm-client:\${MID_TAG}
                        docker buildx imagetools create \${CLIENT_IMAGE} --tag percona/pmm-client:\${VERSION}

                        docker buildx imagetools create \${CLIENT_IMAGE} --tag perconalab/pmm-client:\${TOP_TAG}
                        docker buildx imagetools create \${CLIENT_IMAGE} --tag perconalab/pmm-client:\${MID_TAG}
                        docker buildx imagetools create \${CLIENT_IMAGE} --tag perconalab/pmm-client:\${VERSION}

                        docker pull --platform linux/amd64 percona/pmm-client:\${VERSION}
                        docker save percona/pmm-client:\${VERSION} | xz > pmm-client-\${VERSION}-amd64.docker

                        docker pull --platform linux/arm64 percona/pmm-client:\${VERSION}
                        docker save percona/pmm-client:\${VERSION} | xz > pmm-client-\${VERSION}-arm64.docker
                    "
                """
                withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: 'pmm-staging-slave', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                    sh '''
                        set -ex
                        aws s3 cp --only-show-errors pmm-server-${VERSION}.docker s3://percona-vm/pmm-server-${VERSION}.docker
                        aws s3 cp --only-show-errors pmm-server-${VERSION}-amd64.docker s3://percona-vm/pmm-server-${VERSION}-amd64.docker
                        aws s3 cp --only-show-errors pmm-server-${VERSION}-arm64.docker s3://percona-vm/pmm-server-${VERSION}-arm64.docker

                        aws s3 cp --only-show-errors pmm-client-${VERSION}-amd64.docker s3://percona-vm/pmm-client-${VERSION}-amd64.docker
                        aws s3 cp --only-show-errors pmm-client-${VERSION}-arm64.docker s3://percona-vm/pmm-client-${VERSION}-arm64.docker
                    '''
                }
                deleteDir()
            }
        }
        stage('Publish Docker image') {
            steps {
                withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: 'pmm-staging-slave', secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                    sh '''
                        set -ex
                        aws s3 cp --only-show-errors s3://percona-vm/pmm-server-${VERSION}.docker pmm-server-${VERSION}.docker
                        aws s3 cp --only-show-errors s3://percona-vm/pmm-server-${VERSION}-amd64.docker pmm-server-${VERSION}-amd64.docker
                        aws s3 cp --only-show-errors s3://percona-vm/pmm-server-${VERSION}-arm64.docker pmm-server-${VERSION}-arm64.docker

                        aws s3 cp --only-show-errors s3://percona-vm/pmm-client-${VERSION}-amd64.docker pmm-client-${VERSION}-amd64.docker
                        aws s3 cp --only-show-errors s3://percona-vm/pmm-client-${VERSION}-arm64.docker pmm-client-${VERSION}-arm64.docker
                    '''
                }
                withCredentials([sshUserPrivateKey(credentialsId: 'jenkins-deploy', keyFileVariable: 'KEY_PATH', usernameVariable: 'USER')]) {
                    sh '''
                        sha256sum pmm-server-${VERSION}.docker | tee pmm-server-${VERSION}.sha256sum
                        sha256sum pmm-server-${VERSION}-amd64.docker | tee pmm-server-${VERSION}-amd64.sha256sum
                        sha256sum pmm-server-${VERSION}-arm64.docker | tee pmm-server-${VERSION}-arm64.sha256sum

                        sha256sum pmm-client-${VERSION}-amd64.docker | tee pmm-client-${VERSION}-amd64.sha256sum
                        sha256sum pmm-client-${VERSION}-arm64.docker | tee pmm-client-${VERSION}-arm64.sha256sum

                        export UPLOAD_HOST=$(dig +short downloads-rsync-endpoint.int.percona.com @10.30.6.12 | tail -1)

                        ssh -p 2222 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} ${USER}@$UPLOAD_HOST "mkdir -p /data/downloads/pmm3/${VERSION}/docker"

                        scp -P 2222 -o ConnectTimeout=1 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} pmm-server-${VERSION}.docker pmm-server-${VERSION}.sha256sum ${USER}@$UPLOAD_HOST:/data/downloads/pmm3/${VERSION}/docker/
                        scp -P 2222 -o ConnectTimeout=1 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} pmm-server-${VERSION}-amd64.docker pmm-server-${VERSION}-amd64.sha256sum ${USER}@$UPLOAD_HOST:/data/downloads/pmm3/${VERSION}/docker/
                        scp -P 2222 -o ConnectTimeout=1 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} pmm-server-${VERSION}-arm64.docker pmm-server-${VERSION}-arm64.sha256sum ${USER}@$UPLOAD_HOST:/data/downloads/pmm3/${VERSION}/docker/

                        scp -P 2222 -o ConnectTimeout=1 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} pmm-client-${VERSION}-amd64.docker pmm-client-${VERSION}-amd64.sha256sum ${USER}@$UPLOAD_HOST:/data/downloads/pmm3/${VERSION}/docker/
                        scp -P 2222 -o ConnectTimeout=1 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} pmm-client-${VERSION}-arm64.docker pmm-client-${VERSION}-arm64.sha256sum ${USER}@$UPLOAD_HOST:/data/downloads/pmm3/${VERSION}/docker/

                        ssh -p 2222 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -i ${KEY_PATH} ${USER}@$UPLOAD_HOST "ls -l /data/downloads/pmm3/${VERSION}/docker"
                    '''
                }
                deleteDir()
            }
        }
        stage('Refresh website') {
            steps {
                sh """
                    until curl https://www.percona.com/admin/config/percona/percona_downloads/crawl_directory > /tmp/crawler; do
                        tail /tmp/crawler
                        sleep 10
                    done
                    tail /tmp/crawler
                """
            }
        }
        stage('Set git release tags') {
            steps {
                deleteDir()
                withCredentials([sshUserPrivateKey(credentialsId: 'GitHub SSH Key', keyFileVariable: 'SSHKEY', passphraseVariable: '', usernameVariable: '')]) {
                    sh '''
                        # This step must never cause the pipeline to fail, so that we can create tags outside of it
                        set +e
                        curl -o create-tags https://raw.githubusercontent.com/percona/pmm/pmm-${VERSION}/build/scripts/create-tags || :
                        if [ -f create-tags ]; then
                            chmod +x create-tags
                            bash -E "$(pwd)/create-tags"
                        fi
                    '''
                }
            }
        }        
        stage('Create release notes short link') {
            steps {
                // per.co.na/pmm/<version> points to the release notes; the post-release job checks it (PMM-T2201).
                catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') {
                    withCredentials([string(credentialsId: 'SHORTIO_API_KEY', variable: 'SHORTIO_API_KEY')]) {
                        sh '''
                            set +x
                            if ! echo "${VERSION}" | grep -Eq '^[0-9]+[.][0-9]+[.][0-9]+$'; then
                                echo "${VERSION} is not X.Y.Z and its release notes page has another name: create per.co.na/pmm/${VERSION} by hand"
                                exit 0
                            fi
                            SHORT_PATH="pmm/${VERSION}"
                            TARGET="https://docs.percona.com/percona-monitoring-and-management/3/release-notes/${VERSION}.html"
                            code=$(curl -sS --max-time 30 -o expand.json -w '%{http_code}' -H "authorization: ${SHORTIO_API_KEY}" "https://api.short.io/links/expand?domain=per.co.na&path=${SHORT_PATH}")
                            if [ "${code}" = "200" ]; then
                                echo "per.co.na/${SHORT_PATH} already exists"
                            elif [ "${code}" = "404" ]; then
                                body=$(printf '{"domain":"per.co.na","path":"%s","originalURL":"%s","title":"PMM %s release notes"}' "${SHORT_PATH}" "${TARGET}" "${VERSION}")
                                code=$(curl -sS --max-time 30 -o create.json -w '%{http_code}' -X POST -H "authorization: ${SHORTIO_API_KEY}" -H 'content-type: application/json' -d "${body}" https://api.short.io/links)
                                if [ "${code}" != "200" ]; then
                                    echo "Short.io returned HTTP ${code} when creating per.co.na/${SHORT_PATH}:"
                                    cat create.json
                                    exit 1
                                fi
                                echo "Created per.co.na/${SHORT_PATH}"
                            else
                                echo "Short.io returned HTTP ${code} when looking up per.co.na/${SHORT_PATH}:"
                                cat expand.json
                                exit 1
                            fi
                            location=$(curl -sS --max-time 30 -o /dev/null -w '%{redirect_url}' "https://per.co.na/${SHORT_PATH}")
                            echo "per.co.na/${SHORT_PATH} -> ${location}"
                            if [ "${location}" != "${TARGET}" ]; then
                                echo "Expected ${TARGET}: fix the link in Short.io"
                                exit 1
                            fi
                        '''
                    }
                }
            }
        }
        stage('Scan Image for Vulnerabilities') {
            steps {
                script {
                    imageScan = build job: 'pmm3-image-scanning', propagate: false, parameters: [
                        string(name: 'PMM_CLIENT_IMAGE', value: "perconalab/pmm-client:${VERSION}"),
                        string(name: 'PMM_SERVER_IMAGE', value: "perconalab/pmm-server:${VERSION}"),
                        booleanParam(name: 'USE_ONDEMAND', value: true),
                        booleanParam(name: 'REQUIRE_MULTIARCH', value: true)
                    ]

                    env.SCAN_REPORT_URL = ""
                    if (imageScan.result == 'SUCCESS') {
                        copyArtifacts filter: 'trivy-*-report-*.*', projectName: 'pmm3-image-scanning'
                        sh '''
                            for report in trivy-*-report-*.*; do
                                [ -e "${report}" ] || continue
                                mv "${report}" "${report%.*}-${VERSION}.${report##*.}"
                            done
                        '''
                        archiveArtifacts "trivy-*-report-*-${VERSION}.*"
                        env.SCAN_REPORT_URL = "${BUILD_URL}artifact/"
                    }
                }
            }
        }
    }
    post {
        always {
            deleteDir()
        }
        success {
            slackSend botUser: true, channel: '#pmm', color: '#00FF00', message: "[${JOB_NAME}]: PMM ${VERSION} was released! :rocket:\nBuild URL: ${BUILD_URL}\nCVE Scan Report: ${env.SCAN_REPORT_URL}"
            slackSend botUser: true, channel: '#releases', color: '#00FF00', message: "[${JOB_NAME}]: PMM ${VERSION} was released! :rocket:\nBuild URL: ${BUILD_URL}\nCVE Scan Report: ${env.SCAN_REPORT_URL}"
            slackSend botUser: true, channel: '#pmm-internal', color: '#00FF00', message: "[${JOB_NAME}]: PMM ${VERSION} was released! :rocket:\nBuild URL: ${BUILD_URL}\nCVE Scan Report: ${env.SCAN_REPORT_URL}"
            // Its checks that need the Version Service and Helm release PRs merged wait for them.
            build job: 'pmm3-post-release-testing', wait: false, parameters: [
                string(name: 'PMM_VERSION', value: params.VERSION),
            ]
        }
        failure {
            slackSend botUser: true, channel: '#pmm-internal', color: '#FF0000', message: "[${JOB_NAME}]: PMM ${VERSION} release failed \nBuild URL: ${BUILD_URL}"
        }
    }
}
