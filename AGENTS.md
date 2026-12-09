# AGENTS.md

## Multi-Module Layout

- **`:kotlinx-cbor`** (`technology.westberg:kotlinx-cbor`): General-purpose RFC 8949-compliant CBOR streaming and buffer codec (`Cbor`, `CborChannel`, `CborDecoderConfig`, `CborEncoderConfig`, `CborBignum`, `CborDateTime`, `CborRational` (`Tag 30`), `CborUri`, `CborEmbedded`, `CborTags`, `CborDiagnosticNotation`, `CanonicalMap`, `CanonicalMapBuilder`). Contains zero Cardano-specific domain types.
- **`:kotlinx-cbor-dsl`** (`technology.westberg:kotlinx-cbor-dsl`): Idiomatic Kotlin DSL module (`api(project(":kotlinx-cbor"))`) providing `@CborDsl` imperative AST builders (`cborArray`, `cborMap`), pure value/tag scopes (`cborValue`, `cborTagged`, `cborEmbedded`), semantic scalar/tag helpers, and zero-AST streaming generation (`cborBytes`, `writeCbor`). Contains zero Cardano-specific domain types.
- **`:kotlinx-cbor-cardano`** (`technology.westberg:kotlinx-cbor-cardano`): Opt-in Cardano extension module (`api(project(":kotlinx-cbor"))`) providing Cardano-specific CBOR types (`PlutusData`, `KeepRaw<T>`, `CborSet<T>` (`Tag 258`), `CborOrderedMap<K, V>` (`nonempty_omap`), `UnitInterval` / `NonNegativeInterval` / `PositiveInterval` (`Tag 30`), `CardanoEra` presets (`BYRON`..`DIJKSTRA`)) and multi-era ledger models (including Dijkstra sub-transactions, guards, Plutus V4, and Leios/Peras blocks) only.
- **`:kotlinx-cbor-cardano-dsl`** (`technology.westberg:kotlinx-cbor-cardano-dsl`): Idiomatic Kotlin DSL module (`api(project(":kotlinx-cbor-cardano"))`, `api(project(":kotlinx-cbor-dsl"))`) providing `@CborDsl` builders (`plutusData`, `nativeScript`, `cardanoTxBody`) and era-aware wrapper helpers (`keepRaw`, `cborSet`, `unitInterval`, `nonNegativeInterval`, `positiveInterval`).
- **Scope Boundary**: `kotlinx-cbor` is strictly a CBOR parsing and encoding library (`:kotlinx-cbor` for RFC 8949 codecs and `:kotlinx-cbor-cardano` for Cardano-specific CBOR primitives and multi-era ledger data structures). Ouroboros Node-to-Node (N2N) and Node-to-Client (N2C) networking and multiplexing are out of scope for this repository, and cryptographic hashing capabilities (such as `Blake2b-256` digests for transaction IDs, block hashes, or script hashes) are strictly out of scope now and in the future—callers should hash `KeepRaw` byte slices (`KeepRaw.rawBytes()` / `KeepRaw.rawSlice`) externally. Generic JSON support (now or in the future) and untyped object-graph (`Map`/`List`/scalar) conversion are also strictly out of scope for `kotlinx-cbor` (only `PlutusData` implements Cardano's detailed Plutus JSON schema); human-readable inspection, debugging, and fixture authoring focus on two-way `cbor-diag` processing (`cbor -> diag` and `diag -> cbor`) via `CborDiagnosticNotation`.

## Environment & Build Flags

- **JDK**: Java 21 is required (`kotlin { jvmToolchain(Versions.JAVA) }`, matching `.github/workflows/test.yml` and `.github/workflows/ktlint.yml`).
- **Snapshot coordinates & local Maven publishing**: `Versions.PROJECT` in `buildSrc/src/main/kotlin/Versions.kt` is `0.2.0-SNAPSHOT` across `technology.westberg:kotlinx-cbor`, `technology.westberg:kotlinx-cbor-dsl`, `technology.westberg:kotlinx-cbor-cardano`, and `technology.westberg:kotlinx-cbor-cardano-dsl` (`0.1.0` on Maven Central). Downstream consumers testing local snapshot builds publish unsigned artifacts into `~/.m2/repository` via `./gradlew publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false` and include `mavenLocal()` in `repositories`.
- **`-PisGithubActions`**: Passing `-PisGithubActions` matches the flag used in GitHub Actions workflows and skips auto-running `installKtlintGitPreCommitHook` during `compileKotlin`, `check`, and IDE sync in `build.gradle.kts` (historically it also skipped `MavenRepoAuthPlugin` when local `~/.m2/settings.xml` publishing credentials were absent).

## Git Pre-Commit Hook Setup

Local Gradle builds (`compileKotlin`, `check`, and IDE sync via `prepareKotlinBuildScriptModel`) incrementally copy the tracked `scripts/git-pre-commit.sh` script to the active Git `pre-commit` hook (`rwxr-xr-x`) via `installKtlintGitPreCommitHook` when `-PisGithubActions` is not passed, validating `scripts/git-pre-commit.sh` with `bash -n` (and `shellcheck` when available on `PATH`) before writing so a broken script never overwrites a working `.git/hooks/pre-commit` file. `InstallGitHookTask` resolves `core.hooksPath` via `git config --path --get core.hooksPath` (resolving relative paths against the repository root) and falls back to `<common-git-dir>/hooks/pre-commit` across standard `.git` clones and Git worktrees (`gitdir:` / `commondir`) when `core.hooksPath` is unset, skipping cleanly when `.git` or `git` is missing or when `core.hooksPath` is empty, unwritable, or a non-directory target such as `/dev/null`.

On a fresh clone or Git worktree **before** running the first local build, install the tracked pre-commit hook explicitly so commits cannot bypass formatting checks:

```bash
./gradlew installKtlintGitPreCommitHook
```

At commit time, `scripts/git-pre-commit.sh` reads NUL-delimited staged paths via `git --no-pager diff --cached --name-status -z`, exports the staged index via `git checkout-index --all --prefix` (cleaning temporary exports on `EXIT`, `INT`, `TERM`, and `HUP`), and incrementally syncs staged files into per-worktree `<git-dir>/pre-commit-staged/workspace` via `cmp -s` and `<git-dir>/pre-commit-staged/paths.nul` (purging deleted or unstaged files while keeping `.gradle` and `build` caches). It then unsets `GIT_DIR`, `GIT_WORK_TREE`, `GIT_INDEX_FILE`, and `GIT_PREFIX`, sets `GIT_CEILING_DIRECTORIES`, and runs `<git-dir>/pre-commit-staged/workspace/gradlew --project-dir <git-dir>/pre-commit-staged/workspace` without touching unstaged working-tree files or build scripts—executing `checkLineEndings checkScriptsAndWorkflows -PisGithubActions` for non-Kotlin staged commits and `ktlintCheck :buildSrc:ktlintCheck -PisGithubActions -PktlintStagedTargetsFile=.gradle/ktlint-staged-targets.nul` (which also runs `checkLineEndings` and `checkScriptsAndWorkflows`) for Kotlin, `.editorconfig`, or build-definition commits (writing `*` when `.editorconfig` or build definitions change so all staged Kotlin and Gradle `.kts` files are checked, while reusing the configuration cache enabled in `gradle.properties`).

> Note: `.idea/ktlint-plugin.xml` configures the IntelliJ KtLint plugin in `DISTRACT_FREE` mode, so always rely on the pre-commit hook and the Gradle ktlint commands below before committing.

## Linting & Formatting

Formatting rules are isolated in `.editorconfig` (`root = true`, `LF` defaults, `CRLF` for `*.bat`) alongside `.gitattributes`, enforced for `*.kt` and `*.kts` files by `org.jlleitschuh.gradle.ktlint` (`Versions.KTLINT` in `buildSrc/src/main/kotlin/Versions.kt`), across tracked text files by `checkLineEndings`, and across shell scripts and `.github/**/*.yml` files by `checkScriptsAndWorkflows` (both wired into `ktlintCheck` and `check`). `checkScriptsAndWorkflows` checks `scripts/*.sh` with `bash -n`, `gradlew` with `sh -n`, and both with `shellcheck` when `PATH` includes it (or fails if missing when `-PrequireShellcheck` is passed), and parses `.github/**/*.yml` on the JVM via `org.snakeyaml:snakeyaml-engine` (`Versions.SNAKEYAML_ENGINE` in `buildSrc`) to reject malformed YAML, duplicate keys, unclosed or invalid `${{ ... }}` expressions, invalid GitHub Actions workflow fields (such as `timeout-minutes` or `needs`), and invalid `.github/dependabot.yml` fields (`version`, `package-ecosystem`, `directory`, and `schedule.interval`). When `.git` metadata is present and `-PktlintStagedDir` is unset, `checkLineEndings` and `checkScriptsAndWorkflows` resolve tracked paths via `git --no-pager ls-files -z` (skipping untracked/ignored files, unstaged deletions, symbolic links, and `.jar`/`.cbor`/`.zst` binaries while requiring `CRLF` on `*.bat` scripts); for `-PktlintStagedDir=<dir>` snapshots, source archives without `.git`, or environments where `git` is unavailable, they fall back to walking regular files while skipping `.git`, `.gradle`, `.kotlin`, `build`, and `out` directories. Root/subproject `ktlintCheck` and `ktlintFormat` cover `main`, `test`, `packagingTest`, `samples`, `benchmark`, and project Gradle `.kts` scripts (`build.gradle.kts`, `settings.gradle.kts`), while `:buildSrc` applies `org.jlleitschuh.gradle.ktlint` directly via `:buildSrc:ktlintCheck` and `:buildSrc:ktlintFormat`. Passing `-PktlintStagedDir=<dir>` rebases `KtLintCheckTask`, `checkLineEndings`, and `checkScriptsAndWorkflows` inputs to an exported staged snapshot, and optional `-PktlintStagedTargetsFile=<nul-file>` parses NUL-delimited repository-relative paths (or `*` for all `.kt` and `.kts` files) at execution time without invalidating the configuration cache.

- **Check formatting, line endings, scripts, and workflows locally**:
  ```bash
  ./gradlew ktlintCheck :buildSrc:ktlintCheck
  ```
- **Check formatting, line endings, scripts, and workflows in CI / without pre-commit hook side effects** (matches `jobs.build` (`name: ktlint`) in `.github/workflows/ktlint.yml` on `master` pushes, pull requests, and `workflow_dispatch`, where `-PrequireShellcheck` enforces `shellcheck` presence):
  ```bash
  ./gradlew ktlintCheck :buildSrc:ktlintCheck -PisGithubActions -PrequireShellcheck --build-cache --configuration-cache
  ```
- **Validate shell scripts, GitHub Actions workflows, and Dependabot configuration directly**:
  ```bash
  ./gradlew checkScriptsAndWorkflows
  ./gradlew checkScriptsAndWorkflows -PisGithubActions --build-cache --configuration-cache
  ```
- **Check tracked text file line endings, trailing whitespace, and final newlines directly**:
  ```bash
  ./gradlew checkLineEndings -PisGithubActions
  ```
- **Auto-format Kotlin sources, `buildSrc`, and Gradle `.kts` scripts**:
  ```bash
  ./gradlew ktlintFormat :buildSrc:ktlintFormat
  ```
- **Clear cached ktlint reports and intermediate outputs** (in `kotlinx-cbor-root` and subprojects):
  ```bash
  ./gradlew clean
  ```

## Explicit API & ABI Validation

- **Strict explicit API mode**: `KotlinJvmProjectExtension.explicitApi()` in `build.gradle.kts` enables `ExplicitApiMode.Strict` on main compilations across all four subprojects (`:kotlinx-cbor:compileKotlin`, `:kotlinx-cbor-dsl:compileKotlin`, `:kotlinx-cbor-cardano:compileKotlin`, and `:kotlinx-cbor-cardano-dsl:compileKotlin`) while keeping `compileTestKotlin`, `compilePackagingTestKotlin`, `compileSamplesKotlin`, and `compileBenchmarkKotlin` at `ExplicitApiMode.Disabled`. Every declaration in `src/main/kotlin` must declare an explicit visibility modifier (`public`, `internal`, `protected`, or `private`) and every `public` function or property must declare an explicit return type. Mark non-API helpers `internal` or `private` so accidental public symbols fail compilation immediately.
- **Reference ABI baselines**: Kotlin ABI validation (`BinariesSource.MAVEN_PUBLICATIONS`) tracks JVM binary descriptors for all four published artifacts in `kotlinx-cbor/api/kotlinx-cbor.api`, `kotlinx-cbor-dsl/api/kotlinx-cbor-dsl.api`, `kotlinx-cbor-cardano/api/kotlinx-cbor-cardano.api`, and `kotlinx-cbor-cardano-dsl/api/kotlinx-cbor-cardano-dsl.api`.
- **Verify ABI compatibility locally** (standalone check included in `check` and `jobs.build` of `.github/workflows/test.yml`):
  ```bash
  ./gradlew checkKotlinAbi -PisGithubActions --build-cache --configuration-cache
  ```
- **Update reference `.api` dumps after intentional public API changes**:
  ```bash
  ./gradlew updateKotlinAbi -PisGithubActions
  ```

## Testing

- **Bounded daemon and Dokka worker memory**: `gradle.properties` enables `org.gradle.configuration-cache=true` and configures `-Xmx2g -XX:MaxMetaspaceSize=1g` for both `org.gradle.jvmargs` and `kotlin.daemon.jvmargs`, and `build.gradle.kts` bounds Dokka `ProcessIsolation` workers (`maxHeapSize = "2g"`, `-XX:MaxMetaspaceSize=1g`) so concurrent HTML and Javadoc generation stays within GitHub Actions runner memory limits.
- **Layered CI, Gradle, JUnit, subprocess, and fixture timeouts**:
  - **GitHub Actions workflows**: `.github/workflows/test.yml` enforces `timeout-minutes: 20` on `jobs.build` (`name: build`) and `timeout-minutes: 25` on `jobs.ledger` (`name: ledger`) and uploads JUnit XML/HTML artifacts on `if: failure() || cancelled()`; `.github/workflows/ktlint.yml` enforces `timeout-minutes: 10` on `jobs.build` (`name: ktlint`).
  - **Gradle tasks**: `build.gradle.kts` and `buildSrc/build.gradle.kts` set a `15m` default `Task.timeout` on all `Test` tasks (`:buildSrc:test`, `:kotlinx-cbor:test`, `:kotlinx-cbor:packagingTest`, `:kotlinx-cbor-cardano:test`, `:kotlinx-cbor-cardano:packagingTest`), with a `2g` max heap on `:buildSrc:test` and `8g` on subproject `Test` tasks, while `kotlinx-cbor-cardano/build.gradle.kts` sets `10m` on `fetchLedgerFixtures` and `30m` on `ledgerTest`. Override locally with `-PtestTimeoutMinutes=<minutes>` or `-PfixtureTaskTimeoutMinutes=<minutes>`.
  - **JUnit 6.1.3**: `build.gradle.kts` and `buildSrc/build.gradle.kts` configure `junit.jupiter.execution.timeout.default=1m` and `junit.jupiter.execution.timeout.lifecycle.method.default=1m` on JUnit's default `SAME_THREAD` mode (preserving thread-confined `Arena.ofConfined()` tests). Long-running suites declare `@Timeout` overrides (`5m` on `PublishingAndJavaApiTest`, `CardanoPublishingAndJavaApiTest`, and `KotlinXCborParseLedgerTest` `guild`/`preprod`, `20m` on `KotlinXCborParseLedgerTest` `mainnet`). Override or disable locally on forked `Test` JVMs via `-Djunit.jupiter.execution.timeout.default=<duration>`, `-Djunit.jupiter.execution.timeout.lifecycle.method.default=<duration>`, or `-Djunit.jupiter.execution.timeout.mode=disabled`.
  - **Child JVM processes**: `PublishingAndJavaApiTest.runProcess` and `CardanoPublishingAndJavaApiTest.runProcess` redirect combined stdout/stderr to a temporary file before waiting, enforce a `60s` per-process timeout across `javac`, `java`, and `K2JVMCompiler` invocations, and forcibly destroy timed-out child process trees (`Process.descendants()`). Override locally via `-Dkotlinx.cbor.subprocessTimeoutSeconds=<seconds>`.
  - **Fixture archive downloads & CLI prerequisites (`scripts/fetch-fixtures.sh`)**: `scripts/fetch-fixtures.sh` verifies `sha256sum` upfront, skips network tools and downloads offline when cached `build/fixtures/<name>.cbor` already matches `scripts/fixtures.sha256`, and validates `timeout` (or `gtimeout` on macOS), GitHub CLI `gh` with valid authentication (`GH_TOKEN`, `GITHUB_TOKEN`, or `gh auth login`), and `zstd` before attempting any release download. Each `gh release download` invocation is bounded to `300` seconds by default via `FIXTURE_DOWNLOAD_TIMEOUT` and cleans up temporary `build/fixtures/.download.*` directories on timeout, error, or signal termination. Override locally via `FIXTURE_DOWNLOAD_TIMEOUT=<seconds>` (forwarded automatically by `fetchLedgerFixtures`).
- **Compiled `README.md` samples (`samples`, `runSamples`, `verifyReadmeSamples`)**: Each subproject defines a non-published `samples` source set (`src/samples/kotlin` and `src/samples/java`) that depends on `implementation(project)` **without** `associateWith` on `main` (preventing sample access to `internal` `MemorySegment` or `TrustedSlice` APIs) and compiles Java 21 samples with `--release 21 -Xlint:all -Werror` without `--enable-preview`. `runSamples` executes every Kotlin and Java 21 sample `main` entrypoint in an isolated Java 21 JVM process, and root `verifyReadmeSamples` verifies exact parity between tagged `<!-- sample: <path> -->` blocks in `README.md`, `kotlinx-cbor/README.md`, `kotlinx-cbor-dsl/README.md`, `kotlinx-cbor-cardano/README.md`, and `kotlinx-cbor-cardano-dsl/README.md` and the compiled `samples` sources (as well as `Versions.PROJECT` coordinates and unsigned `publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false` instructions). Both tasks are decoupled from `test` (keeping `./gradlew test` and `./gradlew :kotlinx-cbor:test` fast without spawning sample JVMs) and wired into root and subproject `check` as well as `jobs.build` in `.github/workflows/test.yml`, while `VerifyPublishedArtifactsTask` and `packagingTest` enforce that `samples` classes never enter published JARs:
  ```bash
  ./gradlew runSamples verifyReadmeSamples -PisGithubActions --build-cache --configuration-cache
  ```
- **GPG signing rules**: `build.gradle.kts` configures GPG CLI signing (`useGpgCmd()` unless `-PsigningInMemoryKey` is provided) and skips `signAllPublications()` during local, staging, and `check` runs unless Maven Central publication tasks (`publishToMavenCentral`, `publishAndReleaseToMavenCentral`, `publishAllPublicationsToMavenCentralRepository`, `publishMavenPublicationToMavenCentralRepository`, `prepareMavenCentralPublishing`, or `publish`) are requested or `-PRELEASE_SIGNING_ENABLED=true` (or `-PsignAllPublications=true`) is passed explicitly. Passing `-PRELEASE_SIGNING_ENABLED=false` disables signing explicitly across all tasks, and explicit `RELEASE_SIGNING_ENABLED` overrides defer to `com.vanniktech.maven.publish` without duplicate property configuration errors.
- **Validate `buildSrc` plugins/tasks and run `buildSrc` unit tests** (enforces stricter `ValidatePlugins` checks with `failOnWarning = true` and runs `:buildSrc:test` on JUnit Platform; Gradle does not wire `:buildSrc:check` into root `check`):
  ```bash
  ./gradlew :buildSrc:check -PisGithubActions --build-cache --configuration-cache
  ```
- **Run unified CI verification** (matches `jobs.build` (`name: build`) in `.github/workflows/test.yml` on `master` pushes, pull requests, and `workflow_dispatch`, surfacing all `buildSrc`, test, `packagingTest`, sample execution/parity (`runSamples`, `verifyReadmeSamples`), ABI, KDoc/Dokka, and staged Maven defects in one `--continue` pass with one configuration-cache entry):
  ```bash
  ./gradlew :buildSrc:check test packagingTest runSamples verifyReadmeSamples checkKotlinAbi verifyPublishedArtifacts -PRELEASE_SIGNING_ENABLED=false -PisGithubActions --build-cache --configuration-cache --continue
  ```
- **Run full lifecycle `check` locally** (runs `ktlintCheck` across project Kotlin sources and `.kts` scripts, `checkLineEndings`, `checkScriptsAndWorkflows`, `test`, `packagingTest`, `runSamples`, `verifyReadmeSamples`, `checkKotlinAbi`, and `verifyPublishedArtifacts` without requiring GPG keys; add `:buildSrc:check` to also lint, validate, and test `:buildSrc`):
  ```bash
  ./gradlew check -PisGithubActions --build-cache --configuration-cache --continue
  ```
- **Run `buildSrc` checks, unit, and packaging tests standalone**:
  ```bash
  ./gradlew :buildSrc:check test packagingTest -PisGithubActions --build-cache --configuration-cache --continue
  ```
- **Verify staged Maven publications, Javadoc JARs, `.module` metadata, aggregated Dokka HTML, and `packagingTest` consumer gates standalone** (stages each subproject unsigned by default into its isolated `<module>/build/staging-maven` repository, runs `packagingTest`, verifies raw sidecar digests and normalizes `-SNAPSHOT` timestamps into `build/reports/verify-published-artifacts/staged-manifest.txt` via `generateStagedPublicationManifest`, builds both per-module Dokka Javadoc (`dokkaGeneratePublicationJavadoc`, also wired directly into subproject `check`) and aggregated `build/dokka/html` with `reportUndocumented = true` and `failOnWarning = true`, and runs `VerifyPublishedArtifactsTask` over checksums, `maven-metadata.xml`, `.module` metadata, exact POM/`.module` dependencies, JAR entries, 100% `.api`-backed Javadoc HTML coverage, rendered module/package docs, and internal/cross-module/external Dokka links; use `./gradlew cleanStagingMaven` for manual staging cleanup):
  ```bash
  ./gradlew verifyPublishedArtifacts -PisGithubActions --build-cache --configuration-cache
  ```
- **Publish unsigned artifacts to local Maven (`~/.m2/repository`)** (skips GPG signing automatically unless `-PRELEASE_SIGNING_ENABLED=true` is passed; pass `-PRELEASE_SIGNING_ENABLED=false` to force unsigned local snapshot publishing regardless of ambient Gradle properties):
  ```bash
  ./gradlew publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false -PisGithubActions --build-cache --configuration-cache
  ```
- **Verify build and configuration cache serialization locally**:
  ```bash
  ./gradlew ktlintCheck :buildSrc:ktlintCheck -PisGithubActions --build-cache --configuration-cache
  ./gradlew :buildSrc:check test packagingTest runSamples verifyReadmeSamples checkKotlinAbi verifyPublishedArtifacts -PRELEASE_SIGNING_ENABLED=false -PisGithubActions --build-cache --configuration-cache --continue
  ./gradlew check -PisGithubActions --build-cache --configuration-cache --continue
  ./gradlew publishToMavenLocal -PisGithubActions --build-cache --configuration-cache
  ./gradlew publishToMavenCentral -PmavenCentralUsername=dryRun -PmavenCentralPassword=dryRun -PisGithubActions --configuration-cache --dry-run
  ./gradlew ledgerTest -PisGithubActions --build-cache --configuration-cache --dry-run
  ```
- **Run tests with local Cardano ledger snapshots** (forwards `-Dkotlinx.cbor.ledgerDir`; missing `guild.cbor`, `preprod.cbor`, or `mainnet.cbor` files are skipped via JUnit assumptions before buffer allocation, and blank `-PledgerDir` values fall back to `src/test/resources`):
  ```bash
  ./gradlew test -PisGithubActions -PledgerDir=/path/to/ledgers --configuration-cache --continue
  ```
- **Run dedicated ledger verification tests** (matches `jobs.ledger` (`name: ledger`) in `.github/workflows/test.yml` after `jobs.build` on `master` pushes, `workflow_dispatch` dispatches, and same-repository or public pull requests, skipping private fork pull requests; caches/downloads `guild` and `preprod` fixtures from GitHub releases into `build/fixtures` and fails if expected files are missing when `-PledgerDir` is omitted, while `-PledgerDir` skips absent files via JUnit assumptions; passing `-PmainnetFixture` sets `maxHeapSize = "512m"` on `:kotlinx-cbor-cardano:ledgerTest` (`-Dkotlinx.cbor.mainnetFixture=true`) to verify bounded-memory streaming over the multi-gigabyte `mainnet` snapshot):
  ```bash
  ./gradlew ledgerTest -PisGithubActions --build-cache --configuration-cache --continue
  ./gradlew ledgerTest -PisGithubActions -PmainnetFixture --build-cache --configuration-cache --continue
  ./gradlew ledgerTest -PisGithubActions -PledgerDir=/path/to/ledgers --configuration-cache --continue
  ```
- **Run local CBOR benchmarks (`:kotlinx-cbor:cborBenchmark`)** (compares `CborChannel`, bounded streaming, `CborParser` token streaming, and an optional external `cbortree` JAR via `-PcbortreeJar=/path/to/cbortree.jar`, forwarding CLI arguments via `-PbenchmarkArgs` with `--mode=generated|guild|preprod|mainnet|file` and optional JVM flags via `-PbenchmarkJvmArgs`):
  ```bash
  ./gradlew -PisGithubActions \
    -PcbortreeJar=../cbortree/build/libs/cbortree-0.5.0-NEWM-SNAPSHOT.jar \
    :kotlinx-cbor:cborBenchmark \
    '-PbenchmarkArgs=--mode=generated --size=10000 --warmup=15 --measurements=9 --iterations=50' \
    '-PbenchmarkJvmArgs=--enable-preview -XX:+UseG1GC'
  ```
- **Strict JUnit discovery**: All Gradle `Test` tasks (`:buildSrc:test`, `test`, `packagingTest`, and `ledgerTest`) configure `-Djunit.platform.discovery.issue.severity.critical=WARNING` in `build.gradle.kts` and `buildSrc/build.gradle.kts` and fail on JUnit Platform discovery warnings or errors. `@Test` methods must return `Unit` (declare an explicit `: Unit` return type on expression-bodied tests such as `= runBlocking { ... }` when the trailing expression returns a non-`Unit` value).
- **Strict Kotlin compiler warnings**: All `KotlinCompile` tasks across subprojects (`build.gradle.kts`) and `:buildSrc` (`buildSrc/build.gradle.kts`) configure `allWarningsAsErrors.set(true)` and fail on any Kotlin compiler warning. Because cached or `UP-TO-DATE` tasks skip compiler diagnostics, pass `--rerun-tasks` when re-verifying warnings across unchanged inputs:
  ```bash
  ./gradlew :buildSrc:check test packagingTest -PisGithubActions --rerun-tasks --continue
  ```
