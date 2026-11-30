// slackUploadFile throws after a non-200 file POST:
// SlackUploadFileRunner already read the body, then logs it again
// ("Response content has been already consumed"). A caught failure
// must not change the build result. The stack trace still appears.

def upload(String channel, String filePath) {
    if (!channel || !filePath || !fileExists(filePath)) {
        echo "WARNING: Slack upload skipped for ${filePath}"
        return
    }
    for (int attempt = 1; attempt <= 3; attempt++) {
        try {
            slackUploadFile(channel: channel, filePath: filePath)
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
