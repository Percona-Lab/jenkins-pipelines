// PMM HA Helm upgrade tests.
//
// Creates a bare Kubernetes cluster with no PMM on it, then drives k8s/install_pmm_ha.sh
// through the upgrade in the order a real one happens:
//
//   1. install the released PMM HA from the published chart, and attach monitored
//      databases to it with pmm-framework
//   2. @pmm-helm-pre-upgrade
//   3. upgrade the dependencies to the percona-helm-charts branch
//   4. @pmm-helm-mid-upgrade - the server must be untouched and still serving
//   5. upgrade pmm-ha to that branch and the image under test
//   6. @pmm-helm-post-upgrade
//   7. @pmm-ha - failover and the rest of the HA suite, on the upgraded cluster
//
// RUN_UPGRADE=false stops after step 2 and runs HA_TAGS on the released cluster: a
// check of the released install alone. pmm3-post-release-testing runs it both ways.
//
// Every helm step is testing/k8s/install_pmm_ha.sh from percona/pmm, on the branch PMM_QA_GIT_BRANCH
// points at; this job only sequences it and runs the tests.
//
// The cluster jobs are asked for a bare cluster with DEPLOY_PMM=false; both
// pmm3-ha-eks and pmm3-ha-rosa gate their 'Install PMM HA' stage on it and still
// archive the kubeconfig, so this job installs PMM itself with install_pmm_ha.sh.

void runEKSClusterCreate(String k8sVersion) {
    def clusterCreateJob = build job: 'pmm3-ha-eks', parameters: [
        booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND ?: false),
        string(name: 'K8S_VERSION', value: k8sVersion),
        string(name: 'WORKER_COUNT', value: params.EKS_WORKER_COUNT),
        booleanParam(name: 'DEPLOY_PMM', value: false),
        booleanParam(name: 'ENABLE_EXTERNAL_ACCESS', value: false),
        string(name: 'RETENTION_DAYS', value: '1'),
        string(name: 'REQUESTED_BY', value: env.BUILD_TAG),
    ]

    env.PLATFORM = 'eks'
    env.CLUSTER_JOB_NAME = 'pmm3-ha-eks'
    env.CLUSTER_NAME = clusterCreateJob.buildVariables.CLUSTER_NAME
    env.CLUSTER_BUILD_NUMBER = clusterCreateJob.number.toString()
    env.KUBECONFIG_ARTIFACT = 'kubeconfig'
}

void runOpenShiftClusterCreate(String ocpVersion) {
    def clusterCreateJob = build job: 'pmm3-ha-rosa', parameters: [
        booleanParam(name: 'USE_ONDEMAND', value: params.USE_ONDEMAND ?: false),
        string(name: 'OCP_VERSION', value: ocpVersion),
        string(name: 'WORKER_COUNT', value: params.WORKER_COUNT),
        booleanParam(name: 'DEPLOY_PMM', value: false),
        booleanParam(name: 'ENABLE_EXTERNAL_ACCESS', value: false),
        string(name: 'RETENTION_DAYS', value: '1'),
        string(name: 'REQUESTED_BY', value: env.BUILD_TAG),
    ]

    env.PLATFORM = 'openshift'
    env.CLUSTER_JOB_NAME = 'pmm3-ha-rosa'
    env.CLUSTER_NAME = clusterCreateJob.buildVariables.CLUSTER_NAME
    env.CLUSTER_BUILD_NUMBER = clusterCreateJob.number.toString()
    env.KUBECONFIG_ARTIFACT = 'kubeconfig'
}

pipeline {
    agent {
        label params.USE_ONDEMAND ? 'agent-amd64-ondemand' : 'agent-amd64'
    }
    parameters {
        booleanParam(
            defaultValue: false,
            description: 'Use on-demand agents instead of spot (for RC/Release testing), here and in the cluster job. EKS worker nodes stay spot; ROSA workers are on-demand.',
            name: 'USE_ONDEMAND')
        string(
            defaultValue: 'main',
            description: 'Tag/Branch of percona/pmm to take testing/ from',
            name: 'PMM_QA_GIT_BRANCH')
        choice(
            choices: ['OpenShift', 'EKS'],
            description: 'Kubernetes platform to provision. The cluster is created without PMM; this job installs it.',
            name: 'CLUSTER_TYPE')
        choice(
            // An in-place upgrade needs a spare node: haproxy and pgbouncer both use
            // required pod anti-affinity with one replica per node, and roll with
            // maxSurge 1 / maxUnavailable 0, so on a cluster sized exactly to the
            // replica count the surge pod can never be scheduled. Build 5 deadlocked
            // there for 15 minutes and helm gave up.
            choices: ['4', '5', '6', '3'],
            description: 'Worker nodes for the OpenShift cluster. Must exceed the PMM replica count, or the rolling upgrade cannot schedule its surge pod.',
            name: 'WORKER_COUNT')
        choice(
            choices: ['7', '8', '9', '6'],
            description: 'Worker nodes for the EKS cluster. Used only when CLUSTER_TYPE = EKS.',
            name: 'EKS_WORKER_COUNT')
        choice(
            choices: ['4.21', '4.20', '4.19', '4.18'],
            description: 'OpenShift (ROSA) cluster version. Used only when CLUSTER_TYPE = OpenShift.',
            name: 'OCP_VERSION')
        choice(
            choices: ['1.35', '1.34', '1.33'],
            description: 'EKS cluster version. Used only when CLUSTER_TYPE = EKS.',
            name: 'K8S_VERSION')
        string(
            defaultValue: '',
            description: 'PMM Server image the upgrade STARTS from - installed before the tests run (image-name:version-tag). Empty resolves the newest released percona/pmm-server tag from Docker Hub.',
            name: 'RELEASE_DOCKER_VERSION')
        string(
            defaultValue: 'perconalab/pmm-server:3-dev-latest',
            description: 'PMM Server image the upgrade GOES TO - the image under test (image-name:version-tag)',
            name: 'DOCKER_VERSION')
        string(
            defaultValue: '',
            description: 'Published pmm-ha chart version to install before the upgrade. Empty installs the latest published chart.',
            name: 'CHART_VERSION')
        string(
            defaultValue: 'main',
            description: 'percona-helm-charts branch whose pmm-ha chart the upgrade installs; the script clones it. The install always comes from the published chart. "latest" upgrades from the published chart too, making it an image-only upgrade.',
            name: 'HELM_CHART_BRANCH')
        string(
            defaultValue: 'PMM3testuser!',
            description: 'pmm-server admin user password',
            name: 'ADMIN_PASSWORD')
        string(
            defaultValue: '--database psmdb --database ps --database pdpgsql',
            description: 'pmm-framework arguments for the databases monitored across the upgrade. Empty skips the step.',
            name: 'CLIENTS')
        string(
            defaultValue: 'latest-tarball',
            description: 'PMM Client version the monitored databases register with - released by default, so the upgrade moves the server out from under existing clients',
            name: 'CLIENT_VERSION')
        booleanParam(
            defaultValue: true,
            description: 'Upgrade the released install. Uncheck to only install the released PMM HA and test it - DOCKER_VERSION, HELM_CHART_BRANCH and the mid/post-upgrade tags are then ignored.',
            name: 'RUN_UPGRADE')
        string(
            defaultValue: '@pmm-helm-pre-upgrade',
            description: 'Playwright --grep tag expression run against the released install',
            name: 'PRE_UPGRADE_TAGS')
        string(
            defaultValue: '@pmm-helm-mid-upgrade',
            description: 'Playwright --grep tag expression run after the dependencies upgrade, before the server one',
            name: 'MID_UPGRADE_TAGS')
        string(
            defaultValue: '@pmm-helm-post-upgrade',
            description: 'Playwright --grep tag expression run after the upgrade',
            name: 'POST_UPGRADE_TAGS')
        string(
            defaultValue: '@pmm-ha',
            description: 'Playwright --grep tag expression for the HA suite run last, on the upgraded cluster (the released one with RUN_UPGRADE unchecked). Empty skips it.',
            name: 'HA_TAGS')
    }
    options {
        skipDefaultCheckout()
        timeout(time: 4, unit: 'HOURS')
        buildDiscarder(logRotator(numToKeepStr: '30'))
    }
    environment {
        HA_UPGRADE_BASELINE = "${WORKSPACE}/ha-upgrade-baseline.json"
        PMM_HA_SUMMARY = "${WORKSPACE}/pmm-ha-summary.env"
        PMM_QA_AWS_ACCESS_KEY_ID = credentials('PMM_QA_AWS_ACCESS_KEY_ID')
        PMM_QA_AWS_ACCESS_KEY = credentials('PMM_QA_AWS_ACCESS_KEY')
        PMM_QA_MYSQL_RDS_8_4_HOST = credentials('PMM_QA_MYSQL_RDS_8_4_HOST')
        PMM_QA_MYSQL_RDS_8_4_USER = credentials('PMM_QA_MYSQL_RDS_8_4_USER')
        PMM_QA_MYSQL_RDS_8_4_PASSWORD = credentials('PMM_QA_MYSQL_RDS_8_4_PASSWORD')
    }
    stages {
        stage('Prepare') {
            steps {
                script {
                    def clusterVersion = params.CLUSTER_TYPE == 'EKS' ? params.K8S_VERSION : params.OCP_VERSION
                    def releasedImage = params.RELEASE_DOCKER_VERSION ?: 'latest released'
                    def target = params.RUN_UPGRADE != false ? " -> ${params.DOCKER_VERSION}" : ' (install only)'
                    currentBuild.description = "HA upgrade on ${params.CLUSTER_TYPE} ${clusterVersion}. ${releasedImage}${target}"
                }
                deleteDir()
                checkout poll: false, scm: [
                    $class: 'GitSCM',
                    branches: [[name: PMM_QA_GIT_BRANCH]],
                    userRemoteConfigs: [[url: 'https://github.com/percona/pmm.git']],
                    extensions: [[$class: 'CloneOption', shallow: true, depth: 1]],
                ]
                sh '''
                    sudo rm -rf /srv/pmm || :
                    sudo mkdir -p /srv/pmm
                    sudo rsync -a ${WORKSPACE}/ /srv/pmm/
                    sudo chown -R ec2-user:ec2-user /srv/pmm

                    sudo ln -s /usr/bin/chromium-browser /usr/bin/chromium || :

                    # helm as well as kubectl: install_pmm_ha.sh drives both charts, and
                    # does its OpenShift work through kubectl, so no oc binary is needed.
                    bash -x /srv/pmm/testing/k8s/install_k8s_tools.sh --kubectl --helm --sudo
                    kubectl version --client
                    helm version --short
                '''
            }
        }
        stage('Create Kubernetes cluster') {
            parallel {
                stage('Provision EKS Cluster') {
                    when {
                        expression { params.CLUSTER_TYPE == 'EKS' }
                    }
                    steps {
                        runEKSClusterCreate(K8S_VERSION)
                    }
                }
                stage('Provision OpenShift Cluster') {
                    when {
                        expression { params.CLUSTER_TYPE == 'OpenShift' }
                    }
                    steps {
                        runOpenShiftClusterCreate(OCP_VERSION)
                    }
                }
            }
        }
        stage('Copy kubeconfig') {
            steps {
                script {
                    copyArtifacts(
                        projectName: env.CLUSTER_JOB_NAME,
                        selector: specific(env.CLUSTER_BUILD_NUMBER),
                        filter: env.KUBECONFIG_ARTIFACT,
                        target: 'cluster-artifacts',
                    )

                    def kubeconfig = "${WORKSPACE}/cluster-artifacts/${env.KUBECONFIG_ARTIFACT}"
                    if (!fileExists(kubeconfig)) {
                        error "Failed to copy kubeconfig from ${env.CLUSTER_JOB_NAME} build ${env.CLUSTER_BUILD_NUMBER}"
                    }
                    env.KUBECONFIG = kubeconfig

                    sh '''
                        chmod 600 "${KUBECONFIG}"

                        server=$(kubectl config view --minify --output jsonpath='{.clusters[0].cluster.server}')
                        echo "Waiting for ${server} to answer"

                        for i in $(seq 1 40); do
                            if output=$(kubectl get nodes -o wide 2>&1); then
                                echo "${output}"
                                exit 0
                            fi
                            echo "attempt ${i}/40: $(echo "${output}" | tail -1)"
                            sleep 15
                        done

                        echo "${server} did not answer within 10m. Last error:" >&2
                        echo "${output}" >&2
                        exit 1
                    '''
                }
            }
        }
        stage('Verify the cluster has no PMM') {
            steps {
                sh '''
                    if helm list --namespace pmm --filter '^pmm-ha$' -q 2>/dev/null | grep -q .; then
                        echo "ERROR: pmm-ha is already installed on this cluster." >&2
                        echo "This job needs a bare cluster - check that the create job ran with DEPLOY_PMM=false." >&2
                        helm list --namespace pmm >&2
                        exit 1
                    fi
                    echo "No pmm-ha release on the cluster, as expected."
                '''
            }
        }
        stage('Install released PMM HA') {
            options {
                timeout(time: 40, unit: 'MINUTES')
            }
            steps {
                script {
                    withEnv(["PMM_ADMIN_PASSWORD=${params.ADMIN_PASSWORD}"]) {
                        sh '''
                            /srv/pmm/testing/k8s/install_pmm_ha.sh \
                                --platform "${PLATFORM}" \
                                ${RELEASE_DOCKER_VERSION:+--image "${RELEASE_DOCKER_VERSION}"} \
                                --external-access \
                                --summary-file "${PMM_HA_SUMMARY}" \
                                --debug-dir "${WORKSPACE}/pmm-ha-debug" \
                                ${CHART_VERSION:+--chart-version "${CHART_VERSION}"}
                        '''
                    }

                    env.RELEASE_DOCKER_VERSION = sh(
                        returnStdout: true,
                        script: "awk -F= '/^image=/{print \$2}' ${env.PMM_HA_SUMMARY}",
                    ).trim()
                    def pmmAddress = sh(
                        returnStdout: true,
                        script: "awk -F= '/^url=/{print \$2}' ${env.PMM_HA_SUMMARY}",
                    ).trim()
                    env.PMM_UI_URL = "${pmmAddress}/"
                    env.PMM_SERVER_ADDRESS = pmmAddress.split('//')[1]
                    env.PMM_URL = "https://admin:${params.ADMIN_PASSWORD}@${pmmAddress.split('//')[1]}"

                    if (!env.RELEASE_DOCKER_VERSION || !env.PMM_UI_URL.startsWith('https://')) {
                        error "Could not read the image and PMM URL out of ${env.PMM_HA_SUMMARY}"
                    }
                    def target = params.RUN_UPGRADE != false ? " -> ${params.DOCKER_VERSION}" : ' (install only)'
                    currentBuild.description = "HA upgrade on ${params.CLUSTER_TYPE}. ${env.RELEASE_DOCKER_VERSION}${target}"
                    echo "PMM HA ${env.RELEASE_DOCKER_VERSION} serving on ${env.PMM_UI_URL}"
                }
            }
        }
        stage('Set up monitored databases') {
            when {
                expression { params.CLIENTS }
            }
            options {
                timeout(time: 40, unit: 'MINUTES')
            }
            steps {
                sh '''
                    pushd /srv/pmm/testing/qa-integration/pmm_qa
                        ./pmm-framework/pmm-framework \
                            --parallel \
                            --pmm-server-ip "${PMM_SERVER_ADDRESS}" \
                            --pmm-server-password "${ADMIN_PASSWORD}" \
                            --client-version "${CLIENT_VERSION}" \
                            ${CLIENTS}
                    popd
                '''
            }
        }
        stage('Install dependencies') {
            steps {
                sh '''
                    pushd /srv/pmm/testing/e2e
                        npm ci
                        npx playwright install chromium
                    popd
                '''
            }
        }
        stage('Run pre-upgrade tests') {
            options {
                timeout(time: 30, unit: 'MINUTES')
            }
            steps {
                sh '''
                    pushd /srv/pmm/testing/e2e
                        export CI=true
                        export CHROMIUM_PATH=/usr/bin/chromium
                        npx playwright test --grep "${PRE_UPGRADE_TAGS}"
                    popd
                '''
            }
        }
        stage('Upgrade dependencies') {
            when {
                expression { params.RUN_UPGRADE != false }
            }
            options {
                timeout(time: 30, unit: 'MINUTES')
            }
            steps {
                sh '''
                    /srv/pmm/testing/k8s/install_pmm_ha.sh \
                        --platform "${PLATFORM}" \
                        --charts deps \
                        --chart-branch "${HELM_CHART_BRANCH}" \
                        --summary-file "${PMM_HA_SUMMARY}" \
                        --debug-dir "${WORKSPACE}/pmm-ha-debug"
                '''
            }
        }
        stage('Verify PMM after the dependencies upgrade') {
            when {
                expression { params.RUN_UPGRADE != false }
            }
            options {
                timeout(time: 30, unit: 'MINUTES')
            }
            steps {
                sh '''
                    pushd /srv/pmm/testing/e2e
                        export CI=true
                        export CHROMIUM_PATH=/usr/bin/chromium
                        npx playwright test --grep "${MID_UPGRADE_TAGS}"
                    popd
                '''
            }
        }
        stage('Upgrade PMM HA') {
            when {
                expression { params.RUN_UPGRADE != false }
            }
            options {
                timeout(time: 40, unit: 'MINUTES')
            }
            steps {
                withEnv(["PMM_ADMIN_PASSWORD=${params.ADMIN_PASSWORD}"]) {
                    sh '''
                        /srv/pmm/testing/k8s/install_pmm_ha.sh \
                            --platform "${PLATFORM}" \
                            --image "${DOCKER_VERSION}" \
                            --chart-branch "${HELM_CHART_BRANCH}" \
                            --charts pmm-ha \
                            --external-access \
                            --summary-file "${PMM_HA_SUMMARY}" \
                            --debug-dir "${WORKSPACE}/pmm-ha-debug"
                    '''
                }
            }
        }
        stage('Run post-upgrade tests') {
            when {
                expression { params.RUN_UPGRADE != false }
            }
            options {
                timeout(time: 30, unit: 'MINUTES')
            }
            steps {
                sh '''
                    pushd /srv/pmm/testing/e2e
                        export CI=true
                        export CHROMIUM_PATH=/usr/bin/chromium
                        npx playwright test --grep "${POST_UPGRADE_TAGS}"
                    popd
                '''
            }
        }
        stage('Run HA tests on the upgraded cluster') {
            when {
                expression { params.HA_TAGS }
            }
            options {
                timeout(time: 60, unit: 'MINUTES')
            }
            steps {
                sh '''
                    pushd /srv/pmm/testing/e2e
                        export CI=true
                        export CHROMIUM_PATH=/usr/bin/chromium
                        npx playwright test --grep "${HA_TAGS}"
                    popd
                '''
            }
        }
    }
    post {
        failure {
            archiveArtifacts artifacts: 'pmm-ha-debug/**', allowEmptyArchive: true
        }
        always {
            sh '''
                if [ -n "${PMM_URL:-}" ]; then
                    curl --insecure ${PMM_URL}/logs.zip --output logs.zip || true
                fi
                tar -zcvf playwright-report.tar.gz -C /srv/pmm/testing/e2e playwright-report || true

                # The suite runs out of /srv/pmm, but the junit step globs relative
                # to the workspace, so the report has to come back here.
                mkdir -p ${WORKSPACE}/output
                cp /srv/pmm/testing/e2e/output/junit.xml ${WORKSPACE}/output/ || true
            '''
            archiveArtifacts artifacts: 'logs.zip', allowEmptyArchive: true
            archiveArtifacts artifacts: 'playwright-report.tar.gz', allowEmptyArchive: true
            junit testResults: 'output/junit.xml', keepLongStdio: true, allowEmptyResults: true,
                skipPublishingChecks: true
            script {
                if (env.CLUSTER_NAME && params.CLUSTER_TYPE == 'EKS') {
                    build job: 'pmm3-ha-eks-cleanup', parameters: [
                        string(name: 'ACTION', value: 'DELETE_CLUSTER'),
                        string(name: 'CLUSTER_NAME', value: env.CLUSTER_NAME),
                    ]
                }
                if (env.CLUSTER_NAME && params.CLUSTER_TYPE == 'OpenShift') {
                    build job: 'pmm3-ha-rosa-cleanup', parameters: [
                        string(name: 'ACTION', value: 'DELETE_CLUSTER'),
                        string(name: 'CLUSTER_NAME', value: env.CLUSTER_NAME),
                    ]
                }
            }
        }
    }
}
