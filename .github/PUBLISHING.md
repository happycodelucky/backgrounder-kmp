# Publishing

Backgrounder ships via two independent channels from `.github/workflows/release.yml`:

- **Maven Central** — `:backgrounder`, `:background-monitor`, and `:backgrounder-gradle-plugin` (Android AARs, `kotlinMultiplatform` metadata, per-target klibs, JVM JARs, Gradle plugin marker). Every published jar and AAR carries `llms.txt` + `llms-full.txt` under `META-INF/com.happycodelucky.backgrounder/<artifactId>/`.
- **GitHub Releases** (via KMMBridge) — the SKIE-enhanced `Backgrounder.xcframework` zip, attached to the `vX.Y.Z` release and referenced from the tagged `Package.swift`. For pure-Swift SPM consumers.

## Changeset-driven releases

Releases are driven by changesets under [`.changeset/`](../.changeset/README.md):

1. Every PR touching a file in release scope (`.changeset/config.toml`) adds a changeset (`mise run changeset`) — or carries the `no-changeset` label when nothing reaches consumers.
2. Merging to `main` with pending changesets triggers `.github/workflows/release-pr.yml`, which maintains one rolling **Release vX.Y.Z** PR on `release/next`. That PR bumps `version=` in `gradle.properties`, rewrites every `x-release-version`-marked snippet (e.g. `README.md`), inserts the release section into `docs/changelog.md`, and deletes consumed changesets.
3. Merging the Release PR triggers `.github/workflows/release.yml`, which publishes all three Maven artifacts to Central Portal, publishes `Backgrounder.xcframework.zip` to the `vX.Y.Z` GitHub Release (tagging a detached release commit carrying the remote-binary `Package.swift`), and deploys the docs site.

Never edit `version=` in `gradle.properties` by hand.

## Manual releases, pre-releases, and dry runs

Via GitHub Actions (`workflow_dispatch` on `.github/workflows/release.yml`) or locally (`mise run publish:maven`):

- **Dry run (`dryRun=true` / `--dryrun`)** — runs `publishToMavenCentral`, uploading to Central Portal staging only. Review at https://central.sonatype.com/ and Publish or Drop by hand. Nothing is tagged and no XCFramework is published.
- **Pre-release** — pass `version=X.Y.Z-rc.1` (from any branch). Cuts a pre-release without touching `gradle.properties` or deploying the docs site.
- **Retry** — leave `version` empty on `main` to resume a release whose Maven Central publish succeeded before SPM failed.

The `automaticRelease = false` flag in `mavenPublishing { }` is what keeps dry runs safe. Do not flip it.

## Credentials

The four `MAVEN_CENTRAL_*` secrets (`MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `MAVEN_CENTRAL_SIGNING_KEY`, `MAVEN_CENTRAL_SIGNING_KEY_PASSWORD`) live on the `continuous-deployment` GitHub environment. Local dry runs or manual publishes read the corresponding `ORG_GRADLE_PROJECT_*` env vars or `~/.gradle/gradle.properties`.

## Local verification

```bash
mise run publish:local  # install next X.Y.Z-SNAPSHOT to ~/.m2
mise run llms:check     # publish:local + verify llms.txt/llms-full.txt in every jar/AAR
mise run spm:dev        # rebuild debug XCFramework + flip Package.swift to local path
mise run spm:restore    # restore committed Package.swift
mise run xcframework    # rebuild release Backgrounder.xcframework
```
