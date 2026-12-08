import groovy.json.JsonBuilder

// Fires a Claude Routine with one text turn. credentials is the prefix of its two Jenkins string
// credentials, <prefix>_ID and <prefix>_TOKEN. Runs inside a node. A job that did its work but
// could not say so still did its work, so a failed fire (missing credentials included) only logs.
void call(String name, String credentials, String text) {
    try {
        writeFile file: 'routine-fire.json', text: new JsonBuilder([text: text]).toString()
        withCredentials([
            string(credentialsId: "${credentials}_ID", variable: 'ROUTINE_ID'),
            string(credentialsId: "${credentials}_TOKEN", variable: 'ROUTINE_TOKEN')
        ]) {
            sh '''
                set -eu
                curl -fsS --connect-timeout 10 --max-time 60 -X POST \
                    "https://api.anthropic.com/v1/claude_code/routines/${ROUTINE_ID}/fire" \
                    -H "Authorization: Bearer ${ROUTINE_TOKEN}" \
                    -H "anthropic-version: 2023-06-01" \
                    -H "anthropic-beta: experimental-cc-routine-2026-04-01" \
                    -H "Content-Type: application/json" \
                    --data @routine-fire.json
            '''
        }
    } catch (e) {
        echo "Could not fire the ${name}: ${e.message}"
    } finally {
        sh 'rm -f routine-fire.json'
    }
}
