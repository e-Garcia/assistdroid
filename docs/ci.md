# CI and releases (Forgejo)

`.forgejo/workflows/android.yaml` mirrors alice-mobile's workflow. Forgejo runs it instead of `.github/workflows/ci.yml`
once a `.forgejo` directory exists; GitHub still runs `ci.yml`.

- Runs on the `android` runner label (image `alice-android-ci:1`, Gradle home on the runner host, shared with alice-mobile).
- Steps: install NDK 28.2.13676358 + CMake 3.22.1 -> shared debug key -> unit tests -> lint -> debug APKs (arm64 only) -> attach to the run.
- On a push to `main` or a `v*` tag it publishes pre-release `v<versionName>` (from `assistdroid/build.gradle.kts`) with the APK and
  `SHA256SUMS`. If that release already exists, nothing happens. **Bump `versionName` to cut a new release.**
- Repo secret `ANDROID_DEBUG_KEYSTORE` (base64 of ser-8's `~/.android/debug.keystore`) makes APKs install over the ones built on
  ser-8. Without it the key is generated and the phone needs the old app removed first.
- Not verified from the dev machine: that the runner image can install the NDK, and the first release upload. If the build fails on
  the NDK step, bake `ndk;28.2.13676358` and `cmake;3.22.1` into `ci/android/Dockerfile` in alice-mobile and rebuild the image.
- Check runs and releases at `https://ser-8.bear-cloud.ts.net:3000/alice-fleet/android-ai-harness/actions` and `/releases`.
