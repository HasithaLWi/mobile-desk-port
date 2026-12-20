# Persistent Android Release Signing Setup

Without a persistent signing keystore, GitHub Actions falls back to a freshly generated debug key on every runner — meaning Android requires uninstalling the old APK before installing a newer version.

## 1. Generate a Keystore (Once, Locally)
```powershell
keytool -genkeypair -v `
  -keystore mobidock-release.jks `
  -keyalg RSA -keysize 2048 -validity 10000 `
  -alias mobidock
```
Keep `mobidock-release.jks` and its passwords **out of git**.

## 2. Encode & Add GitHub Repository Secrets
Convert the `.jks` file to Base64:
```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("mobidock-release.jks")) | Set-Clipboard
```

In GitHub → **Settings → Secrets and variables → Actions**, add:
* `ANDROID_KEYSTORE_BASE64` — pasted Base64 string
* `ANDROID_KEYSTORE_PASSWORD` — keystore password
* `ANDROID_KEY_ALIAS` — `mobidock`
* `ANDROID_KEY_PASSWORD` — key password

In your release workflow, decode `ANDROID_KEYSTORE_BASE64` to a temp file and export `ANDROID_KEYSTORE_PATH` before running Gradle (`android/app/build.gradle.kts` already picks up all four `ANDROID_KEYSTORE_*` environment variables automatically).
