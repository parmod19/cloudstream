# Persistent APK signing

Master builds of this fork use the `prereleaseDebug` variant. Its package ID stays
`com.lagradost.cloudstream3.prerelease.debug`, and it is signed with one persistent
keystore so Android can install later builds as updates.

## One-time setup

Create a private keystore on a trusted computer with JDK 17 or newer:

```bash
keytool -genkeypair -v \
  -keystore cloudstream-release.jks \
  -alias cloudstream \
  -keyalg RSA -keysize 2048 -validity 10000
```

Choose and save the keystore password and key password. Do not commit or upload
`cloudstream-release.jks` to this public repository.

Convert the keystore to one-line Base64:

- Linux / macOS / Termux: `base64 -w 0 cloudstream-release.jks`
- Windows PowerShell:
  `[Convert]::ToBase64String([IO.File]::ReadAllBytes("cloudstream-release.jks"))`

In GitHub, open **parmod19/cloudstream → Settings → Secrets and variables → Actions**
and add these repository secrets:

| Secret name | Value |
| --- | --- |
| `SIGNING_KEYSTORE_BASE64` | The complete one-line Base64 output |
| `SIGNING_KEY_ALIAS` | `cloudstream` (or the alias you chose) |
| `SIGNING_STORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_PASSWORD` | Key password |

After adding all four secrets, run the **Artifact Build** workflow from a push to
`master`. Master builds will use the same key and can update one another. Pull
request builds remain debug-signed and are for testing only.

**Keep a secure backup of the keystore and passwords.** If the keystore is lost,
future APKs cannot update installs signed with it. Never publish the keystore or
put its passwords in source code.
