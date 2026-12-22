library changelog: false, identifier: 'lib@hetzner', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

// master builds (PSMDB-2320). same flow as percona-server-for-mongodb-9.0.groovy, plus:
//   PLATFORMS            -> which distros to build this run; the schedule (yml) picks them
//   SCHEDULE             -> name of the schedule line; skip when nothing new since its last green run
//   version              -> read from .bazelrc.target_mongo_version, release 0.<date>.<build>.g<sha7>
//   KEEP_VERSIONS        -> old versions are pruned from the yum repo and downloads TESTING
//                           (apt does it itself via Limit in the repo conf; the repo is made by
//                           rel.cd create-new-repos, not by this job)
//
//   runnerImage(distro)  -> docker hub ref for the rbe runner (multi-arch, tag <distro>-master)
//   withRBE { }          -> mints/rotates the oidc jwt, exports PSMDB_RBE_* into the container
// binding vars (no def), so methods and when{} closures both see them
ALL_PLATFORMS = ['ol8', 'ol9', 'ol10', 'al2023', 'jammy', 'noble', 'resolute', 'bookworm', 'trixie']
RPM_PLATFORMS = ['ol8', 'ol9', 'ol10', 'al2023']
DEB_PLATFORMS = ['jammy', 'noble', 'resolute', 'bookworm', 'trixie']

// PLATFORMS is filled in by the 'Resolve version' stage (normalised, space separated)
boolean want(String platform) {
    return env.BUILD_NEEDED == 'yes' && (env.PSMDB_BUILD_PLATFORMS ?: '').tokenize(' ').contains(platform)
}

boolean wantAny(List<String> platforms) {
    for (String p : platforms) {
        if (want(p)) {
            return true
        }
    }
    return false
}

String s3Endpoint() {
    return (params.CLOUD == 'AWS') ? '--endpoint-url https://s3.amazonaws.com' : '--endpoint-url https://fsn1.your-objectstorage.com'
}

String s3Stash() {
    return (params.CLOUD == 'AWS') ? 'AWS_STASH' : 'HTZ_STASH'
}

// KEY=value line from a properties-style text, '' if missing
@NonCPS
String propValue(String text, String key) {
    for (String line : text.split('\n')) {
        if (line.startsWith(key + '=')) {
            return line.substring(key.length() + 1).trim()
        }
    }
    return ''
}

// last green run per schedule: s3://.../percona-server-mongodb/psmdbmaster/<schedule>.last_successful
String stateUrl(String schedule) {
    return "s3://percona-jenkins-artifactory/percona-server-mongodb/psmdbmaster/${schedule}.last_successful"
}

// saves the commit and time of this run for SCHEDULE, read back by 'Resolve version'.
// a bookkeeping failure only makes the build UNSTABLE
void recordScheduleRun() {
    String schedule = params.SCHEDULE.trim()
    if (!schedule) {
        return
    }
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: s3Stash(), secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        int rc = sh(returnStatus: true, script: """
            set -eu
            cat > last_successful <<EOF
BRANCH_NAME=${params.GIT_BRANCH}
COMMIT_ID=${env.PSMDB_BUILD_COMMIT}
EPOCH=\$(date -u +%s)
VERSION=${env.PSMDB_BUILD_VERSION}-${env.PSMDB_BUILD_RELEASE}
PLATFORMS=${env.PSMDB_BUILD_PLATFORMS}
EOF
            AWS_RETRY_MODE=standard AWS_MAX_ATTEMPTS=10 aws s3 cp last_successful ${stateUrl(schedule)} ${s3Endpoint()} --cli-connect-timeout 60 --cli-read-timeout 120
            cat last_successful
        """)
        if (rc != 0) {
            echo "WARN: ${schedule} bookkeeping failed (rc=${rc}); marking build UNSTABLE"
            currentBuild.result = 'UNSTABLE'
        }
    }
}

// runs a script from this file on repo.ci, or on the downloads host behind it (hop), fed
// through ssh stdin so it needs no quoting across the ssh layers. on repo.ci the sign
// password goes in as the first line of that stdin, never on a command line.
void runOnRepoCi(String scriptName, String scriptBody, String args, boolean hopToDownloads = false) {
    def nodeLabel = (params.CLOUD == 'Hetzner') ? 'launcher-x64' : 'micro-amazon'
    node(nodeLabel) {
        writeFile file: scriptName, text: scriptBody
        String remote = hopToDownloads ?
            "ssh -p 2222 jenkins-deploy.jenkins-deploy.web.r.int.percona.com bash -s -- ${args}" :
            "bash -s -- ${args}"
        withCredentials([string(credentialsId: 'SIGN_PASSWORD', variable: 'SIGN_PASSWORD'),
                         sshUserPrivateKey(credentialsId: 'repo.ci.percona.com', keyFileVariable: 'KEY_PATH', usernameVariable: 'USER')]) {
            sh """#!/bin/bash
                set -eo pipefail
                cat /etc/hosts > ./hosts
                echo '10.30.6.9 repo.ci.percona.com' >> ./hosts
                sudo cp ./hosts /etc || true
                {
                    if [ "${hopToDownloads}" != "true" ]; then
                        printf 'SIGN_PASSWORD=%q\\n' "\${SIGN_PASSWORD}"
                    fi
                    cat ${scriptName}
                } | ssh -o StrictHostKeyChecking=no -i "\${KEY_PATH}" "\${USER}@repo.ci.percona.com" '${remote}'
            """
        }
        sh "rm -f ${scriptName}"
    }
}

// keeps the newest KEEP versions in every yum dir of REPO/COMPONENT, then re-publishes
// yum like sync2ProdAutoBuild does. holds the same publish lock as sync2ProdAutoBuild.
PRUNE_YUM_SH = '''
set -euo pipefail
REPO=$1 COMPONENT=$2 KEEP=$3
exec 9>>/srv/repo-copy/.publish-locks/${REPO}.lock
flock -w 5400 9
base=/srv/repo-copy/${REPO}/yum/${COMPONENT}
[ -d "${base}" ] || { echo "no ${base}, nothing to prune"; exit 0; }
changed=0
for dir in "${base}"/*/RPMS/* "${base}"/*/SRPMS; do
    [ -d "${dir}" ] || continue
    declare -A ver_of=()
    for f in "${dir}"/*.rpm; do
        [ -e "${f}" ] || continue
        ver_of["${f}"]=$(rpm -qp --nosignature --qf '%{VERSION}-%{RELEASE}' "${f}")
    done
    [ ${#ver_of[@]} -gt 0 ] || continue
    mapfile -t old < <(printf '%s\\n' "${ver_of[@]}" | sort -uV | head -n -"${KEEP}")
    if [ ${#old[@]} -gt 0 ]; then
        for f in "${!ver_of[@]}"; do
            for v in "${old[@]}"; do
                if [ "${ver_of[${f}]}" = "${v}" ]; then
                    rm -v "${f}"
                fi
            done
        done
        createrepo --update "${dir}"
        rm -f "${dir}/repodata/repomd.xml.asc"
        gpg --detach-sign --armor --passphrase "${SIGN_PASSWORD}" "${dir}/repodata/repomd.xml"
        changed=1
    fi
    unset ver_of
done
if [ ${changed} = 1 ]; then
    date +%s > /srv/repo-copy/version
    rsync -avt --bwlimit=50000 --delete --progress --exclude=.nfs* --exclude=rsync-* --exclude=*.bak \\
        "${base}/" "10.30.9.32:/www/repo.percona.com/htdocs/${REPO}/yum/${COMPONENT}/"
    rsync -avt --bwlimit=50000 --delete --progress --exclude=.nfs* --exclude=rsync-* --exclude=*.bak \\
        /srv/repo-copy/version 10.30.9.32:/www/repo.percona.com/htdocs/
fi
'''

// downloads TESTING: tarball names are percona-server-mongodb-<ver>-<rel>-<flavour>, rel is
// 0.<date>.<build>.g<sha>. keep the newest KEEP versions of every flavour (arch, glibc,
// -minimal), sorted by name, not mtime. files of other shapes are left alone.
PRUNE_TARBALLS_SH = '''
set -euo pipefail
DIR=$1 KEEP=$2
cd "${DIR}"
ls -1 | sed -nE 's/^percona-server-mongodb-([0-9.]+-0\\.[0-9]+\\.[0-9]+\\.g[0-9a-f]+)-(.+)$/\\2 \\1/p' \\
    | sort -k1,1 -k2,2V -u \\
    | awk -v keep="${KEEP}" '{ v[$1] = v[$1] " " $2; n[$1]++ }
        END { for (f in v) { split(substr(v[f], 2), a, " "); for (i = 1; i <= n[f] - keep; i++) print a[i], f } }' \\
    | while read -r ver flavour; do
        rm -v "percona-server-mongodb-${ver}-${flavour}"
    done
'''

String runnerImage(String distro) {
    return "docker.io/perconalab/psmdb-rbe:${distro}-master"
}

def withRBE(Closure body) {
    def baseFlags = (params.PSMDB_RBE_BAZEL_FLAGS ?: '').trim()
    def ciMetadata = [
        "--build_metadata=BUILD_URL=${env.BUILD_URL}",
        "--build_metadata=BUILD_NUMBER=${env.BUILD_NUMBER}",
        "--build_metadata=JOB_NAME=${env.JOB_NAME}",
        "--build_metadata=ROLE=CI"
    ].join(' ')
    def augmentedFlags = "${baseFlags} ${ciMetadata}".trim()

    // the cred helper in the container can't refresh the jwt past its exp, so
    // builds longer than the ~2h oidc ttl fail mid-build. re-mint it every 50 min
    // into a file the helper reads; build signals done via a flag file.
    // the env token stays as fallback.
    def tokenDir  = "${env.WORKSPACE}/.psmdb_rbe"
    def tokenFile = "${tokenDir}/token"
    def doneFlag  = "${tokenDir}/build.done"

    sh "mkdir -p ${tokenDir} && rm -f ${tokenFile} ${doneFlag}"

    withCredentials([
        string(
            credentialsId: params.PSMDB_RBE_OIDC_CREDENTIALS_ID,
            variable: 'PSMDB_RBE_JENKINS_TOKEN'
        )
    ]) {
        withEnv([
            "PSMDB_RBE_OIDC_ISSUER=${params.PSMDB_RBE_OIDC_ISSUER}",
            "PSMDB_RBE_OIDC_CONNECTOR_ID=${params.PSMDB_RBE_OIDC_CONNECTOR_ID}",
            "PSMDB_RBE_BAZEL_FLAGS=${augmentedFlags}",
            "PSMDB_RBE_JENKINS_TOKEN_FILE=${tokenFile}"
        ]) {
            // seed a token so the first build action has one before the loop writes
            sh '''
                set -e
                umask 077
                printf '%s' "$PSMDB_RBE_JENKINS_TOKEN" > "${PSMDB_RBE_JENKINS_TOKEN_FILE}.tmp"
                mv "${PSMDB_RBE_JENKINS_TOKEN_FILE}.tmp" "${PSMDB_RBE_JENKINS_TOKEN_FILE}"
            '''

            parallel(
                'token-refresh': {
                    timeout(time: 24, unit: 'HOURS') {
                        // one sh step per 50 min: write the token, then poll the done
                        // flag inside the shell. jenkins steps in the loop (waitUntil,
                        // sleep+fileExists) flood the log and bury the build output.
                        // the shebang drops jenkins' default -x, so the loop prints
                        // nothing. exit 42 = done, picked up within 30s.
                        boolean done = false
                        while (!done) {
                            withCredentials([
                                string(
                                    credentialsId: params.PSMDB_RBE_OIDC_CREDENTIALS_ID,
                                    variable: 'TOK'
                                )
                            ]) {
                                int rc = sh(returnStatus: true, script: """#!/bin/sh
                                    [ -f '${doneFlag}' ] && exit 42
                                    umask 077
                                    printf '%s' "\$TOK" > '${tokenFile}.tmp' && mv '${tokenFile}.tmp' '${tokenFile}'
                                    i=0
                                    while [ \$i -lt 100 ]; do
                                        [ -f '${doneFlag}' ] && exit 42
                                        sleep 30
                                        i=\$((i + 1))
                                    done
                                    exit 0
                                """)
                                done = (rc == 42)
                            }
                        }
                    }
                },
                'build-task': {
                    try {
                        body()
                    } finally {
                        sh "touch ${doneFlag}"
                    }
                },
                failFast: true
            )
        }
    }
}

void buildStage(String DOCKER_OS, String STAGE_PARAM, boolean RBE_ENABLED = false) {
    String dockerEnvFlags = ""
    if (RBE_ENABLED) {
        dockerEnvFlags = "-e PSMDB_RBE_JENKINS_TOKEN -e PSMDB_RBE_JENKINS_TOKEN_FILE -e PSMDB_RBE_OIDC_ISSUER -e PSMDB_RBE_OIDC_CONNECTOR_ID -e PSMDB_RBE_BAZEL_FLAGS"
    }
    // retry only rbe infra failures (action timeout, grpc errors), not real compile errors
    int attempts = RBE_ENABLED ? 3 : 1
    for (int attempt = 1; attempt <= attempts; attempt++) {
        int rc = sh(returnStatus: true, script: """#!/bin/bash
        set -e -o pipefail
        set -o xtrace
        ls -laR ./
        # save the props file before wiping test/
        if [ -f test/percona-server-mongodb-90.properties ]; then
            cp test/percona-server-mongodb-90.properties percona-server-mongodb-90.properties.backup
        fi
        rm -rf test/*
        mkdir -p test
        # put it back after the wipe
        if [ -f percona-server-mongodb-90.properties.backup ]; then
            mv percona-server-mongodb-90.properties.backup test/percona-server-mongodb-90.properties
        fi
        wget \$(echo ${GIT_REPO} | sed -re 's|github.com|raw.githubusercontent.com|; s|\\.git\$||')/${env.PSMDB_BUILD_COMMIT}/percona-packaging/scripts/psmdb_builder.sh -O psmdb_builder.sh
        pwd -P
        ls -laR
        export build_dir=\$(pwd -P)
        docker run ${dockerEnvFlags} -u root -v \${build_dir}:\${build_dir} ${DOCKER_OS} sh -c "
            set -o xtrace
            cd \${build_dir}
            ls -laR ./
            bash -x ./psmdb_builder.sh --builddir=\${build_dir}/test --install_deps=1
            bash -x ./psmdb_builder.sh --builddir=\${build_dir}/test --repo=${GIT_REPO} --branch=${GIT_BRANCH} --psm_ver=${env.PSMDB_BUILD_VERSION} --psm_release=${env.PSMDB_BUILD_RELEASE} ${STAGE_PARAM}" 2>&1 | tee rbe_build.log
        """)
        if (rc == 0) {
            return
        }
        boolean infra = sh(returnStatus: true, script: "grep -qE 'failed due to timeout after|DEADLINE_EXCEEDED|UNAVAILABLE' rbe_build.log") == 0
        if (!infra || attempt == attempts) {
            error("build failed, exit code ${rc}")
        }
        echo "rbe infra failure, retry ${attempt}/${attempts}"
    }
}

void cleanUpWS() {
    sh """
        sudo rm -rf ./*
    """
}

// pins commit, platforms, version and release for the whole run, and decides
// whether a scheduled run has anything to do. kept out of pipeline {}: the
// declarative closure compiles into one method and hits the jvm 64k limit.
void resolveBuild() {
    // pin the head commit once; every stage builds this one
    String commit = sh(returnStdout: true, script: "git ls-remote --heads ${params.GIT_REPO} refs/heads/${params.GIT_BRANCH} | awk '{print \$1}'").trim()
    if (!(commit ==~ /[0-9a-f]{40}/)) {
        error("can't resolve ${params.GIT_BRANCH} on ${params.GIT_REPO}: '${commit}'")
    }
    env.PSMDB_BUILD_COMMIT = commit

    List<String> platforms = params.PLATFORMS.tokenize(' ,')
    if (platforms == ['all']) {
        platforms = ALL_PLATFORMS
    }
    List<String> unknown = platforms.findAll { !ALL_PLATFORMS.contains(it) }
    if (unknown || !platforms) {
        error("bad PLATFORMS '${params.PLATFORMS}', known: ${ALL_PLATFORMS.join(' ')}")
    }
    env.PSMDB_BUILD_PLATFORMS = platforms.join(' ')
    // the prune scripts take KEEP as is; 0 would remove everything
    if (!(params.KEEP_VERSIONS.trim() ==~ /[1-9]\d*/)) {
        error("KEEP_VERSIONS must be 1 or more: '${params.KEEP_VERSIONS}'")
    }

    String version = params.PSMDB_VERSION.trim()
    if (!version) {
        String raw = params.GIT_REPO.replaceAll('github.com', 'raw.githubusercontent.com').replaceAll(/\.git$/, '')
        version = sh(returnStdout: true, script: """
            set -o pipefail
            curl -fsSL ${raw}/${commit}/.bazelrc.target_mongo_version | sed -nE 's/.*--define=MONGO_VERSION=([0-9]+\\.[0-9]+\\.[0-9]+).*/\\1/p'
        """).trim()
        if (!(version ==~ /\d+\.\d+\.\d+/)) {
            error("can't read MONGO_VERSION from .bazelrc.target_mongo_version at ${commit}: '${version}'")
        }
    }
    env.PSMDB_BUILD_VERSION = version
    String release = params.PSMDB_RELEASE.trim()
    if (!release) {
        String day = sh(returnStdout: true, script: 'date -u +%Y%m%d').trim()
        release = "0.${day}.${env.BUILD_NUMBER}.g${commit.substring(0, 7)}"
    }
    env.PSMDB_BUILD_RELEASE = release

    env.BUILD_NEEDED = 'yes'
    String schedule = params.SCHEDULE.trim()
    if (schedule) {
        withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: s3Stash(), secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
            // a missing state file (first run) means build
            String last = sh(returnStdout: true, script: """
                rm -f last_successful
                AWS_RETRY_MODE=standard AWS_MAX_ATTEMPTS=10 aws s3 cp ${stateUrl(schedule)} last_successful ${s3Endpoint()} --cli-connect-timeout 60 --cli-read-timeout 120 >&2 || true
                [ -f last_successful ] && cat last_successful || true
            """).trim()
            String lastCommit = propValue(last, 'COMMIT_ID')
            long lastEpoch = Long.parseLong(propValue(last, 'EPOCH') ?: '0')
            long now = Long.parseLong(sh(returnStdout: true, script: 'date -u +%s').trim())
            // 6h slack so a timer firing a bit early still counts as a full interval
            long minAge = Long.parseLong(params.MIN_INTERVAL_DAYS.trim() ?: '0')
            if (lastCommit == commit) {
                env.BUILD_NEEDED = 'no'
                env.SKIP_REASON = "${schedule}: ${commit.substring(0, 7)} already built"
            } else if (now - lastEpoch < minAge * 86400 - 6 * 3600) {
                env.BUILD_NEEDED = 'no'
                env.SKIP_REASON = "${schedule}: last green run is younger than ${minAge} days"
            }
        }
    }
    if (env.BUILD_NEEDED == 'yes') {
        currentBuild.description = "${env.PSMDB_BUILD_VERSION}-${env.PSMDB_BUILD_RELEASE} [${env.PSMDB_BUILD_PLATFORMS}]" + (schedule ? " (${schedule})" : '')
    } else {
        currentBuild.description = "skipped, ${env.SKIP_REASON}"
        currentBuild.result = 'NOT_BUILT'
    }
    echo "commit ${commit}, ${env.PSMDB_BUILD_VERSION}-${env.PSMDB_BUILD_RELEASE}, platforms: ${env.PSMDB_BUILD_PLATFORMS}, build needed: ${env.BUILD_NEEDED}"
}

// one platform stage: srpm/source_deb/source_tarball in, rpm/deb/tarball out
void buildPlatform(String distro, String flag, String src, String dst, String stashPath) {
    cleanUpWS()
    unstash 'psmdb-properties'
    popArtifactFolder(params.CLOUD, src, stashPath)
    withRBE {
        buildStage(runnerImage(distro), flag, true)
    }
    pushArtifactFolder(params.CLOUD, dst, stashPath)
}

def AWS_STASH_PATH

pipeline {
    agent {
        label params.CLOUD == 'AWS' ? 'micro-amazon' : 'launcher-x64'
    }
    parameters {
        choice(
            choices: ['Hetzner','AWS'],
            description: 'Cloud infra for build',
            name: 'CLOUD')
        string(
            defaultValue: 'https://github.com/percona/percona-server-mongodb.git',
            description: 'URL for  percona-server-mongodb repository',
            name: 'GIT_REPO')
        string(
            defaultValue: 'master',
            description: 'Branch for percona-server-mongodb repository (a branch, not a tag or sha: the build pins its head commit)',
            name: 'GIT_BRANCH')
        string(
            defaultValue: 'all',
            description: 'Platforms to build, space or comma separated, or "all": ol8 ol9 ol10 al2023 jammy noble resolute bookworm trixie. Each one is its packages (both arches where 9.0 has them) and its binary tarball.',
            name: 'PLATFORMS')
        string(
            defaultValue: '',
            description: 'Schedule name, set by the timer (e.g. biweekly). Non-empty: skip the build when the branch head is the one its last green run built, or that run is younger than MIN_INTERVAL_DAYS. Empty (manual run): always build.',
            name: 'SCHEDULE')
        string(
            defaultValue: '0',
            description: 'With SCHEDULE: minimum days since its last green run',
            name: 'MIN_INTERVAL_DAYS')
        string(
            defaultValue: '',
            description: 'PSMDB version. Empty: read from .bazelrc.target_mongo_version of the commit being built',
            name: 'PSMDB_VERSION')
        string(
            defaultValue: '',
            description: 'PSMDB release. Empty: 0.<YYYYMMDD>.<BUILD_NUMBER>.g<sha7>',
            name: 'PSMDB_RELEASE')
        string(
            defaultValue: 'psmdbmaster',
            description: 'PSMDB repo name',
            name: 'PSMDB_REPO')
        choice(
            choices: 'experimental\ntesting\nlaboratory',
            description: 'Repo component to push packages to',
            name: 'COMPONENT')
        string(
            defaultValue: '2',
            description: 'Versions to keep per platform in the repo and in downloads TESTING; older ones are removed after the push',
            name: 'KEEP_VERSIONS')
        choice(
            name: 'TESTS',
            choices: ['no', 'yes'],
            description: 'Run functional tests on packages and tarballs after building')
        // rbe params, read by percona-packaging + credential_helper.py.
        // empty PSMDB_RBE_BAZEL_FLAGS turns rbe off and builds locally.
        string(
            defaultValue: 'PSMDB-RBE-OIDC',
            description: 'Jenkins credentialsId of the OIDC token credential (audience=bazel-jenkins). The credential type must be "OpenID Connect ID token" issued by the OIDC Provider plugin.',
            name: 'PSMDB_RBE_OIDC_CREDENTIALS_ID')
        string(
            defaultValue: 'https://bb.psmdb.percona.com:5556',
            description: 'Dex issuer URL the credential_helper exchanges the Jenkins OIDC token against (RFC 8693 token-exchange).',
            name: 'PSMDB_RBE_OIDC_ISSUER')
        // dex connector_id for the token-exchange grant; must match dex.yaml
        string(
            defaultValue: 'jenkins-psmdb-rbe',
            description: 'Dex connector_id form field for the token-exchange grant. Must match `connectors[].id` in dex.yaml.',
            name: 'PSMDB_RBE_OIDC_CONNECTOR_ID')
        string(
            defaultValue: '--config=psmdb_buildfarm --remote_executor=grpcs://bb.psmdb.percona.com:8981 --remote_cache=grpcs://bb.psmdb.percona.com:8981 --bes_backend=grpcs://bb.psmdb.percona.com:1985 --bes_results_url=https://bb.psmdb.percona.com:7986/bazel-invocations/ --credential_helper=bb.psmdb.percona.com=%workspace%/bazel/wrapper_hook/credential_helper.py --jobs=132',
            description: 'Bazel flags injected by percona-packaging into the bazel build command line. Leave empty to disable RBE.',
            name: 'PSMDB_RBE_BAZEL_FLAGS')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps ()
    }
    stages {
        stage('Resolve version') {
            steps {
                resolveBuild()
            }
        }
        stage('Create PSMDB source tarball') {
            when {
                beforeAgent true
                expression { env.BUILD_NEEDED == 'yes' }
            }
            agent {
                label params.CLOUD == 'AWS' ? 'docker' : 'docker-x64'
            }
            steps {
                slackNotify("#releases-ci", "#00FF00", "[${JOB_NAME}]: starting build for ${GIT_BRANCH}@${env.PSMDB_BUILD_COMMIT.substring(0, 7)} [${env.PSMDB_BUILD_PLATFORMS}] - [${BUILD_URL}]")
                cleanUpWS()
                script {
                    // source tarball doesn't run bazel, so no rbe needed
                    buildStage(runnerImage('oraclelinux-8'), "--get_sources=1")
                }
                sh '''
                   # use the 90 props file; if the build wrote a different name, copy it to 90
                   if [ ! -f test/percona-server-mongodb-90.properties ]; then
                       OTHER=$(ls test/percona-server-mongodb-*.properties 2>/dev/null | head -1)
                       if [ -n "$OTHER" ]; then
                           cp "$OTHER" test/percona-server-mongodb-90.properties
                       else
                           echo "No percona-server-mongodb-*.properties found in test/"
                           ls -la test/ || true
                           exit 1
                       fi
                   fi
                   REPO_UPLOAD_PATH=$(grep "UPLOAD" test/percona-server-mongodb-90.properties | cut -d = -f 2 | sed "s:$:${BUILD_NUMBER}:")
                   AWS_STASH_PATH=$(echo ${REPO_UPLOAD_PATH} | sed  "s:UPLOAD/experimental/::")
                   echo ${REPO_UPLOAD_PATH} > uploadPath
                   echo ${AWS_STASH_PATH} > awsUploadPath
                   cat test/percona-server-mongodb-90.properties
                   cat uploadPath
                   cat awsUploadPath
                '''
                script {
                    AWS_STASH_PATH = sh(returnStdout: true, script: "cat awsUploadPath").trim()
                }
                // the builder clones the branch, not the sha; stop if it moved since 'Resolve version'
                sh """
                    built=\$(sed -n 's/^REVISION_LONG=//p' test/percona-server-mongodb-90.properties)
                    if [ "\${built}" != "${env.PSMDB_BUILD_COMMIT}" ]; then
                        echo "ERROR: ${GIT_BRANCH} moved: sources are \${built}, release says ${env.PSMDB_BUILD_COMMIT}. Rerun."
                        exit 1
                    fi
                """
                stash includes: 'uploadPath', name: 'uploadPath'
                stash includes: 'test/percona-server-mongodb-90.properties', name: 'psmdb-properties'
                pushArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                uploadTarballfromAWS(params.CLOUD, "source_tarball/", AWS_STASH_PATH, 'source')
            }
        }
        stage('Build PSMDB generic source packages') {
            when {
                beforeAgent true
                expression { env.BUILD_NEEDED == 'yes' }
            }
            parallel {
                stage('Build PSMDB generic source rpm') {
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        cleanUpWS()
                        unstash 'psmdb-properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            // src_rpm is just rpmbuild, no bazel -> no rbe needed
                            buildStage(runnerImage('oraclelinux-8'), "--build_src_rpm=1")
                        }

                        pushArtifactFolder(params.CLOUD, "srpm/", AWS_STASH_PATH)
                        uploadRPMfromAWS(params.CLOUD, "srpm/", AWS_STASH_PATH)
                    }
                }
                stage('Build PSMDB generic source deb') {
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        cleanUpWS()
                        unstash 'psmdb-properties'
                        popArtifactFolder(params.CLOUD, "source_tarball/", AWS_STASH_PATH)
                        script {
                            // src_deb is just dpkg-buildpackage -S, no bazel -> no rbe needed.
                            // needs a debian runner for dch/dpkg-dev; ubuntu-jammy by default
                            buildStage(runnerImage('ubuntu-jammy'), "--build_src_deb=1")
                        }
                        pushArtifactFolder(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                        uploadDEBfromAWS(params.CLOUD, "source_deb/", AWS_STASH_PATH)
                    }
                }
            }  //parallel
        } // stage
        stage('Build PSMDB RPMs/DEBs/Binary tarballs') {
            parallel {
                // everything below runs bazel, so wrap in withRBE and pass rbe=true
                stage('Oracle Linux 8(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('ol8') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('oraclelinux-8', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 8(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('ol8') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('oraclelinux-8', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 9(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('ol9') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('oraclelinux-9', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 9(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('ol9') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('oraclelinux-9', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 10(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('ol10') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('oraclelinux-10', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 10(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('ol10') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('oraclelinux-10', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Amazon Linux 2023(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('al2023') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('amazonlinux-2023', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Amazon Linux 2023(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('al2023') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('amazonlinux-2023', '--build_rpm=1', 'srpm/', 'rpm/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Jammy(22.04)(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('jammy') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('ubuntu-jammy', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Jammy(22.04)(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('jammy') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('ubuntu-jammy', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Noble(24.04)(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('noble') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('ubuntu-noble', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Noble(24.04)(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('noble') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('ubuntu-noble', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Resolute(26.04)(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('resolute') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('ubuntu-resolute', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Resolute(26.04)(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('resolute') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('ubuntu-resolute', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Debian Bookworm(12)(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('bookworm') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('debian-bookworm', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Debian Trixie(13)(x86_64)') {
                    when {
                        beforeAgent true
                        expression { want('trixie') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('debian-trixie', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Debian Trixie(13)(aarch64)') {
                    when {
                        beforeAgent true
                        expression { want('trixie') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb-aarch64' : 'docker-aarch64'
                    }
                    steps {
                        buildPlatform('debian-trixie', '--build_deb=1', 'source_deb/', 'deb/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 8 binary tarball(glibc2.28)') {
                    when {
                        beforeAgent true
                        expression { want('ol8') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('oraclelinux-8', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 9 binary tarball(glibc2.34)') {
                    when {
                        beforeAgent true
                        expression { want('ol9') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('oraclelinux-9', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Oracle Linux 10 binary tarball(glibc2.39)') {
                    when {
                        beforeAgent true
                        expression { want('ol10') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('oraclelinux-10', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Amazon Linux 2023 binary tarball(glibc2.34)') {
                    when {
                        beforeAgent true
                        expression { want('al2023') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('amazonlinux-2023', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Jammy(22.04) binary tarball(glibc2.35)') {
                    when {
                        beforeAgent true
                        expression { want('jammy') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('ubuntu-jammy', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Noble(24.04) binary tarball(glibc2.39)') {
                    when {
                        beforeAgent true
                        expression { want('noble') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('ubuntu-noble', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Ubuntu Resolute(26.04) binary tarball(glibc2.43)') {
                    when {
                        beforeAgent true
                        expression { want('resolute') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('ubuntu-resolute', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Debian Bookworm(12) binary tarball(glibc2.36)') {
                    when {
                        beforeAgent true
                        expression { want('bookworm') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('debian-bookworm', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
                stage('Debian Trixie(13) binary tarball(glibc2.41)') {
                    when {
                        beforeAgent true
                        expression { want('trixie') }
                    }
                    agent {
                        label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
                    }
                    steps {
                        buildPlatform('debian-trixie', '--build_tarball=1', 'source_tarball/', 'tarball/', AWS_STASH_PATH)
                    }
                }
            }
        }

        stage('Upload packages and tarballs from S3') {
            when {
                beforeAgent true
                expression { env.BUILD_NEEDED == 'yes' }
            }
            agent {
                label params.CLOUD == 'AWS' ? 'docker-64gb' : 'docker-x64'
            }
            steps {
                cleanUpWS()
                script {
                    // a folder no stage wrote makes popArtifactFolder fall back to AWS and go UNSTABLE
                    if (wantAny(RPM_PLATFORMS)) {
                        uploadRPMfromAWS(params.CLOUD, "rpm/", AWS_STASH_PATH)
                    }
                    if (wantAny(DEB_PLATFORMS)) {
                        uploadDEBfromAWS(params.CLOUD, "deb/", AWS_STASH_PATH)
                    }
                    uploadTarballfromAWS(params.CLOUD, "tarball/", AWS_STASH_PATH, 'binary')
                }
            }
        }

        stage('Sign packages') {
            when {
                expression { env.BUILD_NEEDED == 'yes' }
            }
            steps {
                script {
                    // signRPM lists binary/redhat/*/*/*.rpm and fails when there are none
                    if (wantAny(RPM_PLATFORMS)) {
                        signRPM()
                    }
                    if (wantAny(DEB_PLATFORMS)) {
                        signDEB()
                    }
                }
            }
        }
        stage('Push to public repository') {
            when {
                expression { env.BUILD_NEEDED == 'yes' }
            }
            steps {
                script {
                    // lock: the yum prune below takes the same lock. no-overwrite: a release is never pushed twice
                    sync2ProdAutoBuild(params.CLOUD, PSMDB_REPO, COMPONENT, true, true)
                }
            }
        }
        stage('Prune old versions from the repository') {
            when {
                expression { env.BUILD_NEEDED == 'yes' && wantAny(RPM_PLATFORMS) }
            }
            steps {
                script {
                    try {
                        runOnRepoCi('prune_yum.sh', PRUNE_YUM_SH, "${PSMDB_REPO} ${COMPONENT} ${KEEP_VERSIONS}")
                    }
                    catch (err) {
                        echo "Caught: ${err}"
                        currentBuild.result = 'UNSTABLE'
                    }
                }
            }
        }
        stage('Push Tarballs to TESTING download area') {
            when {
                expression { env.BUILD_NEEDED == 'yes' }
            }
            steps {
                script {
                    try {
                        // fixed dir TESTING/psmdb-master, whatever the version is
                        uploadTarballToDownloadsTesting(params.CLOUD, "psmdb", "master")
                        runOnRepoCi('prune_tarballs.sh', PRUNE_TARBALLS_SH, "/data/downloads/TESTING/psmdb-master ${KEEP_VERSIONS}", true)
                    }
                    catch (err) {
                        echo "Caught: ${err}"
                        currentBuild.result = 'UNSTABLE'
                    }
                }
            }
        }
        stage('Run testing job') {
            when {
                expression { return env.BUILD_NEEDED == 'yes' && params.TESTS == 'yes' }
            }
            steps {
                script {
                    build job: 'hetzner-psmdb-multijob-testing', propagate: false, wait: false, quietPeriod: 1800, parameters: [string(name: 'PSMDB_VERSION', value: env.PSMDB_BUILD_VERSION), string(name: 'PSMDB_RELEASE', value: env.PSMDB_BUILD_RELEASE)]
                }
            }
        }
    }
    post {
        success {
            slackNotify("#releases-ci", "#00FF00", "[${JOB_NAME}]: build has been finished successfully for ${GIT_BRANCH} ${env.PSMDB_BUILD_VERSION}-${env.PSMDB_BUILD_RELEASE} [${env.PSMDB_BUILD_PLATFORMS}] - [${BUILD_URL}]")
            script {
                currentBuild.description += ". Path to packages: experimental/${AWS_STASH_PATH}"
                recordScheduleRun()
            }
            deleteDir()
        }
        // packages are published on UNSTABLE too (S3 fallback, failed prune), so it counts as a run
        unstable {
            slackNotify("#releases-ci", "#FFFF00", "[${JOB_NAME}]: build finished UNSTABLE for ${GIT_BRANCH} ${env.PSMDB_BUILD_VERSION}-${env.PSMDB_BUILD_RELEASE} [${env.PSMDB_BUILD_PLATFORMS}] - [${BUILD_URL}]")
            script {
                recordScheduleRun()
            }
            deleteDir()
        }
        failure {
            slackNotify("#releases-ci", "#FF0000", "[${JOB_NAME}]: build failed for ${GIT_BRANCH} [${env.PSMDB_BUILD_PLATFORMS}] - [${BUILD_URL}]")
            deleteDir()
        }
        always {
            sh '''
                sudo rm -rf ./*
            '''
            deleteDir()
        }
    }
}
