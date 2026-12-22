// runSbomChecks.groovy — run package-testing's SBOM checks on this agent, over
// the collections the molecule targets fetched back (*_sbom.zip, written by
// package-testing tasks/check_sbom.yml).
//
// Shared by the PXB and PS molecule jobs so the two cannot drift apart. Runs in
// the package-testing checkout, with the virtenv from installMoleculeBookwormMysql.
//
// Usage (in a stage post/always, before the junit step for sbom-junit.xml):
//   runSbomChecks(product: 'pxb')
//   runSbomChecks(product: 'ps', testFile: 'pytest-tests/test_ps_sbom.py')
//   runSbomChecks(product: 'pxb', failureResult: 'UNSTABLE')
//
// failureResult is what a failing check or tool install makes the build and
// stage: FAILURE by default (the package jobs). The binary tarball jobs pass
// UNSTABLE, so an SBOM finding is reported without turning the build red or
// stopping what the job triggers on success.
//
// Settings default to the job environment, where the jobs set them from their
// parameters: SBOM_EXTERNAL_TOOLS, SBOM_VULN_MODE, SBOM_EXPECTED_PLATFORMS.
// SBOM_CHECK_MODE and SBOM_LICENSE_STRICT reach pytest through the environment.

def call(Map args = [:]) {
    // cyclonedx-cli is pinned to a release and checked against its SHA256 before
    // it is installed, so a replaced release asset cannot run on the agent.
    // Keep in sync with pxb/jenkins/pxb-docker-tests.groovy.
    def CDX_VERSION      = 'v0.33.1'
    def CDX_SHA256_X64   = 'bfc8b2538da86fe239bc53658bbb63c1c8c510a293c1e6891aa5bea5d3c58746'
    def CDX_SHA256_ARM64 = 'b2e9fdf9665ef49868a2ec012171c6e785dcd69745bc5869e53e4f4bfb096a5f'

    def product = args.product
    if (!product) {
        error('runSbomChecks: product is required (pxb or ps)')
    }
    def testFile = args.get('testFile', "pytest-tests/test_${product}_sbom.py")
    def externalTools = args.get('externalTools', env.SBOM_EXTERNAL_TOOLS).toString() == 'true'
    def vulnMode = args.get('vulnMode', env.SBOM_VULN_MODE ?: 'warn').toString()
    def expectedPlatforms = args.get('expectedPlatforms', env.SBOM_EXPECTED_PLATFORMS ?: '').toString()
    def failureResult = args.get('failureResult', 'FAILURE').toString()
    if (!(failureResult in ['FAILURE', 'UNSTABLE'])) {
        error("runSbomChecks: failureResult must be FAILURE or UNSTABLE (got ${failureResult})")
    }

    // Tools are installed once, on this agent -- not on every target, where they
    // needed per-AMI workarounds and a 1.4 GB trivy database each. A failed
    // install is caught so the checks below still run and report the missing
    // tool per platform, instead of aborting before any junit exists.
    //
    // One catchError per tool: with a shared one, a failed trivy install skipped
    // the cyclonedx download too, and every platform then failed for both.
    if (externalTools) {
        if (vulnMode != 'off') {
            catchError(buildResult: failureResult, stageResult: failureResult) {
                // 'binary', not the default auto-detect: on a Debian agent that
                // picks the APT path, which sets up a package repo via
                // lsb_release and fails on a minimal image.
                installTrivy(method: 'binary')
                sh 'trivy --version'
            }
        }
        catchError(buildResult: failureResult, stageResult: failureResult) {
            // rm first, and no "|| true": a failed download or checksum must
            // not leave an older binary behind. The pinned release goes to a
            // temp file and is installed only once its SHA256 matches.
            // --version proves it starts; the agent may lack ICU, hence the
            // invariant-globalization flag the python wrapper also sets.
            sh """
                set -e
                ARCH=\$(uname -m)
                case "\$ARCH" in
                    aarch64) CDX_ASSET=cyclonedx-linux-arm64; CDX_SHA256=${CDX_SHA256_ARM64} ;;
                    x86_64)  CDX_ASSET=cyclonedx-linux-x64;   CDX_SHA256=${CDX_SHA256_X64} ;;
                    *) echo "Unsupported architecture for cyclonedx-cli: \$ARCH"; exit 1 ;;
                esac
                rm -rf sbom-tools
                mkdir sbom-tools
                CDX_TMP=\$(mktemp)
                curl -fsSL -o "\$CDX_TMP" \
                    https://github.com/CycloneDX/cyclonedx-cli/releases/download/${CDX_VERSION}/\${CDX_ASSET}
                echo "\${CDX_SHA256}  \$CDX_TMP" | sha256sum -c -
                install -m 0755 "\$CDX_TMP" sbom-tools/cyclonedx
                rm -f "\$CDX_TMP"
                DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=1 sbom-tools/cyclonedx --version
            """
        }
    }

    // A failing check sets failureResult, but the caller's junit step still
    // publishes. The test file binds the product; SBOM_FETCHED keeps only the
    // collections whose manifest names it.
    catchError(buildResult: failureResult, stageResult: failureResult) {
        sh """
            . virtenv/bin/activate
            export SBOM_FETCHED='*_sbom.zip'
            export SBOM_EXPECTED_PLATFORMS='${expectedPlatforms}'
            export CYCLONEDX_BIN="\$PWD/sbom-tools/cyclonedx"
            export TRIVY_BIN="\$(command -v trivy || echo trivy)"
            python -m pytest -v -p no:cacheprovider ${testFile} --junitxml=sbom-junit.xml
        """
    }
}
