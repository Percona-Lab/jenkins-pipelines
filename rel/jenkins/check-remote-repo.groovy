def awsCredentials = [[$class: 'AmazonWebServicesCredentialsBinding', credentialsId: '4422eb0c-26be-4454-8823-fc76b9b3b120']]

void sendMessage(String REPO_NAME, String REPO_URL) {
    TAGS = sh (
        script: "cat ${REPO_NAME}.newtags",
        returnStdout: true
    )
 
    if (TAGS) {
        slackSend channel: "${ReposSlackMap["$REPO_NAME"]}", color: '#00FF00', message: "[${JOB_NAME}]: New tag(s) have been created for ${REPO_NAME}, please check the following link(s):\n${TAGS}"
    } else {
        sh (script: "rm -rf ${REPO_NAME}.newtags", returnStdout: false)
    }
}
void checkRepo(String REPO_NAME, String REPO_URL) {
    popArtifactFile("${REPO_NAME}.last")
    // Changes to include multi-component tag names with slashes (e.g. pgbackrest's release/2.58.0)
    sh """
        if [ -s ${REPO_NAME}.last ]; then
            git ls-remote --tags --refs ${REPO_URL} | sed 's|.*refs/tags/||' | sort -u > ${REPO_NAME}.current
            cat ${REPO_NAME}.last ${REPO_NAME}.current | sort | uniq -u | awk '{print "$REPO_URL/tree/"\$1}' > ${REPO_NAME}.newtags
            mv -fv ${REPO_NAME}.current ${REPO_NAME}.last
        else
            git ls-remote --tags --refs ${REPO_URL} | sed 's|.*refs/tags/||' | sort -u > ${REPO_NAME}.last
            : > ${REPO_NAME}.newtags
        fi
        
    """
    pushArtifactFile("${REPO_NAME}.last")
}

void pushArtifactFile(String FILE_NAME) {
    sh """
        S3_PATH=s3://rel-repo-cache
        aws s3 ls \$S3_PATH/${FILE_NAME} || :
        aws s3 cp --quiet ${FILE_NAME} \$S3_PATH/${FILE_NAME} || :
    """
}

void popArtifactFile(String FILE_NAME) {
    sh """
        S3_PATH=s3://rel-repo-cache
        aws s3 cp --quiet \$S3_PATH/${FILE_NAME} ${FILE_NAME} || :
    """
}

def GitHubURL='https://github.com'
ReposPathMap = [
    'MongoDB':              "${GitHubURL}/mongodb/mongo",
    'MongoT':               "${GitHubURL}/mongodb/mongot",
    'MySQL':                "${GitHubURL}/mysql/mysql-server",
    'MySQLShell':           "${GitHubURL}/mysql/mysql-shell",
    'ProxySQL':             "${GitHubURL}/sysown/proxysql",
    'MyRocks':              "${GitHubURL}/facebook/mysql-5.6",
    'RocksDB':              "${GitHubURL}/facebook/rocksdb",
    'Galera':               "${GitHubURL}/codership/galera",
    'MySQL-Wsrep':          "${GitHubURL}/codership/mysql-wsrep",
    'Wsrep-API':            "${GitHubURL}/codership/wsrep-API",
    'Grafana':              "${GitHubURL}/grafana/grafana",
    'VictoriaMetrics':      "${GitHubURL}/VictoriaMetrics/VictoriaMetrics",
    'Orchestrator':         "${GitHubURL}/outbrain/orchestrator",
    'NodeExporter':         "${GitHubURL}/prometheus/node_exporter",
    'MySQLExporter':        "${GitHubURL}/prometheus/mysqld_exporter",
    'PostgreSQLExporter':   "${GitHubURL}/prometheus-community/postgres_exporter",
    'CloudWatchExporter':   "${GitHubURL}/Technofy/cloudwatch_exporter",
    'AzureMetricsExporter': "${GitHubURL}/RobustPerception/azure_metrics_exporter",
    'ClickHouseExporter':   "${GitHubURL}/ClickHouse/clickhouse_exporter",
    'Watchtower':           "${GitHubURL}/containrrr/watchtower",
    'SysBench':             "${GitHubURL}/akopytov/sysbench",
    'HAProxy':              "${GitHubURL}/haproxy/haproxy",
    'Patroni':              "${GitHubURL}/zalando/patroni",
    'PgAudit':              "${GitHubURL}/pgaudit/pgaudit",
    'PgAudit-Set-User':     "${GitHubURL}/pgaudit/set_user",
    'PgBackrest':           "${GitHubURL}/pgbackrest/pgbackrest",
    'PgGather':             "${GitHubURL}/jobinau/pg_gather",
    'PgRepack':             "${GitHubURL}/reorg/pg_repack",
    'PgBadger':             "${GitHubURL}/darold/pgbadger",
    'PgBouncer':            "${GitHubURL}/pgbouncer/pgbouncer",
    'Wal2Json':             "${GitHubURL}/eulerto/wal2json",
    'Valkey':               "${GitHubURL}/valkey-io/valkey",
    'ValkeyJSON':           "${GitHubURL}/valkey-io/valkey-json",
    'ValkeyBloom':          "${GitHubURL}/valkey-io/valkey-bloom",
    'ValkeySearch':         "${GitHubURL}/valkey-io/valkey-search",
    'ValkeyLDAP':           "${GitHubURL}/valkey-io/valkey-ldap",
    'ValkeyAudit':          "${GitHubURL}/percona/valkey-audit",
    'PgPool':               "${GitHubURL}/pgpool/pgpool2",
    'PgTDE':                "${GitHubURL}/percona/pg_tde",
    'PostGIS':              "${GitHubURL}/postgis/postgis",
    'PgStatMonitor':        "${GitHubURL}/percona/pg_stat_monitor",
    'PgVector':             "${GitHubURL}/pgvector/pgvector",
    'TimescaleDB':          "${GitHubURL}/timescale/timescaledb",
    'PgVectorScale':        "${GitHubURL}/timescale/pgvectorscale",
    'PgAnonymizer':         "https://gitlab.com/dalibo/postgresql_anonymizer",
    'PgCron':               "${GitHubURL}/citusdata/pg_cron",
    'PgPartman':            "${GitHubURL}/pgpartman/pg_partman",
    'H3-Pg':                "${GitHubURL}/postgis/h3-pg",
    'PgSimilarity':         "${GitHubURL}/eulerto/pg_similarity",
    'PgRouting':            "${GitHubURL}/pgRouting/pgrouting",
    'Rum':                  "${GitHubURL}/postgrespro/rum",
    'HLL':                  "${GitHubURL}/citusdata/postgresql-hll",
    'Unit':                 "${GitHubURL}/df7cb/postgresql-unit",
    'IP4R':                 "${GitHubURL}/RhodiumToad/ip4r",
    'CredCheck':            "${GitHubURL}/HexaCluster/credcheck",
    'PostgreSQL-Common':    "https://salsa.debian.org/postgresql/postgresql-common",
    'PostgreSQL':           "${GitHubURL}/postgres/postgres",
    'PostgreSQL-Percona':   "${GitHubURL}/percona/postgres"
    ]

ReposSlackMap = [
    'MongoDB':              "#mongodb_autofeed",
    'MongoT':               "#mongodb_autofeed",
    'MySQL':                "#mysql",
    'MySQLShell':           "#mysql",
    'ProxySQL':             "#mysql",
    'MyRocks':              "#mysql",
    'RocksDB':              "#mysql",
    'Galera':               "#mysql",
    'MySQL-Wsrep':          "#mysql",
    'Wsrep-API':            "#mysql",
    'SysBench':             "#mysql",
    'HAProxy':              '#mysql',
    'Grafana':              "#pmm-triage",
    'VictoriaMetrics':      "#pmm-triage",
    'Orchestrator':         "#pmm-triage",
    'NodeExporter':         "#pmm-triage",
    'MySQLExporter':        "#pmm-triage",
    'PostgreSQLExporter':   "#pmm-triage",
    'CloudWatchExporter':   "#pmm-triage",
    'AzureMetricsExporter': "#pmm-triage",
    'ClickHouseExporter':   "#pmm-triage",
    'Watchtower':           "#pmm-triage",
    'Patroni':              "#postgresql-build",
    'PgAudit':              "#postgresql-build",
    'PgAudit-Set-User':     "#postgresql-build",
    'PgBackrest':           "#postgresql-build",
    'PgGather':             "#postgresql-build",
    'PgRepack':             "#postgresql-build",
    'PgBadger':             "#postgresql-build",
    'PgBouncer':            "#postgresql-build",
    'Wal2Json':             "#postgresql-build",
    'PgPool':               "#postgresql-build",
    'PgTDE':                "#postgresql-build",
    'PostGIS':              "#postgresql-build",
    'PgStatMonitor':        "#postgresql-build",
    'PgVector':             "#postgresql-build",
    'TimescaleDB':          "#postgresql-build",
    'PgVectorScale':        "#postgresql-build",
    'PgAnonymizer':         "#postgresql-build",
    'PgCron':               "#postgresql-build",
    'PgPartman':            "#postgresql-build",
    'H3-Pg':                "#postgresql-build",
    'PgSimilarity':         "#postgresql-build",
    'PgRouting':            "#postgresql-build",
    'Rum':                  "#postgresql-build",
    'HLL':                  "#postgresql-build",
    'Unit':                 "#postgresql-build",
    'IP4R':                 "#postgresql-build",
    'CredCheck':            "#postgresql-build",
    'PostgreSQL-Common':    "#postgresql-build",
    'PostgreSQL':           "#postgresql-build",
    'PostgreSQL-Percona':   "#postgresql-build",
    'Valkey':               "#valkey-redis",
    'ValkeyJSON':           "#valkey-redis",
    'ValkeyBloom':          "#valkey-redis",
    'ValkeySearch':         "#valkey-redis",
    'ValkeyLDAP':           "#valkey-redis",
    'ValkeyAudit':          "#valkey-redis"
    ]

pipeline {
    agent {
        label 'micro-amazon'
    }
    triggers {
        cron('H 8 * * *')
    }
    options {
        skipStagesAfterUnstable()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        withCredentials(awsCredentials)
    }
    stages {
        stage('Check Repos') {
            steps {
                script {
                    ReposPathMap.each { repo_info ->
                        checkRepo("${repo_info.key}", "${repo_info.value}")
                    }
                }
                stash allowEmpty: true, includes: "*.newtags", name: "NewTagsFiles"
            }
        }
        stage('Sending notifications') {
            steps {
                unstash "NewTagsFiles"
                script {
                    ReposPathMap.each { repo_info ->
                        sendMessage("${repo_info.key}", "${repo_info.value}")
                    }
                }
            }
        }
    }
    post {
        always {
            archiveArtifacts artifacts: '*.newtags', allowEmptyArchive: true
            deleteDir()
        }
    }
}

