// A normal upload rejection returns without throwing when failOnError
// is false, so the retry would never run. failOnError makes that
// rejection throw. The consumed-response bug also throws. A caught
// failure must not change the build result.

def upload(String channel, String filePath) {
    if (!channel || !filePath || !fileExists(filePath)) {
        echo "WARNING: Slack upload skipped for ${filePath}"
        return
    }
    for (int attempt = 1; attempt <= 3; attempt++) {
        try {
            slackUploadFile(channel: channel, filePath: filePath, failOnError: true)
            return
        } catch (Exception err) {
            if (err instanceof InterruptedException) {
                throw err
            }
            echo "WARNING: Slack upload attempt ${attempt}/3 failed for ${filePath}: ${err}"
        }
    }
    echo "WARNING: Slack upload gave up on ${filePath}. Build stays SUCCESS."
}

return this
