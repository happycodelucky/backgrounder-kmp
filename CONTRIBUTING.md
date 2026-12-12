# Contributing

Thanks for contributing. This repo uses [mise](https://mise.jdx.dev) as the task contract — every build, test, lint, docs, and changeset action is a `mise run <task>`.

## Reporting bugs

Open an issue on [GitHub](https://github.com/happycodelucky/backgrounder-kmp/issues) using the structured bug report form, including:

- Your platform target (Android API level, iOS version, macOS version, JVM) and Kotlin/Gradle versions.
- A minimal reproducer — ideally a `BackgroundWorker` + a `WorkRequest` + the observed behaviour.
- The log output around the failure (search for `Backgrounder/<taskId>` lines).

## Development environment

### Toolchain (mise)

[`mise`](https://mise.jdx.dev) pins every non-Gradle build dep: JDK, the Gradle bootstrap binary, Python (for the docs toolchain and changeset scripts), and `gh`. Versions live in [`/mise.toml`](mise.toml) and match what CI runs.

```bash
brew install mise        # one-time, any directory
mise trust               # one-time per checkout, accepts mise.toml
mise install             # installs every tool at the pinned version
```

### Other prerequisites

- Latest stable Xcode that the pinned Kotlin toolchain supports (see `gradle/libs.versions.toml`). Xcode is not managed by mise; install it yourself.
- Android SDK with command-line tools; `local.properties` should set `sdk.dir`.

## Building & verifying locally

```bash
mise run check          # ktlint + ABI check + every unit test + compileKotlinMetadata
mise run format         # auto-fix ktlint findings
mise run api:dump       # regenerate <module>/api/ dumps after an intentional public API change
mise run framework      # link iOS arm64 debug framework with SKIE
mise run xcframework    # release Backgrounder.xcframework
mise run llms:check     # publish:local + verify llms.txt/llms-full.txt in every jar/AAR
```

Run `mise tasks` to list every task.

A few binding repo conventions worth knowing before you open a PR:

- **Versions live in `gradle/libs.versions.toml`** — single source of truth. Web-search the latest stable before bumping any version.
- **Kotlin is pinned to the highest version the Swift-interop toolchain supports** — check `gradle/libs.versions.toml` before bumping; interop compatibility wins over the nominal version floor.
- **Apple platform-name casing is preserved in identifiers** — `IOSCoroutineBridge`, not `IosCoroutineBridge`.
- **`internal` by default**; widen visibility only when needed.
- **Public API stability**: every module's public surface is tracked under `<module>/api/`. If you change public API intentionally, run `mise run api:dump` and commit the diff.
- **Every public `suspend fun` reachable from Swift** carries `@Throws(...)` listing the domain exceptions it can actually throw — never `CancellationException`, which bridges to Swift's native `CancellationError` automatically. Public methods carry `@ObjCName(swiftName = ...)` so the Swift call site reads like Swift.
- **Changesets**: any PR touching release scope (`.changeset/config.toml`) must add a changeset (`mise run changeset`) and replace its *Unfilled* callout with the release note, or carry the `no-changeset` label if nothing reaches consumers.

## Building the docs site

```bash
mise run docs:install   # install pinned mkdocs toolchain into the active python
mise run docs:serve     # local preview at http://localhost:8000 (auto-runs docs:dokka)
mise run docs:build     # what CI runs; strict mkdocs build (generates llms.txt + llms-full.txt)
mise run docs:check     # nav coverage, recipes have code blocks, Dokka populated
```

`mkdocs build --strict` fails on broken internal links and dead anchors. `docs/check.py` enforces structural invariants: every page is referenced from the site navigation, every recipe has at least one code block, and Dokka output is populated.

## Pull requests & releases

- Fill in `.github/PULL_REQUEST_TEMPLATE.md` (no *Unfilled* callouts remaining). Agent-authored PRs open as drafts and disclose the tool/model under *AI assistance*.
- CI runs ktlint, ABI validation, all unit tests, release XCFramework assembly, `llms:check`, and strict docs validation.
- Releases come from changesets: merges to `main` keep one rolling **Release vX.Y.Z** PR up to date; merging it publishes to Maven Central and GitHub Releases (SPM), then deploys the docs site. See [`.github/PUBLISHING.md`](.github/PUBLISHING.md).
