library changelog: false, identifier: "lib@master", retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
])



def operatingsystems() {
    if (params.EOL == 'yes') {
        return ['oracle-8', 'oracle-9', 'ubuntu-jammy', 'ubuntu-noble', 'debian-12']
    }
    return ['oracle-8', 'oracle-9', 'rhel-10',  'ubuntu-jammy', 'ubuntu-noble', 'ubuntu-resolute', 'al-2023' , 'debian-12', 'debian-13', 'oracle-9-arm', 'ubuntu-jammy-arm']
}


pipeline {
  agent {
    label 'min-bookworm-x64'
  }
  environment {
    PATH = '/usr/local/bin:/usr/bin:/usr/local/sbin:/usr/sbin:/home/ec2-user/.local/bin';
    MOLECULE_DIR = "molecule/ps80-binary-tarball/";
    PRO = "${params.PRO}"
    EOL = "${params.EOL}"
    REPO = "${params.REPO}"
    SBOM_CHECK_MODE = "${params.SBOM_CHECK_MODE}"
    SBOM_VULN_MODE = "${params.SBOM_VULN_MODE}"
    SBOM_EXTERNAL_TOOLS = "${params.SBOM_EXTERNAL_TOOLS}"
    SBOM_LICENSE_STRICT = "1"
    // The targets fetch their SBOM collections (*_sbom.zip) into this
    // directory; package-testing tasks/check_sbom.yml reads it.
    WORKSPACE_VAR = "${env.WORKSPACE}"
  }
  parameters {
    string(
      name: 'PS_VERSION', 
      defaultValue: '8.0.36-28', 
      description: 'PS full version'
    )
    string(
      name: 'PS_REVISION', 
      defaultValue: '47601f19', 
      description: 'PS revision'
    )
    booleanParam(
        defaultValue: false,
        name: 'PRO'
    )
    choice(
      name: 'EOL',
      choices: ['no', 'yes'],
      description: 'Set to yes to test the PS 8.0 EOL tarball from the private repo'
    )
    choice(
      name: 'REPO',
      choices: ['testing', 'main'],
      description: 'Private repo for EOL tarballs: testing (qa-test gated repo) or main (ps-80-eol repo). Only used when EOL=yes'
    )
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
      name: 'SBOM_CHECK_MODE',
      choices: ['warn', 'enforce', 'off'],
      description: 'SBOM verification of the files shipped in the tarball (sbom/). warn: validate them when the tarball ships them, skip when it does not (the 8.0 EOL tarballs). enforce: require them. off: skip entirely. A failing check marks the build UNSTABLE, not FAILURE.'
    )
    choice(
      name: 'SBOM_VULN_MODE',
      choices: ['warn', 'enforce', 'off'],
      description: 'Vulnerability scanning of the SBOM. Gated separately from SBOM_CHECK_MODE so a new upstream CVE in a bundled library does not fail tarball testing.'
    )
    booleanParam(
      name: 'SBOM_EXTERNAL_TOOLS',
      defaultValue: true,
      description: 'Install trivy and cyclonedx-cli once, on this Jenkins agent, and run the SBOM schema validation and vulnerability scan there over the files every target collected. Untick to skip them; the checks then report as skipped rather than failing.'
    )
  }
  options {
    withCredentials(moleculePdpsJenkinsCreds())
    disableConcurrentBuilds()
    timeout(time: 6, unit: 'HOURS')
  }
  stages {
    stage('Set build name'){
      steps {
        script {
          currentBuild.displayName = "${env.BUILD_NUMBER}-${env.PS_VERSION}-${env.PRO}"
          currentBuild.description = "${env.PS_REVISION}-${env.TESTING_BRANCH}-${env.TESTING_GIT_ACCOUNT}"
        }
      }
    }
    stage('Checkout') {
      steps {
        deleteDir()
        git poll: false, branch: TESTING_BRANCH, url: "https://github.com/${TESTING_GIT_ACCOUNT}/package-testing.git"
      }
    }
    stage ('Prepare') {
      steps {
        script {
          installMoleculeBookwormPXBPRO()
        }
      }
    }

    stage('Run tarball molecule') {
      steps {
        script {
          // Every launched platform must send back an SBOM collection
          // (runSbomChecks). Scenario names equal these entries.
          env.SBOM_EXPECTED_PLATFORMS = operatingsystems().join(',')
        }
        withCredentials([usernamePassword(credentialsId: 'PS_PRIVATE_REPO_ACCESS', passwordVariable: 'PASSWORD', usernameVariable: 'USERNAME')]) {
          script {
            moleculeParallelTest(operatingsystems(), env.MOLECULE_DIR)
          }
        }
      }
      post {
        always {
          script {
            // The checks run HERE, once per platform, over the zips the
            // targets fetched back (package-testing
            // molecule/ps80-binary-tarball/tasks/main.yml). In post/always so
            // a failed platform does not stop the others from being checked.
            runSbomChecks(product: 'ps', failureResult: 'UNSTABLE')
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
        moleculeParallelPostDestroy(operatingsystems(), env.MOLECULE_DIR)
      }
    }
  }
}
