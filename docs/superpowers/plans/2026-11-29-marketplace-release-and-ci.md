# Monet on Marketplace: release readiness and CI, implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make Monet `2026.3.1` ready for its first manual JetBrains Marketplace upload. Add the family's GitHub workflows on hosted runners, and prepare the repository to go public.

**Architecture:**
- The build gains the changelog plugin, which feeds the plugin's change notes.
- The plugin description comes from a marked section of the README; `plugin.xml` gets the family's vendor block.
- The plugin verifier is pinned to three IDE builds.
- The workflows are adapted from GBrowser (public, on Marketplace, hosted runners), with JirAI's newer details where they apply.
- A new Gradle check reads the built zip's descriptor, so a release that is not ready for the listing fails in `check`.

**Tech Stack:** Gradle 9 (Kotlin DSL), IntelliJ Platform Gradle Plugin 2.20.0, `org.jetbrains.changelog` 2.5.0, GitHub Actions (`ubuntu-latest`), actionlint.

**Spec:** `docs/superpowers/specs/2026-11-29-marketplace-release-and-ci-design.md`. The main spec is `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md` (Task 4 edits its §4.3 and §8.2).

## Global Constraints

**Builds and the shared IDE**
- Pass `--no-scan` on every Gradle command.
- Never install into, restart or drive the running IntelliJ IDEA (other sessions share it). Never touch the user's RustRover.
- Never push or open a PR without Jonathan's go-ahead. Task 5 asks him.

**Reading other repos**
- Read sibling repos only from `origin/main`: `git -C ~/IdeaProjects/edgafner/JirAI show origin/main:<file>`, and `gh api repos/edgafner/GBrowser/contents/<file> --jq .content | base64 -d`.

**Version and identity**
- The version stays under the gradle.properties key **`version`**; it is not renamed to `pluginVersion`. `checkClaudePluginVersion`, `checkZipLayout` and `verifyTestCounts` read `version`. The value is **`2026.3.1`**, in both `gradle.properties` and `claude-plugin/.claude-plugin/plugin.json`.
- Plugin id `com.gafner.monet` and name `Monet` are unchanged.
- `pluginSinceBuild=263` and `pluginUntilBuild=263.*` are unchanged. RustRover's current build, 263.7307.349, must stay installable.
- **Vendor:** copy the `<vendor …>Dorkag</vendor>` line verbatim from JirAI `origin/main:src/main/resources/META-INF/plugin.xml`. Do not retype the email.
- **License:** Apache-2.0. Copy the `LICENSE` file verbatim from GBrowser's `LICENSE`, changing only the copyright line to `Copyright 2026 Dorkag`.

**Workflows**
- Only `ubuntu-latest`. No `self-hosted` labels anywhere: the repo goes public.
- Java 25 for the Gradle runtime: `actions/setup-java`, `distribution: zulu`, `java-version: 25`. The JBR 25 toolchain still comes through foojay.
- Node 24 wherever the tier a gate runs.
- No secret except `GITHUB_TOKEN` in any workflow that a `pull_request` event triggers.

**Out of scope**
- No obfuscation, no plugin signing, no Marketplace error reporter.

## Review Focus

1. **A release tag that differs from `version`**, for example `v2026.3.1`, or a tag made before the bump. `publishPlugin` would publish whatever `version` says. Expected: `release.yml` fails before publishing, naming both values. Pinned in Task 3, step 5.
2. **An IDE build the verifier or Starter cannot resolve on a hosted runner** (the 2026.3.1 RC). Expected: the job fails with the resolution error. Nothing should silently fall back to another build. Pinned in Task 2, step 2, which runs the verifier on all three builds locally first.
3. **A fork PR labeled `ready`.** It runs on a hosted runner with no repository secrets. Expected: `run-ui-tests.yml` and `build.yml` reference no `secrets.` other than `GITHUB_TOKEN`. Pinned in Task 3, step 7.
4. **A release with an empty release body,** so patchChangelog is skipped. Expected: the published change notes still come from the `## [2026.3.1]` section and are not empty. Pinned in Task 1 (`checkPluginDescriptor` asserts non-empty `<change-notes>`).
5. **The repo goes public with a local machine path left in a tracked file.** Expected: no tracked file contains the local user name or a path under the home folder. Pinned in Task 4, step 3.

---

### Task 1: Version 2026.3.1, changelog, Marketplace descriptor, and a check that pins them

**Files:**
- Modify:
  - `settings.gradle.kts` (pluginManagement `plugins {}`: `id("org.jetbrains.changelog") version "2.5.0"`)
  - `build.gradle.kts`
  - `gradle.properties`
  - `src/main/resources/META-INF/plugin.xml`, `pluginIcon.svg`; create `pluginIcon_dark.svg`
  - `README.md`
  - `CHANGELOG.md`
  - `claude-plugin/.claude-plugin/plugin.json`
  - `connector/validate-snapshot.txt` (refresh)
- Test: a new Gradle task `checkPluginDescriptor` in `build.gradle.kts`, wired into `check`.

**Interfaces:**
- Produces:
  - Gradle task `checkPluginDescriptor`, group `verification`, under `check`.
  - Gradle property `pluginRepositoryUrl=https://github.com/edgafner/Monet`.
  - README markers `<!-- Plugin description -->` and `<!-- Plugin description end -->`.
  - Changelog section `## [2026.3.1] - <today's date, YYYY-MM-DD>`.

- [ ] **Step 1: Write the failing check.** Register `checkPluginDescriptor` (group `verification`) and add it to `tasks.named("check") { dependsOn(...) }`.
  - **Inputs:** the `buildPlugin` archive and `providers.gradleProperty("version")`, the same way `checkZipLayout` declares them.
  - **What it reads:** open the zip, find the one `Monet/lib/*.jar` that contains `META-INF/plugin.xml`, and parse that descriptor with a `DocumentBuilderFactory` (already imported). The descriptor is the one `patchPluginXml` wrote.
  - **What it collects:** every problem into one list, and fails with all of them. These are the assertions:
    - `<id>` = `com.gafner.monet`; `<name>` = `Monet`;
    - `<version>` equals the `version` property;
    - `<vendor>` text = `Dorkag`, with a non-empty `email` and `url="https://dorkag.com"`;
    - `<description>` is non-empty, contains `Claude Code`, and does not contain `<!--`;
    - `<change-notes>` is non-empty;
    - `<idea-version since-build="263" until-build="263.*"/>`;
  - the same jar holds `META-INF/pluginIcon.svg` and `META-INF/pluginIcon_dark.svg`, each with `viewBox="0 0 40 40"`.

- [ ] **Step 2: Run it to see it fail.**
  Run: `./gradlew checkPluginDescriptor --no-scan`
  Expected: FAIL listing at least the version (`1.0.0-SNAPSHOT`), the vendor (`Jonathan Gafner`) and the missing change notes.

- [ ] **Step 3: Make it pass.**
  - **`gradle.properties`:** set `version=2026.3.1` and add `pluginRepositoryUrl=https://github.com/edgafner/Monet`.
  - **`plugin.json`:** set `"version": "2026.3.1"` and add `"homepage": "https://github.com/edgafner/Monet"`, `"repository": "https://github.com/edgafner/Monet"` and `"license": "Apache-2.0"`.
  - **`build.gradle.kts`, plugin:** add `id("org.jetbrains.changelog")` to the plugins block.
  - **`build.gradle.kts`, `intellijPlatform.pluginConfiguration`:** take these from GBrowser's `build.gradle.kts` `pluginConfiguration` and `changelog {}` blocks (read it with the GBrowser command in Global Constraints), using the key `version` wherever GBrowser uses `pluginVersion`:
    - `version`;
    - `description`, from the README markers. Throw a `GradleException` naming both markers when they are missing;
    - `changeNotes`: `getOrNull(version) ?: getUnreleased()`, without header, without empty sections, rendered as HTML.
  - **`build.gradle.kts`, `changelog {}`:** `groups.empty()`, `repositoryUrl` from `pluginRepositoryUrl`, and `headerParserRegex = """(\d+\.\d+\.\d+)""".toRegex()`.
  - **`plugin.xml`:** replace `<vendor>` with the JirAI line, and delete the `<description>` element, which the README now feeds.
  - **Icons:** replace the template's `src/main/resources/META-INF/pluginIcon.svg` with a simple Monet mark, and add `pluginIcon_dark.svg` for dark themes.
    - Both are `width="40" height="40" viewBox="0 0 40 40"`.
    - The mark is two or three overlapping soft brush-stroke shapes (a water-lily feel), not a JetBrains or Anthropic logo, with no text.
  - **`README.md`:** add a user-facing marked section directly under the title, about 8–15 lines of plain Markdown. It must say:
    - what Monet does: Claude Code builds small customizations of the running IDE (tool windows, actions, status bar widgets, settings pages, Compose UI) and loads them live, with no restart;
    - that it needs Claude Code 2.1.328+ with the Monet Claude plugin: `/plugin install monet --marketplace edgafner/Monet`;
    - that it works in IntelliJ-based IDEs 2026.3, desktop only, on macOS and Linux, and not on Windows in this version (main spec §13);
    - that code Claude writes runs inside the IDE, and that the IDE asks you to allow the link first.
  - **`CHANGELOG.md`:** keep `## [Unreleased]` empty. Add `## [2026.3.1] - <today>` with 4–6 bullets in the family's emoji style ("- ✨ …"), covering:
    - live customizations built by Claude Code;
    - the last good build restored when a new one fails;
    - customizations surviving a restart;
    - the signed local link with the Allow question;
    - IntelliJ IDEA and RustRover 2026.3.

- [ ] **Step 4: Run it to see it pass, then the existing checks.**
  - Run: `./gradlew checkPluginDescriptor checkClaudePluginVersion checkZipLayout --no-scan`. Expected: BUILD SUCCESSFUL.
  - Then refresh the snapshot from the repository root: `claude plugin validate claude-plugin 2>&1 | sed "s#$PWD#<repo>#g" > connector/validate-snapshot.txt`.
  - Then run: `claude plugin validate . && claude plugin test claude-plugin`. Expected: "Validation passed", 11 pass.

- [ ] **Step 5: Commit.**
  `git commit -m "build: Monet 2026.3.1 for Marketplace: changelog, description from the README, Dorkag vendor, descriptor check"` (both trailers).

### Task 2: Plugin verifier pinned to the builds Monet supports

**Files:** Modify `build.gradle.kts` (`intellijPlatform { pluginVerification { … } }`).

**Interfaces:** Consumes Task 1's build. Produces the `verifyPlugin` result that `build.yml`'s `verify` job runs.

- [ ] **Step 1: Configure the verifier.**
  - **`ides`:** three explicit `create(...)` calls, with no `recommended()` and no `select {}`. GBrowser's comment explains why: they re-resolve on every run.
    - `IntelliJPlatformType.IntellijIdeaUltimate` at `providers.gradleProperty("platformVersion")`, which is 263.8311.100, the tested RC;
    - `IntellijIdeaUltimate` at `"2026.3"`, which is 263.7307.200, the GA release and the oldest build since-build 263 admits;
    - `IntelliJPlatformType.RustRover` at `"263.7307.349"`. This is the build `MonetStarterSupport.RUST_ROVER_BUILD` uses; add a comment saying the two move together.
  - **`failureLevel`:** `COMPATIBILITY_PROBLEMS` and `OVERRIDE_ONLY_API_USAGES`, as GBrowser.
  - **Internal APIs:** they are not a failure level. The gateway uses them on purpose (main spec §9); add a one-line comment saying so.

- [ ] **Step 2: Run it.**
  Run: `./gradlew verifyPlugin --no-scan`
  Expected: BUILD SUCCESSFUL, with a report per IDE under `build/reports/pluginVerifier/` and none of them saying "Compatibility problems". If a build cannot be resolved, do not swap in another build. Report it as BLOCKED with the error. This is Review Focus 2.

- [ ] **Step 3: Commit.** `git commit -m "build: verify against IU 263.8311.100, IU 2026.3 and RustRover 263.7307.349"`

### Task 3: The workflows (hosted runners, adapted from GBrowser and JirAI)

**Files:**
- Modify: `.github/workflows/build.yml`, `.github/workflows/release.yml`.
- Create, adapting GBrowser's file of the same name: `.github/workflows/run-ui-tests.yml`, `claude.yml`, `claude-code-review.yml`, `cleanup_caches.yml`, `cleanup_merge_caches.yml`, `dependency-submission.yml`.
- Keep: `.github/workflows/code-inspection.yml` (manual) and `.github/dependabot.yml`.
- Create: `.github/scripts/check-release-tag.sh`.

**Interfaces:**
- Consumes `verifyTestCounts -Ptier=a|b`, `buildPlugin`, `verifyPlugin` and `publishPlugin`.
- Produces the secret names Jonathan adds: `PUBLISH_TOKEN` and `CLAUDE_CODE_OAUTH_TOKEN`.

- [ ] **Step 1: `build.yml`.**
  - **Triggers:** push to `main` and `pull_request`, with per-ref concurrency (keep what exists).
  - **Jobs:**
    - `build`: `buildPlugin --no-scan`, then upload `build/distributions/*.zip`.
    - `test`: Node 24, then `verifyTestCounts -Ptier=a --no-scan`. On failure, upload `build/reports/tests` and `backend/build/reports/tests`.
    - `verify`: `verifyPlugin --no-scan`, then upload `build/reports/pluginVerifier` always.
  - **Every job:** setup-gradle with `cache-read-only: ${{ github.ref != 'refs/heads/main' }}`.
  - **Action versions:** match GBrowser's current ones (checkout v7, setup-java v6.x, setup-gradle v6, upload-artifact v7, setup-node, free-disk-space).

- [ ] **Step 2: `run-ui-tests.yml`, tier b on Linux.**
  - **Triggers:** `workflow_dispatch`, and `pull_request` with types `[opened, synchronize, reopened, labeled]`.
  - **Gate job:** run when the event is `workflow_dispatch`, or when the PR's labels contain `ready` and (`action != 'labeled'` or `label.name == 'ready'`). Use JirAI's `gate` job expression in `run-ui-tests-linux.yml` without the `closed`/`unlabeled` cancel handling.
  - **Test job:** `ubuntu-latest`, `timeout-minutes: 120`. Steps: free disk space; Java 25; Gradle; then `xvfb-run -a -s "-screen 0 1920x1080x24" ./gradlew verifyTestCounts -Ptier=b --no-scan`.
  - **Always upload** `build/test-results/uiTest*`, `build/reports/tests` and the IDE Starter logs folder the `uiTest` task writes. Find it in `build.gradle.kts`'s `uiTest` configuration, and never put the path component `ide-tests` on a command line (the comment at build.gradle.kts:189).

- [ ] **Step 3: `check-release-tag.sh <tag> <version>`.** It exits 0 when `tag == version`. Otherwise it exits 1 with `release tag '<tag>' does not match version '<version>' in gradle.properties`. POSIX sh, `set -eu`.
  Test:
  - `sh .github/scripts/check-release-tag.sh 2026.3.1 2026.3.1` → exit 0.
  - `sh .github/scripts/check-release-tag.sh v2026.3.1 2026.3.1` → exit 1, with that message.

- [ ] **Step 4: `release.yml`.** Rewrite it from GBrowser's `release.yml`, keeping its steps and order: Fetch Sources at the release tag, Setup Java, Setup Gradle, Patch Changelog (only when the release body is non-empty), Check Changelog Changes, Publish Plugin, Upload Release Asset, Create Pull Request.
  - **Drop:** GBrowser's `AZD_RELEASE_KEY`.
  - **Add a first step:** run `check-release-tag.sh "${{ github.event.release.tag_name }}" "$(./gradlew properties --property version --quiet --console=plain --no-scan | tail -n 1 | cut -f2- -d ' ')"`.
  - **Every Gradle command** gets `--no-scan`. `publishPlugin` reads `PUBLISH_TOKEN`.
  - **In `build.gradle.kts`:** add `intellijPlatform.publishing { token = providers.environmentVariable("PUBLISH_TOKEN"); channels = … }`, with the channel taken from the version suffix as GBrowser does. `2026.3.1` maps to `default`.

- [ ] **Step 5: Pin Review Focus 1.** Release-tag safety lives in step 4's first step. Check it with `grep -n 'check-release-tag.sh' .github/workflows/release.yml`; it must come before the `publishPlugin` line.

- [ ] **Step 6: The rest.**
  - `claude.yml`, `claude-code-review.yml`, `cleanup_caches.yml`, `cleanup_merge_caches.yml` and `dependency-submission.yml` are adapted from GBrowser.
  - Replace any GBrowser-specific text (repo name, prompt mentions) with Monet's.
  - `dependency-submission.yml` runs Gradle with `--no-scan`.

- [ ] **Step 7: Lint, and pin Review Focus 3.**
  - Run: `actionlint .github/workflows/*.yml`. Expected: no output, exit 0.
  - Run: `grep -n 'secrets\.' .github/workflows/build.yml .github/workflows/run-ui-tests.yml | grep -v GITHUB_TOKEN`. Expected: no output.
  - Run: `grep -rn 'self-hosted' .github/`. Expected: no output.

- [ ] **Step 8: Commit.** `git commit -m "ci: hosted-runner workflows from GBrowser: build, tier a/b, verifier, release with tag check, Claude review, cache cleanup"`

### Task 4: License, public-readiness, and the main spec's release decision

**Files:**
- Create: `LICENSE`.
- Modify:
  - `README.md` (a License section);
  - `claude-plugin/README.md` (Install section);
  - the 7 tracked files that contain local paths (listed by `git grep -l '/Users/'`);
  - `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md` (§4.3, §8.2).

- [ ] **Step 1: `LICENSE`.** Copy it per Global Constraints. In `README.md`, add a closing `## License` section: "Apache License 2.0, see [LICENSE](LICENSE)."

- [ ] **Step 2: `claude-plugin/README.md` Install section.**
  - Drop the sentence "The repository is private for now…".
  - Say the IDE plugin installs from JetBrains Marketplace (Settings, Plugins, Marketplace, "Monet") once the listing is approved. Until then, build it with `./gradlew buildPlugin --no-scan` and install it from disk.
  - Keep the `/plugin install monet --marketplace edgafner/Monet` line.

- [ ] **Step 3: Local paths, and pin Review Focus 5.**
  - In every tracked file, replace the absolute path of this checkout with `<repo>`, a session scratchpad path with `<scratchpad>`, then any remaining home-folder path with `~`.
  - In `docs/testing/by-hand-checklist.md`, the `--plugin-dir` line becomes `claude --plugin-dir <repo>/claude-plugin`.
  - Run: `git grep -n -i '<the local user name>'`. Expected: no output. (`git grep '/Users/'` still finds the generic `/Users/x` and `/Users/u` paths of two tests and this plan; those stay. Executor's ruling, 2026-11-29.)

- [ ] **Step 4: Main spec.**
  - **§8.2:** replace the paragraph "**Where the releases live: local only for now (decided).**" with "**Where the releases live: JetBrains Marketplace (decided 2026-11-29).**" Add one line pointing to `2026-11-29-marketplace-release-and-ci-design.md`.
  - **§8.2, the "For the day the plugin is published" list:** mark it as superseded for the IDE plugin: the IDE installs Marketplace plugins itself.
  - **§4.3, the "Picked" line:** add that B is the path from 2026.3.1 on.

- [ ] **Step 5: Commit.** `git commit -m "docs: Apache-2.0 license, Marketplace as the release source, no local paths"`

### Task 5: Release candidate: gates, the first-upload zip, and the hand-off

**Files:** Create `docs/release/first-marketplace-upload.md`.

- [ ] **Step 1: Gates on the final tree.** Run each and record its result line:
  - `./gradlew verifyTestCounts -Ptier=a --no-scan --rerun-tasks --no-build-cache` → root 115, backend 228, connector 17, BUILD SUCCESSFUL.
  - `./gradlew verifyTestCounts -Ptier=b --no-scan` (macOS, local) → uiTest 12 (1 allowed skip), uiTestRustRover 1.
  - `./gradlew verifyPlugin buildPlugin --no-scan` → BUILD SUCCESSFUL.
  - `claude plugin validate . && claude plugin test claude-plugin` → passed, 11 pass.

- [ ] **Step 2: The zip.** Run `shasum -a 256 build/distributions/Monet-2026.3.1.zip`, and `ls -l` for its size.

- [ ] **Step 3: `docs/release/first-marketplace-upload.md`.** Jonathan's steps, in order:
  1. Add the repository secrets `PUBLISH_TOKEN` (a Marketplace permanent token: Marketplace, My Tokens) and `CLAUDE_CODE_OAUTH_TOKEN`.
  2. Switch `edgafner/Monet` to public.
  3. At plugins.jetbrains.com, choose "Upload plugin", pick `build/distributions/Monet-2026.3.1.zip` (SHA-256 from step 2), set license Apache-2.0, repository `https://github.com/edgafner/Monet` and tags, then submit for review.
  4. After approval, mark 2026.3.1 with a **git tag only**: `git tag 2026.3.1 <release commit> && git push origin 2026.3.1`.
     - Do not create a GitHub release for 2026.3.1. A release starts `release.yml`, and its `publishPlugin` would fail because Marketplace already has that version.
  5. For later releases: bump `version` and `plugin.json` in a PR, merge, then create the GitHub release `<version>` on `main`. `release.yml` checks the tag, publishes, attaches the zip and opens the changelog PR.

- [ ] **Step 4: Commit.** `git commit -m "docs: first Marketplace upload steps"`

- [ ] **Step 5: Ask Jonathan.** Ask one question: "Push `feature/marketplace-release` and open the PR, so `build.yml` runs?" Adding the `ready` label, which runs the Linux UI tests, is a separate yes. Neither happens without his answer.
