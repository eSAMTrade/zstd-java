# Publishing to Maven Central

The project publishes:

```text
com.esamtrade:zstd:<version>
```

Releases:

| Version | Released | Contents |
|---|---|---|
| `1.6.0.3` | 2026-12-23 | First release, with zstd 1.6.0 |

Maven Central releases are immutable: a published version can be neither replaced nor removed.

## What a release contains

| Artifact | Contents |
|---|---|
| `zstd-<v>.jar` | Java classes (JNI, plus FFM for Java 22+) and every native library |
| `zstd-<v>-<platform>.jar` | the same classes with a single native library; `cloud` has three |
| `zstd-<v>.aar` | Android: `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |
| `-sources`, `-javadoc`, `.pom`, `.module`, `-cyclonedx.json` | metadata |

Native platforms: Linux (`amd64`, `i386`, `aarch64`, `arm`, `ppc64`, `ppc64le`, `s390x`,
`riscv64`, `loongarch64`), macOS (`x86_64`, `aarch64`), Windows (`amd64`, `x86`, `aarch64`) and
FreeBSD (`amd64`, `i386`).

AIX (`ppc64`) is **not** built: there is no runner or cross compiler for it.

## Prerequisites (once)

1. The `com.esamtrade` namespace is verified in the [Central Portal](https://central.sonatype.com/).
2. A Central Portal user token. Its generated username and password, not the account password,
   are the publishing credentials.
3. An OpenPGP signing key whose public part is on a public keyserver.
4. In the GitHub repository, an environment named `maven-central`, preferably with required
   reviewers so that every release is approved by hand. Its secrets:

   | Secret | Value |
   |---|---|
   | `CENTRAL_TOKEN_USERNAME` | token username |
   | `CENTRAL_TOKEN_PASSWORD` | token password |
   | `GPG_PRIVATE_KEY` | ASCII-armored private key |
   | `GPG_PASSPHRASE` | its passphrase |

   ```bash
   gh secret set GPG_PRIVATE_KEY --env maven-central < .publish-secrets/private-key.asc
   gh secret set GPG_PASSPHRASE --env maven-central < .publish-secrets/gpg_passphrase.txt
   gh secret set CENTRAL_TOKEN_USERNAME --env maven-central   # prompts for the value
   gh secret set CENTRAL_TOKEN_PASSWORD --env maven-central
   ```

   `.publish-secrets/` is ignored by Git. Never commit or print its contents.

## Versions

The `version` file holds the version of the next release. `-PreleaseVersion=<version>` overrides
it. The version is part of the native library names, so all libraries of a release must be built
with the same one; the build refuses any other.

Check that a version is unused:

```bash
curl -s -o /dev/null -w '%{http_code}\n' \
    https://repo1.maven.org/maven2/com/esamtrade/zstd/<version>/    # 404 means free
```

## Release from GitHub (normal way)

1. Make sure the `build` workflow is green on the commit to release.
2. Tag it and push the tag. The tag sets the version:

   ```bash
   git tag v<version> && git push origin v<version>
   ```

3. The `release` workflow builds every native library, runs the tests, and waits for the
   approval of the `maven-central` environment.
4. After approval it signs, uploads, releases and waits until the deployment is `PUBLISHED`.
5. Update the `version` file to the next version, and the list of releases above.

A job that fails because a download was refused (429) or timed out can be started again on the same
tag, once the whole run has ended: `gh run rerun <run-id> --failed`.

Confirm at `https://central.sonatype.com/artifact/com.esamtrade/zstd`. Search and
`repo1.maven.org` can lag behind.

## Release from a workstation

The zstd sources must be checked out: `git submodule update --init`.

A single machine cannot build all platforms, so the native libraries come from a `build` run of
the commit being released (with the wanted version in the `version` file). Do not push a `v*` tag
when releasing this way, or the version gets published twice.

```bash
rm -rf jvm/build/native
gh run download <run-id> -n natives -D jvm/build/native

export ANDROID_HOME=<android sdk>
export ORG_GRADLE_PROJECT_signingInMemoryKey="$(<.publish-secrets/private-key.asc)"
export ORG_GRADLE_PROJECT_signingInMemoryKeyPassword="$(<.publish-secrets/gpg_passphrase.txt)"
read -r -p "Central token username: " ORG_GRADLE_PROJECT_mavenCentralUsername
read -r -s -p "Central token password: " ORG_GRADLE_PROJECT_mavenCentralPassword; echo
export ORG_GRADLE_PROJECT_mavenCentralUsername ORG_GRADLE_PROJECT_mavenCentralPassword

./gradlew --no-daemon publishAndReleaseToMavenCentral -PskipNative -PrequireAllNatives

unset ORG_GRADLE_PROJECT_mavenCentralUsername ORG_GRADLE_PROJECT_mavenCentralPassword \
      ORG_GRADLE_PROJECT_signingInMemoryKey ORG_GRADLE_PROJECT_signingInMemoryKeyPassword
```

The upload refuses to start without a signing key, an Android SDK or any required native
library, or with a `-SNAPSHOT` version, and it runs the test suite first.

## Check the artifacts without uploading

```bash
./gradlew publishToMavenLocal        # host platform only; signed if a signing key is exported
ls ~/.m2/repository/com/esamtrade/zstd/
```

## Consumers

```kotlin
implementation("com.esamtrade:zstd:<version>")          // JVM, all platforms
implementation("com.esamtrade:zstd:<version>@aar")      // Android
implementation("com.esamtrade:zstd:<version>:linux_amd64") // one platform only
```
