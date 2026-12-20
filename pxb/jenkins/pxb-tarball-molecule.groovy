library changelog: false, identifier: "lib@master", retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
])

def PXBskipOSPRO() {
  return ['debian-11', 'oracle-8', 'rhel-8','ubuntu-focal']
}

def PXBskipOSNONPRO() {
  return []
}


// PXB 8.0 is not supported on these OS
def PXB80skipOS() {
  return ['ubuntu-resolute', 'debian-13', 'rhel-10', 'al-2023']
}

// OS to skip for this run: the REPO_TYPE list, plus PXB80skipOS() for PXB 8.0
def PXBskipOS() {
  def skip = (params.REPO_TYPE == 'PRO') ? PXBskipOSPRO() : PXBskipOSNONPRO()
  if (env.PXB_RELEASE == '80') {
    skip = skip + PXB80skipOS()
  }
  return skip
}

def noSkip() {
  return []
}

def deleteBuildInstances(){
    script {
        echo "All tests completed"

        def awsCredentials = [
                sshUserPrivateKey(
                    credentialsId: 'MOLECULE_AWS_PRIVATE_KEY',
                    keyFileVariable: 'MOLECULE_AWS_PRIVATE_KEY',
                    passphraseVariable: '',
                    usernameVariable: ''
                ),
                aws(
                    accessKeyVariable: 'AWS_ACCESS_KEY_ID',
                    credentialsId: 'c42456e5-c28d-4962-b32c-b75d161bff27',
                    secretKeyVariable: 'AWS_SECRET_ACCESS_KEY'
                )
        ]

        withCredentials(awsCredentials) {
            def jobName = env.JOB_NAME
            def BUILD_NUMBER = env.BUILD_NUMBER
            jobName.trim()

            echo "Fetched JOB_TO_RUN from environment: '${jobName}'"

            echo "Listing EC2 instances with job-name tag: ${jobName}"
            sh """
            aws ec2 describe-instances --region us-west-1 --filters "Name=tag:job-name,Values=${jobName}" "Name=tag:build-number,Values=${BUILD_NUMBER}"  --query "Reservations[].Instances[].InstanceId" --output text
            """

            sh """
            echo "=== EC2 Instances to be cleaned up ==="
            aws ec2 describe-instances --region us-west-1 \\
            --filters "Name=tag:job-name,Values=${jobName}" "Name=tag:build-number,Values=${BUILD_NUMBER}" \\
            --query "Reservations[].Instances[].[InstanceId,Tags[?Key=='Name'].Value|[0],State.Name]" \\
            --output table || echo "No instances found with job-name tag: ${jobName}"
            """

            def instanceIds = sh(
                script: """
                aws ec2 describe-instances --region us-west-1 \\
                --filters "Name=tag:job-name,Values=${jobName}" "Name=tag:build-number,Values=${BUILD_NUMBER}" "Name=instance-state-name,Values=running" \\
                --query "Reservations[].Instances[].InstanceId" \\
                --output text
                """,
                returnStdout: true
            ).trim()

            if (instanceIds != null && !instanceIds.trim().isEmpty()) {
                echo "Found instances to terminate: ${instanceIds.trim()}"

                sh """
                echo "${instanceIds.trim()}" | xargs -r aws ec2 terminate-instances --instance-ids
                """
              
                sleep(30)
                
                echo "Terminated instances: ${instanceIds.trim()}"
                
                echo "==========================================="

                echo "Verification: Status of terminated instances:"

                sh """
                sleep 5 && aws ec2 describe-instances --instance-ids ${instanceIds} --query "Reservations[].Instances[].[InstanceId,Tags[?Key=='Name'].Value|[0],State.Name]" --output table
                """
            
            } else {
                echo "No instances found to terminate"
            }
        }
    }
}


// Starts the package tests once the tarballs passed. Called from post success
// AND post unstable: a failing SBOM check marks this job UNSTABLE (see the
// tarball stage), and that alone must not stop the package testing.
def triggerPackageTesting() {
    def product_to_test = ""

    def PXB_RELEASE = params.PXB_VERSION.tokenize('-')[0].tokenize('.').with { it[0] + it[1] }

    if (PXB_RELEASE == "80") {
        product_to_test = "pxb_80"
    } else if (PXB_RELEASE == "84") {
        product_to_test = "pxb_84"
    } else if (PXB_RELEASE == "97") {
        product_to_test = "pxb_97"
    }
    else {
        product_to_test = "pxb_innovation"
    }

    build job: 'pxb-package-testing-molecule-all', propagate: false, wait: false, parameters: [
        string(name: 'product_to_test', value: "${product_to_test}"),
        string(name: 'install_repo', value: "${params.TESTING_REPO}"),
        string(name: 'git_repo', value: "https://github.com/${params.TESTING_GIT_ACCOUNT}/package-testing.git"),
        string(name: 'TESTING_BRANCH', value: "${params.TESTING_BRANCH}"),
        string(name: 'upstream', value: "no")
    ]
}


pipeline {
  agent {

    label 'min-bookworm-x64'

  }
  environment {
    PATH = '/usr/local/bin:/usr/bin:/usr/local/sbin:/usr/sbin:/home/ec2-user/.local/bin';
    MOLECULE_DIR = "molecule/pxb-binary-tarball/";
    PXB_VERSION = "${params.PXB_VERSION}";
    install_repo = "${params.TESTING_REPO}";
    TESTING_BRANCH = "${params.TESTING_BRANCH}";
    TESTING_GIT_ACCOUNT = "${params.TESTING_GIT_ACCOUNT}";
    REPO_TYPE = "${params.REPO_TYPE}";
    SBOM_CHECK_MODE = "${params.SBOM_CHECK_MODE}";
    SBOM_VULN_MODE = "${params.SBOM_VULN_MODE}";
    SBOM_EXTERNAL_TOOLS = "${params.SBOM_EXTERNAL_TOOLS}";
    SBOM_LICENSE_STRICT = "1";
    // The targets fetch their SBOM collections (*_sbom.zip) into this
    // directory; package-testing tasks/check_sbom.yml reads it.
    WORKSPACE_VAR = "${env.WORKSPACE}";
  }
  parameters {
    string(
      name: 'PXB_VERSION', 
      defaultValue: '8.0.35-33', 
      description: 'PXB full version'
    )
    //string(
    //  name: 'install_repo',
    //  defaultValue: 'main',
    //  description: 'Repository to install PXB from'
    //)
    string(
      defaultValue: 'master',
      description: 'Branch for package-testing repository',
      name: 'TESTING_BRANCH'
    )
    string(
      defaultValue: 'Percona-QA',
      description: 'Git account for package-testing repository',
      name: 'TESTING_GIT_ACCOUNT'
    )
    choice(
        choices: ['NORMAL', 'PRO'],
        description: 'Choose the product to test',
        name: 'REPO_TYPE'
    )
    choice(
        choices: ['main', 'testing'],
        description: 'Choose the product to test',
        name: 'TESTING_REPO'
    )
    choice(
        choices: ['warn', 'enforce', 'off'],
        description: 'SBOM verification of the files shipped in the regular and minimal tarballs (sbom/). warn: validate them when the tarball ships them, skip when it does not. enforce: require them. off: skip entirely. A failing check marks the build UNSTABLE, not FAILURE.',
        name: 'SBOM_CHECK_MODE'
    )
    choice(
        choices: ['warn', 'enforce', 'off'],
        description: 'Vulnerability scanning of the SBOM. Gated separately from SBOM_CHECK_MODE so a new upstream CVE in a bundled library does not fail tarball testing.',
        name: 'SBOM_VULN_MODE'
    )
    booleanParam(
        defaultValue: true,
        description: 'Install trivy and cyclonedx-cli once, on this Jenkins agent, and run the SBOM schema validation and vulnerability scan there over the files every target collected. Untick to skip them; the checks then report as skipped rather than failing.',
        name: 'SBOM_EXTERNAL_TOOLS'
    )
  }
  options {
    //withCredentials(moleculepxcJenkinsCreds())
    withCredentials(moleculepxbJenkinsCreds())
    disableConcurrentBuilds()
    timeout(time: 6, unit: 'HOURS')
  }

  stages {

    stage('Set build name'){
      steps {
        script {
          def PXB_RELEASE = params.PXB_VERSION.tokenize('-')[0].tokenize('.').with { it[0] + it[1] }
          env.PXB_RELEASE = PXB_RELEASE
          
          currentBuild.displayName = "${env.BUILD_NUMBER}-${env.PXB_VERSION}-${params.REPO_TYPE}-${params.TESTING_REPO}"
          currentBuild.description = "${env.PXB_REVISION}"
        }
      }
    }
    stage('Checkout') {
      steps {
        deleteDir()
        git poll: false, branch: TESTING_BRANCH, url: "https://github.com/${TESTING_GIT_ACCOUNT}/package-testing.git"
        echo "PXB_VERSION is ${env.PXB_VERSION}"
      }
    }
    stage ('Prepare') {
      steps {
        script {
          echo "PXB_RELEASE is ${env.PXB_RELEASE}"
          installMoleculeBookwormMysql()
        }
      }
    }

    stage('Run tarball molecule') {
      steps {
          script {
              // Every launched platform must send back two SBOM collections
              // (runSbomChecks): <scenario> for the regular tarball and
              // <scenario>-minimal for the minimal one (package-testing
              // molecule/pxb-binary-tarball/tasks/main.yml).
              def sbomSkip = PXBskipOS()
              def sbomPlatforms = []
              for (os in pxbTarball()) {
                  if (!sbomSkip.contains(os)) {
                      sbomPlatforms << os
                      sbomPlatforms << "${os}-minimal"
                  }
              }
              env.SBOM_EXPECTED_PLATFORMS = sbomPlatforms.join(',')

              withCredentials([usernamePassword(credentialsId: 'PS_PRIVATE_REPO_ACCESS', passwordVariable: 'PASSWORD', usernameVariable: 'USERNAME')]) {
                moleculeParallelTestSkip(pxbTarball(), env.MOLECULE_DIR, sbomSkip)
              }
          }
      }
      post {
        always {
          script {
            // The checks run HERE, once per collection, over the zips the
            // targets fetched back. In post/always so a failed platform does
            // not stop the others from being checked. UNSTABLE, not FAILURE:
            // an SBOM finding must not stop the package testing triggered
            // below.
            runSbomChecks(product: 'pxb', failureResult: 'UNSTABLE')
            archiveSbomFiles()
          }
          junit testResults: 'sbom-junit.xml', keepLongStdio: true, allowEmptyResults: true
        }
      }
    }

  }
  post {

    always {
      script {
        //archiveArtifacts artifacts: "*.tar.gz" , followSymlinks: false
        moleculeParallelPostDestroy(pxbTarball(), env.MOLECULE_DIR)

      }
      deleteBuildInstances()
    }

    success {
      script {
        triggerPackageTesting()
      }
    }

    unstable {
      script {
        triggerPackageTesting()
      }
    }

  }
}
