# AGENTS.md

## Environment & Build Flags

- **JDK**: Java 21 is required (`kotlin { jvmToolchain(21) }`, matching `.github/workflows/test.yml` and `.github/workflows/ktlint.yml`).
- **`-PisGithubActions`**: Passing `-PisGithubActions` skips applying `MavenRepoAuthPlugin` (which looks for local `~/.m2/settings.xml` publishing credentials) and matches the flags used in GitHub Actions workflows.

## Git Pre-Commit Hook Setup

Local Gradle builds (`compileKotlin`, `check`, and IDE sync via `prepareKotlinBuildScriptModel`) automatically install `.git/hooks/pre-commit` when `.git` is present and `-PisGithubActions` is not passed.

On a fresh clone **before** running the first local build, install the `ktlintCheck` Git pre-commit hook explicitly so commits cannot bypass formatting checks:

```bash
./gradlew addKtlintCheckGitPreCommitHook -PisGithubActions
```

> Note: `.idea/ktlint-plugin.xml` configures the IntelliJ KtLint plugin in `DISTRACT_FREE` mode, so always rely on the pre-commit hook and the Gradle ktlint commands below before committing.

## Linting & Formatting

Formatting rules for `*.kt` and `*.kts` files are configured in `.editorconfig` and enforced by `org.jlleitschuh.gradle.ktlint` (`ktlint` 1.2.1).

- **Check formatting** (matches `.github/workflows/ktlint.yml`):
  ```bash
  ./gradlew ktlintCheck -PisGithubActions
  ```
- **Auto-format Kotlin sources and Gradle `.kts` scripts**:
  ```bash
  ./gradlew ktlintFormat -PisGithubActions
  ```

## Testing

- **Run unit and property tests** (matches `.github/workflows/test.yml` on pull requests):
  ```bash
  ./gradlew test -PisGithubActions
  ```
- **Run tests with local Cardano ledger snapshots** (forwards `-Dkotlinx.cbor.ledgerDir`; missing `guild.cbor`, `preprod.cbor`, or `mainnet.cbor` files are skipped via JUnit assumptions before buffer allocation, and blank `-PledgerDir` values fall back to `src/test/resources`):
  ```bash
  ./gradlew test -PisGithubActions -PledgerDir=/path/to/ledgers
  ```
- **Run dedicated ledger verification tests** (downloads `guild` and `preprod` fixtures from GitHub releases into `build/fixtures` when `-PledgerDir` is omitted; add `-PmainnetFixture` to include the 64 GiB heap `mainnet` run):
  ```bash
  ./gradlew ledgerTest -PisGithubActions
  ./gradlew ledgerTest -PisGithubActions -PledgerDir=/path/to/ledgers
  ```
