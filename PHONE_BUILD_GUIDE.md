# Build the APK using only an Android phone

This project includes a GitHub Actions workflow so the Android build can run on a hosted Linux runner. You do not need Android Studio or a local Android SDK on your phone.

## One-time setup

1. Sign in to GitHub in your Android browser or the GitHub app.
2. Create a new repository (for example, `Java2Bedrock-Porter`). A private repository is fine.
3. Upload the contents of this project folder to the repository root. Make sure `.github/workflows/android-build.yml` is included. If your mobile browser hides dot-folders, create the `.github/workflows` folders in GitHub's web editor and add `android-build.yml` there.
4. Commit the files to the `main` branch.

## Build and download

1. Open the repository's **Actions** tab.
2. Select **Android APK**.
3. Tap **Run workflow** if it has not already run after your commit.
4. Open the completed run and scroll to **Artifacts**.
5. Download `Java2Bedrock-Porter-debug-apk` and extract the downloaded ZIP on your phone.
6. Tap `app-debug.apk` to install. Android may ask you to allow installs from that browser or file manager.

The workflow compiles a debug APK using JDK 17, Gradle 8.9, Android Gradle Plugin 8.7.3, and Android SDK 35. The first successful hosted build is still required to verify that the source compiles.

## Notes

- GitHub Actions builds in the cloud; the phone is used for source upload, triggering the build, and downloading the APK.
- Do not share repository secrets or personal access tokens in chat.
- This is an unsigned debug APK suitable for personal testing, not a Play Store release.
- To rebuild, commit source changes or manually run the workflow again.
