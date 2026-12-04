import groovy.json.JsonBuilder

// Fires the release Routine (pmm-ai plugins/pmm-release/skills/release-orchestrator) with one stage
// of the release. Runs inside a node. A job that did its work but could not say so still did its
// work, so a failed fire (missing credentials included) only logs.
void call(String stage, String version) {
    try {
        writeFile file: 'release-routine.json', text: new JsonBuilder([
            text: "stage: ${stage}\nversion: ${version}\nbuild: ${env.BUILD_URL}",
        ]).toString()
        withCredentials([
            string(credentialsId: 'RELEASE_ROUTINE_ID', variable: 'ROUTINE_ID'),
            string(credentialsId: 'RELEASE_ROUTINE_TOKEN', variable: 'ROUTINE_TOKEN')
        ]) {
            sh '''
                set -eu
                curl -fsS --connect-timeout 10 --max-time 60 -X POST \
                    "https://api.anthropic.com/v1/claude_code/routines/${ROUTINE_ID}/fire" \
                    -H "Authorization: Bearer ${ROUTINE_TOKEN}" \
                    -H "anthropic-version: 2023-06-01" \
                    -H "anthropic-beta: experimental-cc-routine-2026-04-01" \
                    -H "Content-Type: application/json" \
                    --data @release-routine.json
            '''
        }
    } catch (e) {
        echo "Could not fire the release Routine (${stage}): ${e.message}"
    } finally {
        sh 'rm -f release-routine.json'
    }
}
