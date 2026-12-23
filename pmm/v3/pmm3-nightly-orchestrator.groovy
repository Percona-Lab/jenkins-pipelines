library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

library changelog: false, identifier: 'v3lib@master', retriever: modernSCM(
  scm: [$class: 'GitSCMSource', remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'],
  libraryPath: 'pmm/v3/'
)

import groovy.json.JsonBuilder

properties([
    buildDiscarder(logRotator(numToKeepStr: '30')),
    disableConcurrentBuilds(),
    parameters([
        string(
            defaultValue: 'perconalab/pmm-server:3-dev-latest',
            description: 'PMM Server image under test',
            name: 'DOCKER_VERSION',
            trim: true),
        string(
            defaultValue: 'latest-tarball',
            description: 'PMM Client for the main lanes',
            name: 'CLIENT_VERSION',
            trim: true),
        string(
            defaultValue: 'main',
            description: 'Tag/Branch of percona/pmm to take testing/ from',
            name: 'PMM_QA_GIT_BRANCH',
            trim: true),
        string(
            defaultValue: 'auto',
            description: 'percona-helm-charts branch for the helm and HA lanes. auto: pmm-<version under test>, else the newest older pmm-X.Y.Z not yet merged into main, else main',
            name: 'HELM_CHART_BRANCH',
            trim: true),
        string(
            defaultValue: 'latest',
            description: 'AMI under test, or latest for the one pmm3-ami built',
            name: 'AMI_ID',
            trim: true),
        string(
            defaultValue: 'https://s3.us-east-2.amazonaws.com/pmm-build-cache/PR-BUILDS/pmm-client/pmm-client-latest.tar.gz',
            description: 'amd64 pmm-client tarball for the package lanes',
            name: 'PMM_CLIENT_TARBALL',
            trim: true),
        string(
            defaultValue: 'https://s3.us-east-2.amazonaws.com/pmm-build-cache/PR-BUILDS/pmm-client-arm/pmm-client-latest.tar.gz',
            description: 'arm64 pmm-client tarball for the package lanes',
            name: 'PMM_CLIENT_TARBALL_ARM64',
            trim: true),
        string(
            defaultValue: 'https://pmm-build-cache.s3.us-east-2.amazonaws.com/PR-BUILDS/pmm-client/pmm-client-dynamic-ol8-latest.tar.gz',
            description: 'OL8 dynamic pmm-client tarball',
            name: 'PMM_CLIENT_TARBALL_OL8',
            trim: true),
        string(
            defaultValue: 'https://pmm-build-cache.s3.us-east-2.amazonaws.com/PR-BUILDS/pmm-client/pmm-client-dynamic-ol9-latest.tar.gz',
            description: 'OL9 dynamic pmm-client tarball',
            name: 'PMM_CLIENT_TARBALL_OL9',
            trim: true),
        choice(
            choices: ['DOCKER', 'UI'],
            description: 'How the AMI upgrade suites upgrade PMM Server',
            name: 'UPGRADE_TYPE'),
        booleanParam(
            defaultValue: true,
            description: 'Route the suites to on-demand executors instead of spot',
            name: 'USE_ONDEMAND'),
        booleanParam(
            defaultValue: true,
            description: 'Also dispatch the qa-nightly-test-suite workflow of percona/pmm',
            name: 'RUN_GH_NIGHTLY_SUITE'),
        booleanParam(
            defaultValue: false,
            description: 'Set by pmm3-release-candidate for an RC of the release: tell the release Routine about it',
            name: 'NOTIFY_RELEASE_ROUTINE'),
        string(
            defaultValue: '',
            description: 'The pmm3-release-candidate build under test, set with NOTIFY_RELEASE_ROUTINE',
            name: 'RC_BUILD_URL',
            trim: true),
    ]),
])

// Script-level binding so the dispatch helpers can record into it.
results = [:]

def humanMs(def millis) {
    // A stage still running or paused for input reports no duration.
    if (millis == null) {
        return '?'
    }
    long ms = millis as long
    if (ms < 1000) {
        return "${ms}ms"
    }
    long total = (ms / 1000) as long
    long h = (total / 3600) as long
    long m = ((total % 3600) / 60) as long
    long s = total % 60
    if (h > 0) {
        return "${h}h${m.toString().padLeft(2, '0')}m"
    }
    if (m > 0) {
        return "${m}m${s.toString().padLeft(2, '0')}s"
    }
    return "${s}s"
}

def nodeName(String name) {
    // The parallel branch label wraps and crops, so the node leads with what tells
    // the lanes of a family apart and keeps the family as a suffix or qualifier.
    int cut = name.lastIndexOf(' / ')
    if (cut < 0) {
        return "${name} standalone"
    }
    def family = name.substring(0, cut)
    def leaf = name.substring(cut + 3)
    if (family == 'nightly') {
        return "${leaf} nightly"
    }
    if (family == 'compat') {
        return "compat nightly ${leaf.replace('client ', '')}"
    }
    if (family == 'ui') {
        return "ui-tests ${leaf}"
    }
    if (family == 'upgrade') {
        return leaf.startsWith('ami ') ? "upgrade (ami) ${leaf.replace('ami ', '')}" : "upgrade ${leaf}"
    }
    return "${leaf} ${family}"
}

def mirrorChild(String name, String jobName, def run) {
    def stages = []
    try {
        stages = childStages(run)
    } catch (err) {
        echo "[${name}] child stages unavailable (${err.message}); rendering the suite as one stage"
    }

    // The child run's Pipeline Overview; a stage's flow node id after it selects that stage.
    def overview = "${run.absoluteUrl}stages/?selected-node="

    int i = 0
    while (i < stages.size()) {
        def child = stages[i]
        if (child.status == 'NOT_EXECUTED') {
            // A stage that never ran gets no node, only this line in the suite's log.
            // Marked NOT_BUILT, it outranks FAILURE: Pipeline Graph View then draws the
            // whole lane as not built and hides its stages. The skip marker
            // (Utils.markStageSkippedForConditional) finds its stage by name from the
            // run's heads, a lookup that can miss a lane once others have finished.
            echo "[${name}] never ran in ${jobName} #${run.number}: ${child.name} — ${overview}${child.id}"
            i++
            continue
        }
        stage("${child.name} · ${humanMs(child.durationMillis)}") {
            // Links the child's own stage, selected in its Pipeline Overview.
            echo "${child.name}: ${child.status} in ${humanMs(child.durationMillis)} — ${overview}${child.id}"
            // buildResult stays null on purpose: the suite's own verdict above
            // owns the build result, and a mirrored step must not raise it.
            if (child.status == 'FAILED') {
                catchError(buildResult: null, stageResult: 'FAILURE') {
                    error("${child.name} failed in ${jobName} #${run.number}")
                }
            } else if (child.status == 'UNSTABLE') {
                catchError(buildResult: null, stageResult: 'UNSTABLE') {
                    error("${child.name} unstable in ${jobName} #${run.number}")
                }
            } else if (child.status == 'ABORTED') {
                catchError(buildResult: null, stageResult: 'ABORTED') {
                    error("${child.name} aborted in ${jobName} #${run.number}")
                }
            }
        }
        i++
    }
}

def suite(String name, String jobName, List jobParams) {
    return {
        // The stage name is fixed before the child starts, so the run number
        // can only go in the node's log.
        stage(nodeName(name)) {
            def run = build job: jobName, parameters: jobParams, wait: true, propagate: false
            results[name] = [job: jobName, number: run.number, url: run.absoluteUrl, result: run.result]
            echo "[${name}] ${jobName} #${run.number} ${run.result} -> ${run.absoluteUrl}"

            if (run.result == 'FAILURE' || run.result == 'ABORTED') {
                catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                    error("${name}: ${jobName} #${run.number} ${run.result} — ${run.absoluteUrl}")
                }
            } else if (run.result == 'UNSTABLE') {
                catchError(buildResult: 'UNSTABLE', stageResult: 'UNSTABLE') {
                    error("${name}: ${jobName} #${run.number} UNSTABLE — ${run.absoluteUrl}")
                }
            }

            mirrorChild(name, jobName, run)
        }
    }
}

def nightlyGha(String name, String serverImage, String amiId, Map cfg = [:]) {
    def defaults = [
        PMM_QA_GIT_BRANCH : params.PMM_QA_GIT_BRANCH,
        SERVER_TYPE       : 'docker',
        DOCKER_VERSION    : serverImage,
        AMI_ID            : amiId,
        CLIENT_VERSION    : params.CLIENT_VERSION,
        SERVER_ARCH       : 'amd64',
        ADMIN_PASSWORD    : 'PMM3testuser!',
        OPENSHIFT_VERSION : 'latest',
        K8S_VERSION       : '1.34',
    ]
    def jobParams = (defaults + cfg).collect { k, v -> string(name: k, value: v.toString()) }
    jobParams << booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND)
    return suite(name, 'pmm3-ui-tests-nightly-gha', jobParams)
}

def supportsUiUpgrade(String version) {
    def parts = version.tokenize('.')
    def major = parts[0].toInteger()
    def minor = parts.size() > 1 ? parts[1].toInteger() : 0
    return major < 3 || (major == 3 && minor < 9)
}

def amiUpgradeBranches(Map branches, String serverImage, String expectedVersion) {
    // Docker and UI upgrades run in the GitHub nightly-test-suite (upgrade-pmm.yml);
    // AMI has no GitHub equivalent. pmm3-upgrade-ami-test fanned these five out
    // itself, on an executor, behind a retry(2), and reported them as one box.
    def amis = pmmVersion('v3-ami')
    pmmVersion('v3')[-5..-1].each { ver ->
        def name = "upgrade / ami ${ver}"
        branches[name] = suite(name, 'pmm3-upgrade-ami-test-runner', [
            string(name: 'PMM_QA_GIT_BRANCH',  value: params.PMM_QA_GIT_BRANCH),
            string(name: 'AMI_TAG',            value: amis[ver] ?: ''),
            string(name: 'DOCKER_TAG_UPGRADE', value: serverImage),
            string(name: 'CLIENT_VERSION',     value: ver),
            string(name: 'CLIENT_REPOSITORY',  value: 'experimental'),
            string(name: 'PMM_SERVER_LATEST',  value: expectedVersion),
            string(name: 'UPGRADE_TYPE',       value: supportsUiUpgrade(ver) ? params.UPGRADE_TYPE : 'DOCKER'),
            booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND),
        ])
    }
}

timestamps {
    def serverImage = params.DOCKER_VERSION.trim()
    def imageTag = serverImage.split(':')[1]
    def isRc = imageTag.contains('-rc')
    // A run on another branch is someone's experiment, never the release's evidence.
    def notifyRelease = isRc && params.NOTIFY_RELEASE_ROUTINE && params.PMM_QA_GIT_BRANCH == 'main'
    def version = imageTag.split('-rc')[0]
    def installRepo = isRc ? 'testing' : 'experimental'
    def amiId = params.AMI_ID
    def compatVersions = pmmVersion('v3')[-5..-1]
    def latestDevVersion
    def helmChartBranch

    stage('Plan') {
        // The one shell in this job, and the only executor it ever takes.
        node(params.USE_ONDEMAND ? 'cli-ondemand' : 'cli') {
            try {
                if (amiId == 'latest') {
                    copyArtifacts projectName: 'pmm3-ami', selector: lastSuccessful(), filter: 'AMI_ID', optional: true
                    if (!fileExists('AMI_ID')) {
                        error 'AMI_ID=latest, but pmm3-ami has no successful build carrying an AMI_ID artifact. Pass an explicit ami-... id.'
                    }
                    amiId = readFile('AMI_ID').trim()
                }
                latestDevVersion = sh(
                    returnStdout: true,
                    script: 'curl -fsSL https://raw.githubusercontent.com/Percona-Lab/pmm-submodules/main/VERSION'
                ).trim()
                helmChartBranch = resolveHelmChartBranch(params.HELM_CHART_BRANCH, isRc ? version : latestDevVersion)
            } finally {
                deleteDir()
            }
        }
        currentBuild.description = "server=${serverImage} client=${params.CLIENT_VERSION} charts=${helmChartBranch}"
        echo """Nightly release readiness
  server image    : ${serverImage}
  client          : ${params.CLIENT_VERSION}
  helm charts     : ${helmChartBranch}
  AMI             : ${amiId ?: 'none -- pmm3-ami produced no AMI, its lane will fail'}
  compat clients  : ${compatVersions.join(', ')}
  dev version     : ${latestDevVersion}
  on-demand       : ${params.USE_ONDEMAND}"""
    }

    // Insertion order is the display order in the stage view, so families stay
    // adjacent even though every branch is a sibling.
    def branches = [:]

    branches['nightly / docker'] = nightlyGha('nightly / docker', serverImage, amiId)
    branches['nightly / docker arm64'] = nightlyGha('nightly / docker arm64', serverImage, amiId, [SERVER_ARCH: 'arm64'])
    branches['nightly / ami'] = nightlyGha('nightly / ami', serverImage, amiId, [SERVER_TYPE: 'ami'])
    branches['nightly / helm'] = nightlyGha('nightly / helm', serverImage, amiId, [SERVER_TYPE: 'helm', ADMIN_PASSWORD: 'admin1', HELM_CHART_BRANCH: helmChartBranch])
    branches['nightly / ha'] = nightlyGha('nightly / ha', serverImage, amiId, [SERVER_TYPE: 'ha', ADMIN_PASSWORD: 'admin1', HELM_CHART_BRANCH: helmChartBranch])

    compatVersions.each { ver ->
        def name = "compat / client ${ver}"
        branches[name] = nightlyGha(name, serverImage, amiId, [CLIENT_VERSION: ver])
    }

    [['@ia', ''],
     ['@instances', '--database ssl_mysql --database haproxy --database external'],
     ['@gcp', '']].each { t ->
        def tag = t[0]
        def clients = t[1]
        def name = "ui / ${tag}"
        branches[name] = suite(name, 'pmm3-ui-tests', [
            string(name: 'GIT_COMMIT_HASH',   value: ''),
            string(name: 'DOCKER_VERSION',    value: serverImage),
            string(name: 'CLIENT_VERSION',    value: params.CLIENT_VERSION),
            string(name: 'TAG',               value: tag),
            string(name: 'MYSQL_IMAGE',       value: 'percona:5.7'),
            string(name: 'POSTGRES_IMAGE',    value: 'perconalab/percona-distribution-postgresql:16.0'),
            string(name: 'MONGO_IMAGE',       value: 'percona/percona-server-mongodb:4.4'),
            string(name: 'PROXYSQL_IMAGE',    value: 'proxysql/proxysql:2.3.0'),
            string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
            string(name: 'CLIENTS',           value: clients),
            booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND),
        ])
    }

    // The runner asserts the upgraded server reports PMM_SERVER_LATEST. An RC image
    // carries its release version, while pmm-submodules main/VERSION has already moved to the next one.
    amiUpgradeBranches(branches, serverImage, isRc ? version : latestDevVersion)

    branches['nightly / gssapi'] = suite('nightly / gssapi', 'pmm3-ui-tests-nightly-gssapi', [
        string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
        string(name: 'SERVER_TYPE',       value: 'docker'),
        string(name: 'DOCKER_VERSION',    value: serverImage),
        string(name: 'CLIENT_VERSION',    value: 'https://s3.us-east-2.amazonaws.com/pmm-build-cache/PR-BUILDS/pmm-client/pmm-client-dynamic-ol9-latest.tar.gz'),
        string(name: 'ENABLE_PULL_MODE',  value: 'no'),
        string(name: 'ADMIN_PASSWORD',    value: 'PMM3testuser!'),
        string(name: 'PSMDB_VERSION',     value: '8.0'),
        string(name: 'MODB_VERSION',      value: '8.0'),
        booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND),
    ])

    branches['openshift'] = suite('openshift', 'openshift-helm-tests', [
        string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
        string(name: 'PMM_CHART_BRANCH',  value: helmChartBranch),
        string(name: 'IMAGE_REPO',        value: serverImage.split(':')[0]),
        string(name: 'IMAGE_TAG',         value: serverImage.split(':')[1]),
        string(name: 'OPENSHIFT_VERSION', value: 'latest'),
        booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND),
    ])

    branches['ha'] = suite('ha', 'pmm3-ha-tests', [
        string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
        string(name: 'DOCKER_VERSION',    value: serverImage),
        string(name: 'CLIENT_VERSION',    value: params.CLIENT_VERSION),
        string(name: 'HELM_CHART_BRANCH', value: helmChartBranch),
    ])

    branches['ha backup-restore'] = suite('ha backup-restore', 'pmm3-ha-backup-restore-tests', [
        string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
        string(name: 'DOCKER_VERSION',    value: serverImage),
        string(name: 'CLIENT_VERSION',    value: params.CLIENT_VERSION),
        string(name: 'HELM_CHART_BRANCH', value: helmChartBranch),
    ])

    // The newest released PMM HA, installed from the published chart, upgraded to the
    // image under test and the charts of helmChartBranch. The ha lane already runs
    // @pmm-ha on a fresh install, so HA_TAGS is empty here.
    branches['ha upgrade'] = suite('ha upgrade', 'pmm3-ha-upgrade-tests', [
        string(name: 'PMM_QA_GIT_BRANCH', value: params.PMM_QA_GIT_BRANCH),
        string(name: 'DOCKER_VERSION',    value: serverImage),
        string(name: 'HELM_CHART_BRANCH', value: helmChartBranch),
        string(name: 'HA_TAGS',           value: ''),
        booleanParam(name: 'RUN_UPGRADE',  value: true),
        booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND),
    ])

    if (params.RUN_GH_NIGHTLY_SUITE) {
        branches['github nightly-test-suite'] = {
            stage('github nightly-test-suite') {
                node(params.USE_ONDEMAND ? 'cli-ondemand' : 'cli') {
                    def ghUrl = 'https://github.com/percona/pmm/actions/workflows/qa-nightly-test-suite.yml'
                    def ghVerdict = 'FAILURE'
                    try {
                        writeFile file: 'gh-dispatch.json', text: new JsonBuilder([
                            ref   : params.PMM_QA_GIT_BRANCH,
                            inputs: [
                                pmm_image_tag            : imageTag,
                                pmm_client_tarball_amd64 : params.PMM_CLIENT_TARBALL,
                                pmm_client_tarball_arm64 : params.PMM_CLIENT_TARBALL_ARM64,
                                pmm_client_tarball_ol8   : params.PMM_CLIENT_TARBALL_OL8,
                                pmm_client_tarball_ol9   : params.PMM_CLIENT_TARBALL_OL9,
                                pmm_qa_branch            : params.PMM_QA_GIT_BRANCH,
                                pmm_chart_branch         : helmChartBranch,
                                pxc_version              : '8.0',
                                pxc_glibc                : '2.35',
                                pdpgsql_version          : '17',
                                skip_compatibility       : false,
                            ],
                        ]).toString()
                        withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GH_TOKEN')]) {
                            sh """
                                set -euo pipefail
                                git clone --depth 1 --single-branch --branch "${params.PMM_QA_GIT_BRANCH}" \\
                                    https://github.com/percona/pmm.git pmm

                                DISPATCH_AT=\$(date -u +%Y-%m-%dT%H:%M:%SZ)

                                curl -fsS -X POST \\
                                    -H "Accept: application/vnd.github+json" \\
                                    -H "Authorization: Bearer \${GH_TOKEN}" \\
                                    -H "X-GitHub-Api-Version: 2022-11-28" \\
                                    "https://api.github.com/repos/percona/pmm/actions/workflows/qa-nightly-test-suite.yml/dispatches" \\
                                    --data @gh-dispatch.json

                                chmod +x pmm/testing/scripts/ci/wait-for-gh-run.sh \\
                                         pmm/testing/scripts/ci/wait-for-gh-run-completion.sh

                                RUN_ID=\$(pmm/testing/scripts/ci/wait-for-gh-run.sh \\
                                    "percona/pmm" "qa-nightly-test-suite.yml" "${params.PMM_QA_GIT_BRANCH}" "\${DISPATCH_AT}")
                                echo "\${RUN_ID}" > gh_run_id.txt

                                pmm/testing/scripts/ci/wait-for-gh-run-completion.sh "percona/pmm" "\${RUN_ID}"
                            """
                        }
                        ghVerdict = 'SUCCESS'
                    } catch (ignored) {
                        ghVerdict = 'FAILURE'
                    } finally {
                        if (fileExists('gh_run_id.txt')) {
                            ghUrl = "https://github.com/percona/pmm/actions/runs/" + readFile('gh_run_id.txt').trim()
                        }
                        results['github nightly-test-suite'] = [
                            job   : 'qa-nightly-test-suite.yml',
                            url   : ghUrl,
                            result: ghVerdict,
                        ]
                        deleteDir()
                    }

                    if (ghVerdict == 'FAILURE') {
                        catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                            error("github nightly-test-suite: ${ghUrl}")
                        }
                    }
                }
            }
        }
    }

    parallel branches

    stage('Report') {
        // Grouped, clickable summary. The stage graph is at the mercy of whichever
        // viewer you open; this is the surface that reads the same everywhere.
        def order = []
        def byFam = [:]
        results.each { name, r ->
            def cut = name.indexOf(' / ')
            def fam = cut > 0 ? name.substring(0, cut) : 'standalone'
            def leaf = cut > 0 ? name.substring(cut + 3) : name
            if (byFam[fam] == null) {
                byFam[fam] = []
                order.add(fam)
            }
            byFam[fam].add([leaf: leaf, res: r])
        }

        def tally = []
        def text = []
        def totalBad = 0
        def totalWarn = 0

        order.each { fam ->
            def items = byFam[fam]
            def bad = 0
            def warn = 0
            items.each { i ->
                if (i.res.result == 'FAILURE' || i.res.result == 'ABORTED') {
                    bad = bad + 1
                } else if (i.res.result == 'UNSTABLE') {
                    warn = warn + 1
                }
            }
            totalBad = totalBad + bad
            totalWarn = totalWarn + warn
            def ok = items.size() - bad - warn

            tally.add("${fam} ${ok}/${items.size()}")
            text.add("")
            text.add("${fam}  (${ok} ok, ${bad} failed, ${warn} unstable)")
            items.each { i ->
                def r = i.res
                text.add("  ${(r.result ?: 'UNKNOWN').padRight(9)} ${i.leaf}")
                text.add("            ${r.url}")
            }
        }

        currentBuild.description = "${serverImage} / client ${params.CLIENT_VERSION} / charts ${helmChartBranch}" +
            "  |  ${results.size() - totalBad - totalWarn} ok, ${totalBad} failed" +
            (totalWarn > 0 ? ", ${totalWarn} unstable" : '') +
            "  |  " + tally.join(' \u00b7 ')
        echo "Nightly release readiness \u2014 ${results.size()} suites\n" + text.join('\n') +
            "\n\nfailed: ${totalBad}   unstable: ${totalWarn}   ok: ${results.size() - totalBad - totalWarn}"

        // catchError has already set the build result; only escalate here, never
        // reset to SUCCESS.
        if (totalBad > 0) {
            currentBuild.result = 'FAILURE'
        } else if (totalWarn > 0 && currentBuild.result != 'FAILURE') {
            currentBuild.result = 'UNSTABLE'
        }

        // The nightly report page (percona/pmm gh-pages): every lane of every night,
        // which the Investigator then annotates with its verdicts.
        def reportId = "jenkins-${currentBuild.number}"
        def reportUrl = "https://percona.github.io/pmm/nightly/#run=${reportId}"
        node(params.USE_ONDEMAND ? 'cli-ondemand' : 'cli') {
            try {
                writeFile file: 'results.json', text: new JsonBuilder(results).toString()
                withCredentials([string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GH_TOKEN')]) {
                    withEnv(["IMAGE_TAG=${imageTag}"]) {
                        sh '''
                            set -euo pipefail
                            git clone --depth 1 --single-branch --branch "${PMM_QA_GIT_BRANCH}" \
                                https://github.com/percona/pmm.git pmm
                            pmm/testing/pages/nightly/ci/build_report.sh results.json > report.json
                            export PAGES_REMOTE="https://x-access-token:${GH_TOKEN}@github.com/percona/pmm.git"
                            pmm/testing/pages/nightly/ci/publish_report.sh report.json
                            jq -r '"\\(.jobs | map(select(.result == "failure" or .result == "cancelled" or .result == "timed_out")) | length) failed of \\(.jobs | map(select(.result != "skipped")) | length) jobs"' \
                                report.json > job-count.txt
                            # The Investigator is fired below for every red group; claim them so
                            # nobody starts a second investigation on the same group.
                            jq --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" '{run_id, claims: [
                                .jobs | map(select(.result == "failure" or .result == "cancelled" or .result == "timed_out") | .group) | unique[]
                                | {by: "Investigator routine", at: $at, suites: [.]}]}' report.json > claims.json
                            if [ "${PMM_QA_GIT_BRANCH}" = main ] && [ "$(jq '.claims | length' claims.json)" -gt 0 ]; then
                                pmm/testing/pages/nightly/ci/publish_report.sh claims.json
                            fi
                        '''
                    }
                }
                echo "Nightly report: ${reportUrl}"
                if (isRc) {
                    slackSend botUser: true, channel: '#qa-automation', color: totalBad > 0 ? '#FF0000' : '#00FF00',
                              message: "PMM ${version} RC testing finished: ${readFile('job-count.txt').trim()}. Report: ${reportUrl}"
                }
            } catch (ignored) {
                // Same rule as the notification below: the report is a view of
                // the night, never a reason to change its result.
                echo 'Could not publish the nightly report.'
            } finally {
                deleteDir()
            }
        }

        // One notification for the whole night: most lanes never reach GitHub
        // Actions, and this is the only place that sees all of them.
        // Only main's nightly wakes the Investigator; a branch run is someone's experiment.
        if (totalBad > 0 && params.PMM_QA_GIT_BRANCH == 'main') {
            def failed = []
            results.each { name, r ->
                if (r.result == 'FAILURE' || r.result == 'ABORTED') {
                    failed.add("${name} (${r.result}): ${r.url}")
                }
            }
            node(params.USE_ONDEMAND ? 'cli-ondemand' : 'cli') {
                try {
                    writeFile file: 'investigator.json', text: new JsonBuilder([
                        text: "Nightly orchestrator #${currentBuild.number} finished with " +
                              "${totalBad} failed suites of ${results.size()}. " +
                              "Build: ${env.BUILD_URL}\n" +
                              "Nightly report: ${reportUrl} (run_id ${reportId})\n\n" + failed.join('\n') +
                              "\n\nWhen you finish, publish each root cause to the nightly report, one call per cause, " +
                              "from a percona/pmm checkout:\n" +
                              "  testing/pages/nightly/ci/finding.sh ${reportId} \"Investigator routine\" \"<test bug|setup bug|product bug|unstable>\" " +
                              "\"<one-sentence summary>\" <green re-run URL for unstable, fix PR for setup bug, else fix PR, Jira URL or -> \"<group>\" [\"<group>\" ...]\n" +
                              "Each job's group is in https://percona.github.io/pmm/nightly/reports/${reportId}.json." +
                              (isRc ? "\n\nThis is PMM ${version} RC testing. When every finding is published, post exactly this one line, " +
                                      "nothing else, with \"\${CLAUDE_PLUGIN_ROOT}/scripts/slack-bot.sh\" post '#qa-automation' -\n" +
                                      "  PMM ${version} RC investigation finished: <N> test bug, <N> setup bug, <N> product bug, " +
                                      "<N> unstable. Report: ${reportUrl}" : '') +
                              (notifyRelease ? "\n\nThen hand the triage to the release: run /pmm-release:release-orchestrator " +
                                      "with exactly this block:\n<routine-fire-payload>\nstage: rc-triaged\nversion: ${version}\n" +
                                      "build: ${env.BUILD_URL}\nrc_build: ${params.RC_BUILD_URL}\n</routine-fire-payload>" : ''),
                    ]).toString()
                    withCredentials([
                        string(credentialsId: 'INVESTIGATOR_ROUTINE_ID', variable: 'ROUTINE_ID'),
                        string(credentialsId: 'INVESTIGATOR_ROUTINE_TOKEN', variable: 'ROUTINE_TOKEN')
                    ]) {
                        sh '''
                            set -euo pipefail
                            curl -fsS --connect-timeout 10 --max-time 60 -X POST \
                                "https://api.anthropic.com/v1/claude_code/routines/${ROUTINE_ID}/fire" \
                                -H "Authorization: Bearer ${ROUTINE_TOKEN}" \
                                -H "anthropic-version: 2023-06-01" \
                                -H "anthropic-beta: experimental-cc-routine-2026-04-01" \
                                -H "Content-Type: application/json" \
                                --data @investigator.json
                        '''
                    }
                } catch (ignored) {
                    // A nightly that failed and could not say so is still a nightly
                    // that failed; never turn the report red over the messenger.
                    echo 'Could not notify the Investigator routine.'
                } finally {
                    deleteDir()
                }
                sendPmmEvent('jenkins_nightly', [
                    result: currentBuild.result, image: serverImage, build: env.BUILD_URL, report: reportUrl, failed: failed.collect { it.toString() }
                ])
            }
        }

        if (notifyRelease) {
            node(params.USE_ONDEMAND ? 'cli-ondemand' : 'cli') { fireReleaseRoutine('rc-tested', version, params.RC_BUILD_URL) }
        }
    }
}
