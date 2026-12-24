# The permanent signing key

Android installs an update over an app only if both are signed with the same key. Releases up to
0.10.53 each had a new throwaway key, which is why every one was a separate app. From 0.11.0 on,
all releases use one permanent key. It is never in the repository.

**The key for this app already exists.** It was created on 2026-12-23, and its fingerprint is in
`signing/certificate.sha256`. Don't create another one. Of the steps below, only 1 and 2 are left
to do, once: keep `wurm-signing-key.zip` in a safe place and add the two secrets on GitHub.

## How a key is created

**On Windows**, download `scripts/create-signing-key.ps1` from this repository and run it in
PowerShell from the folder it is in:

```powershell
powershell -ExecutionPolicy Bypass -File .\create-signing-key.ps1
```

**On macOS, Linux or in Termux on the phone** (`pkg install openssl-tool`), download
`scripts/create-signing-key.sh` and run:

```bash
bash create-signing-key.sh
```

The key is created on your device and nothing is uploaded. You get a folder `wurm-signing-key`
in your home folder:

| File | Purpose | Private? |
| --- | --- | --- |
| `wurm-signing-key.p12` | The key | **Yes** |
| `WURM_SIGNING_KEYSTORE.txt` | The same key as text, for GitHub | **Yes** |
| `WURM_SIGNING_PASSWORD.txt` | Its password | **Yes** |
| `certificate.sha256.txt` | Its fingerprint | No, this is public |

Then do these three things:

1. **Copy the whole folder to a second private place**, such as a password manager or a USB
   stick. If the key is lost, the installed app can never be updated again, and everyone has to
   move to a new app with a backup.
2. **Add two secrets on GitHub.** In the repository, open Settings → Secrets and variables →
   Actions → New repository secret. Create `WURM_SIGNING_KEYSTORE` and `WURM_SIGNING_PASSWORD`,
   each containing exactly the text of the file with the same name. With GitHub's command-line
   tool, that is:

   ```bash
   gh secret set WURM_SIGNING_KEYSTORE --repo Russianranger/wurm-android < WURM_SIGNING_KEYSTORE.txt
   gh secret set WURM_SIGNING_PASSWORD --repo Russianranger/wurm-android < WURM_SIGNING_PASSWORD.txt
   ```

3. **Add the fingerprint** from `certificate.sha256.txt` as the last line of
   `signing/certificate.sha256` and commit that to `mod-launcher-test`. The push publishes the
   release.

Don't send the three private files to anyone, and don't paste them into a chat.

## Every release

1. In `version.properties`, raise `versionName` and `versionCode`, set `releaseTag` to match,
   and set the title and the notes file. Nothing else needs a new version number.
2. Push to `mod-launcher-test`.

The build job never sees the key: it builds and tests two unsigned APKs, the normal app and the
diagnostics version. A separate job that runs no build code signs both and publishes them. It
refuses to publish if

- the version code is not higher than in every earlier permanent release,
- the app ID or the fingerprint differs from an earlier permanent release,
- the key doesn't match the fingerprint, or
- signing changed anything inside the APK.

A tag that is already published is never changed. Pull requests and local builds become a
separate app with the ID `…wurmlauncher.preview`, so they can't touch the permanent one.

## If publishing fails

| Message | What to do |
| --- | --- |
| The permanent signing key is not set up | Add both secrets (step 2). |
| …has no fingerprint yet | Do step 3. The message shows the line; compare it with your file. |
| This is not the permanent key | A secret holds another key. Restore it from your backup. Never change the fingerprint to get past this. |
| versionCode … must be higher | Raise `versionCode` in `version.properties`. |

After correcting a secret, open the failed run under Actions and choose **Re-run failed jobs**.

**If someone else gets the key**, they could make updates that phones accept. Delete the two
secrets, and keep the old key: with it, a release can still hand over to a new key, because
Android 13 and newer support that. Don't publish anything until that is prepared.

## Building the permanent app yourself (optional)

Set these for Gradle, and the managed APKs come out signed. `keytool -list -keystore
wurm-signing-key.p12` shows the alias.

```bash
export WURM_SIGNING_STORE=/path/to/wurm-signing-key.p12
export WURM_SIGNING_ALIAS=wurm
export WURM_SIGNING_PASSWORD="$(cat /path/to/WURM_SIGNING_PASSWORD.txt)"
export WURM_SIGNING_KEY_PASSWORD="$WURM_SIGNING_PASSWORD"
```
