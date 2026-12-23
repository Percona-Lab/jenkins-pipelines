// Fires the release Routine (pmm-ai plugins/pmm-release/skills/release-orchestrator) with one stage
// of the release. Runs inside a node. With no version (a failed Versions stage) there is nothing
// for the Routine to act on, so it does not fire.
void call(String stage, String version, String rcBuild = '') {
    if (!version) {
        echo "Not firing the release Routine (${stage}): no version"
        return
    }
    fireRoutine("release Routine (${stage})", 'RELEASE_ROUTINE',
        "stage: ${stage}\nversion: ${version}\nbuild: ${env.BUILD_URL}" + (rcBuild ? "\nrc_build: ${rcBuild}" : ''))
}
