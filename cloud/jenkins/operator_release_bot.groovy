// Operator release bot: one pass over the release tracking issues in Percona-Lab/operator-release-bot.
// It reads ticked boxes and comment commands, starts the release builds QA asked for and writes the
// results back to the issue. Its state lives on a branch of that repo (one per operator), so a pass on
// any agent carries on where the last one stopped. The bot code and README are in that repo.
//
// One job per operator runs this file; the job name picks the operator below. The jobs live in the
// release-bot folder, which holds their Jenkins API and Claude credentials.
// RELEASE auto (the default) works on every release-X.Y.Z branch of the operator repo without a vX.Y.Z tag,
// so a new release needs no change here. An empty RELEASE pauses the bot.

def QA = 'jvpasinatto,eleo007,valmiranogueira,DhruthiKV' // GitHub logins allowed /accept-failure and /count-run
def BOTS = [
    'psmdbo-release-bot': [
        operator: 'psmdb',
        maintainers: QA,
        mirror: 'percona/percona-server-mongodb-operator',
    ],
    'pgo-release-bot': [
        operator: 'pg',
        maintainers: QA,
        mirror: '', // the bot keeps a public release issue for PSMDB only
    ],
]
def bot = BOTS[env.JOB_BASE_NAME]
if (bot == null) {
    error "No release bot is set up for job ${env.JOB_BASE_NAME}; add it to BOTS"
}

pipeline {
    agent {
        label 'launcher-x64'
    }
    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        timeout(time: 15, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '500'))
    }
    environment {
        OPERATOR = "${bot.operator}"
    }
    triggers {
        cron('H/3 * * * *')
    }
    parameters {
        string(name: 'RELEASE', defaultValue: 'auto', description: 'auto: every release branch without a tag. Or one version, e.g. 0.0.1 with BRANCH main for the rehearsal. Empty pauses the bot.')
        string(name: 'BRANCH', defaultValue: '', description: 'Operator branch for a single RELEASE. Empty: release-<RELEASE>. Not used with auto.')
        string(name: 'SINCE', defaultValue: '', description: 'Ignore builds started before this UTC date, e.g. 2026-11-20. Empty: all builds of the release branch.')
        string(name: 'BOT_BRANCH', defaultValue: 'main', description: 'Branch of Percona-Lab/operator-release-bot to run, e.g. to check a bot fix before merging it. The timer always uses main.')
        string(name: 'MAINTAINERS', defaultValue: bot.maintainers, description: 'GitHub logins allowed /accept-failure and /count-run besides repo maintainers.')
        string(name: 'MIRROR', defaultValue: bot.mirror, description: 'Repo of the public release issue (statuses and images only, edited once a day), PSMDB only. Empty turns it off. Rehearsals are never mirrored in auto mode.')
        booleanParam(name: 'DRY_RUN', defaultValue: false, description: 'Read only: no GitHub writes, no builds started.')
    }
    stages {
        stage('Bot pass') {
            when {
                expression { params.RELEASE?.trim() }
            }
            steps {
                withCredentials([
                    string(credentialsId: 'GITHUB_API_TOKEN', variable: 'GH_TOKEN'),
                    usernamePassword(credentialsId: 'PSMDBO_RELEASE_BOT_JENKINS_API', usernameVariable: 'JENKINS_USER', passwordVariable: 'JENKINS_TOKEN'),
                    string(credentialsId: 'PSMDBO_RELEASE_BOT_ANTHROPIC_KEY', variable: 'RELEASE_BOT_ANTHROPIC_API_KEY')
                ]) {
                    sh '''
                        set -e
                        # git asks this helper for the token, so it never lands in .git/config
                        helper='!f() { echo username=x-access-token; echo "password=$GH_TOKEN"; }; f'
                        repo=https://github.com/Percona-Lab/operator-release-bot.git
                        if [ -d bot/.git ]; then
                            git -C bot -c credential.helper= -c credential.helper="$helper" fetch -q origin "$BOT_BRANCH"
                            git -C bot reset -q --hard FETCH_HEAD
                        else
                            rm -rf bot
                            git -c credential.helper= -c credential.helper="$helper" clone -q --branch "$BOT_BRANCH" "$repo" bot
                        fi

                        set -- --version "$RELEASE" --sandbox Percona-Lab/operator-release-bot \
                            --state-root .state --maintainers "$MAINTAINERS"
                        # psmdb is the bot's default; passing it only for other operators keeps older bot branches working
                        if [ "$OPERATOR" != psmdb ]; then set -- "$@" --operator "$OPERATOR"; fi
                        if [ -n "$BRANCH" ]; then set -- "$@" --branch "$BRANCH"; fi
                        if [ -n "$SINCE" ]; then set -- "$@" --since "$SINCE"; fi
                        if [ -n "$MIRROR" ]; then set -- "$@" --mirror "$MIRROR"; fi
                        if [ "$DRY_RUN" != true ]; then set -- "$@" --apply --trigger; fi

                        docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp \
                            -e GH_TOKEN -e JENKINS_USER -e JENKINS_TOKEN -e RELEASE_BOT_ANTHROPIC_API_KEY \
                            -v "$WORKSPACE/bot:/w" -w /w python:3.13 \
                            jenkins/run-once.sh "$@"
                    '''
                }
            }
        }
    }
}
