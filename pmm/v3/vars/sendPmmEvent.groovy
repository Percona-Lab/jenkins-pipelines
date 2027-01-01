import groovy.json.JsonBuilder

// Sends one event to the PMM automation through IT's Windmill.
// Runs inside a node. A failed send (missing credentials included) only logs, like fireRoutine.
void call(String event, Map payload) {
    try {
        writeFile file: 'pmm-event.json', text: new JsonBuilder([event: event, eventPayload: payload]).toString()
        withCredentials([
            string(credentialsId: 'PMM_EVENTS_URL', variable: 'EVENTS_URL'),
            string(credentialsId: 'PMM_EVENTS_SECRET', variable: 'EVENTS_SECRET')
        ]) {
            sh '''
                set -eu
                curl -fsS --connect-timeout 10 --max-time 60 -X POST "${EVENTS_URL}" \
                    -H "Content-Type: application/json" \
                    -H "X-API-Key: ${EVENTS_SECRET}" \
                    -H "Idempotency-Key: ${BUILD_TAG}" \
                    --data-binary @pmm-event.json
            '''
        }
    } catch (e) {
        echo "Could not send ${event} to the PMM automation: ${e.message}"
    } finally {
        sh 'rm -f pmm-event.json'
    }
}
