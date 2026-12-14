# Niagram ARM64 CI

The feature branch's **Niagram ARM64** Actions workflow installs JDK 21,
SDK and Build Tools 37, NDK 27.2.12479018 and CMake 3.31.6, recurses into
submodules, and invokes the checked-in Gradle wrapper.

Pushes build a release-optimized, test-signed ARM64 artifact after release
unit tests. No real Telegram API credentials are needed in the workflow;
configure your own API ID/hash in the app when the branch supports that
setup. With no fork-specific Firebase configuration, Firebase push is
not available. An ephemeral per-run key makes test APKs unsuitable as
in-place updates: a different key cannot replace a previous test install
under the same application ID.

For a stable, updatable build:

1. Under Settings → Environments, protect **niagram-release** with
   required reviewers and limit its deployment branch to
   `feature/media-feed-privacy-ci`. Add the release signing secrets to
   that environment only. Do not put them under **niagram-ci**.
2. Register Android app `top.nkbe.niagram.mediafeed` in a Firebase
   project and configure Firebase Cloud Messaging. Add the base64-encoded
   `google-services.json` as `NIAGRAM_GOOGLE_SERVICES_JSON_B64`
   on **niagram-release**. Optionally configure this separately for
   **niagram-ci** to test FCM. The workflow verifies the package match.
3. Add `NIAGRAM_KEYSTORE_B64`, `NIAGRAM_KEY_ALIAS`,
   `NIAGRAM_KEYSTORE_PASSWORD`, and `NIAGRAM_KEY_PASSWORD` as release
   environment secrets. Set environment variable `NIAGRAM_SIGNER_SHA256`
   to the expected signer certificate's plain hex SHA-256 digest.
4. From Actions → Niagram ARM64 → Run workflow, choose
   `feature/media-feed-privacy-ci` and enable **Sign with the protected
   release key**. Verify the resulting artifact; the workflow does not
   create a GitHub Release or publish anything to the Play Store.

Every artifact includes the signed APK, signing verification, Android
package/ABI metadata, and SHA-256 checksum. Artifacts are temporary.
For public distribution, attach corresponding GPLv3 source and notices
from the exact build commit, including required dependency source,
before publishing a release. An APK passing artifact checks does not
verify Telegram login, FCM delivery or playback on a physical Moto G73.


GitHub requires a workflow to exist on the default branch for manual dispatch.
While this workflow is feature-branch-only, use its push-triggered tester build;
do not modify the default branch just to enable stable dispatch.
