Map imageBuildContext(String imagePostfix) {
    return [
        'orchestrator': ['./orchestrator/Dockerfile', './orchestrator'],
        'backup8.0'   : ['./percona-xtrabackup-8.0/Dockerfile', './percona-xtrabackup-8.0'],
        'backup8.4'   : ['./percona-xtrabackup-8.x/Dockerfile', './percona-xtrabackup-8.x'],
        'router8.0'   : ['./mysql-router/Dockerfile', './mysql-router'],
        'router8.4'   : ['./mysql-router/Dockerfile.84', './mysql-router'],
        'psmysql8.0'  : ['./percona-server-8.0/Dockerfile', './percona-server-8.0'],
        'psmysql8.4'  : ['./percona-server-8.4/Dockerfile', './percona-server-8.4'],
        'toolkit'     : ['./percona-toolkit/Dockerfile', './percona-toolkit'],
        'haproxy'     : ['./haproxy/Dockerfile', './haproxy'],
    ][imagePostfix]
}

List selectedImages() {
    def images = ['orchestrator', 'backup8.0', 'backup8.4', 'router8.0', 'router8.4', 'psmysql8.0', 'psmysql8.4', 'toolkit', 'haproxy']
    // params are null on the first run after a new parameter is added, so treat null as enabled
    return images.findAll { params[imageBuildParam(it)] != false }
}

String imageBuildParam(String imagePostfix) {
    return 'BUILD_' + imagePostfix.toUpperCase().replace('.', '_')
}

void build(String IMAGE_POSTFIX){
    def spec = imageBuildContext(IMAGE_POSTFIX)
    if (!spec) {
        error("Unknown image postfix: ${IMAGE_POSTFIX}")
    }
    sh """
        set -e

        cd ./source/
        docker build --no-cache --squash --progress plain \
            -t perconalab/percona-server-mysql-operator:${GIT_PD_BRANCH}-${IMAGE_POSTFIX} \
            -f ${spec[0]} ${spec[1]}
    """
}
void pushImageToDocker(String IMAGE_POSTFIX){
     withCredentials([usernamePassword(credentialsId: 'hub.docker.com', passwordVariable: 'PASS', usernameVariable: 'USER'), file(credentialsId: 'DOCKER_REPO_KEY', variable: 'docker_key')]) {
        sh """
            sg docker -c '
              set -e

                if [ ! -d ~/.docker/trust/private ]; then
                    mkdir -p ~/.docker/trust/private
                    cp "${docker_key}" ~/.docker/trust/private/
                fi

                docker login -u '${USER}' -p '${PASS}'
                docker push perconalab/percona-server-mysql-operator:${GIT_PD_BRANCH}-${IMAGE_POSTFIX}
                docker logout
            '
            echo "perconalab/percona-server-mysql-operator:${GIT_PD_BRANCH}-${IMAGE_POSTFIX}" >> list-of-images.txt
        """
    }
}
void generateImageSummary(filePath) {
    def images = readFile(filePath).trim().split("\n")

    def report = "<h2>Image Summary Report</h2>\n"
    report += "<p><strong>Total Images:</strong> ${images.size()}</p>\n"
    report += "<ul>\n"

    images.each { image ->
        report += "<li>${image}</li>\n"
    }

    report += "</ul>\n"
    return report
}
pipeline {
    parameters {
        string(
            defaultValue: 'main',
            description: 'Tag/Branch for percona/percona-docker repository',
            name: 'GIT_PD_BRANCH')
        string(
            defaultValue: 'https://github.com/percona/percona-docker',
            description: 'percona/percona-docker repository',
            name: 'GIT_PD_REPO')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-orchestrator',
            name: 'BUILD_ORCHESTRATOR')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-backup8.0',
            name: 'BUILD_BACKUP8_0')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-backup8.4',
            name: 'BUILD_BACKUP8_4')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-router8.0',
            name: 'BUILD_ROUTER8_0')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-router8.4',
            name: 'BUILD_ROUTER8_4')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-psmysql8.0',
            name: 'BUILD_PSMYSQL8_0')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-psmysql8.4',
            name: 'BUILD_PSMYSQL8_4')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-toolkit',
            name: 'BUILD_TOOLKIT')
        booleanParam(
            defaultValue: true,
            description: 'Build and push perconalab/percona-server-mysql-operator:<GIT_PD_BRANCH>-haproxy',
            name: 'BUILD_HAPROXY')
    }
    agent {
         label 'docker-x64-min'
    }
    environment {
        PATH = "${WORKSPACE}/node_modules/.bin:$PATH" // Add local npm bin to PATH
        DOCKER_REPOSITORY_PASSPHRASE = credentials('DOCKER_REPOSITORY_PASSPHRASE')
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
    }

    stages {
        stage('Prepare') {
            steps {
                git branch: 'master', url: 'https://github.com/Percona-Lab/jenkins-pipelines'
                sh """
                    export GIT_REPO=$GIT_PD_REPO
                    export GIT_BRANCH=$GIT_PD_BRANCH

                    # sudo is needed for better node recovery after compilation failure
                    # if building failed on compilation stage directory will have files owned by docker user
                    sudo git config --global --add safe.directory '*'
                    sudo git reset --hard
                    sudo git clean -xdf
                    sudo rm -rf source
                    ./cloud/local/checkout
                """
                stash includes: "cloud/**" , name: "checkout"
            }
        }
        stage('Build ps docker images') {
            steps {
                unstash "checkout"
                sh """
                   sudo mv ./source ./operator-source
                   export GIT_REPO=$GIT_PD_REPO
                   export GIT_BRANCH=$GIT_PD_BRANCH
                   ./cloud/local/checkout
                """
                script {
                    def images = selectedImages()
                    if (images.isEmpty()) {
                        error('No images selected to build')
                    }
                    images.each { image ->
                        retry(3) {
                            build(image)
                        }
                    }
                }
            }
        }
        stage('Push Images to Docker registry') {
            steps {
                script {
                    selectedImages().each { image ->
                        pushImageToDocker(image)
                    }
                }
            }
        }
    }
    post {
        always {
            script {
                if (fileExists('list-of-images.txt')) {
                    def summary = generateImageSummary('list-of-images.txt')

                    addSummary(icon: 'symbol-aperture-outline plugin-ionicons-api',
                        text: "<pre>${summary}</pre>"
                    )
                    // Also save as a file if needed
                    writeFile(file: 'image-summary.html', text: summary)
                } else {
                    echo 'No list-of-images.txt file found - skipping summary generation'
                }
            }
            sh '''
                sudo docker rmi -f \$(sudo docker images -q) || true
            '''
            deleteDir()
        }
        unstable {
            slackSend channel: '#cloud-dev-ci', color: '#F6F930', message: "Building of PS docker images unstable. Please check the log ${BUILD_URL}"
        }
        failure {
            slackSend channel: '#cloud-dev-ci', color: '#FF0000', message: "Building of PS docker images failed. Please check the log ${BUILD_URL}"
        }
    }
}

