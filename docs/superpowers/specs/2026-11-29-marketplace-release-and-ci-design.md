# Monet on JetBrains Marketplace: release readiness, CI and the first upload

**Status:** approved by Jonathan on 2026-11-29 (the approach, and the design with JirAI's workflows). It is written up
here after his approval. The items marked "my call" were not in what he approved. Check them.

**Main spec:** `2026-11-27-live-ide-customizations-design.md`. This document changes one decision in it (see
"What changes in the main spec").

*(2026-12-02)* Superseded for distribution by `2026-11-30-dorka-plugin-repository-design.md`: the IDE plugin is no longer
published on JetBrains Marketplace. It is installed and updated from dorka's custom plugin repository, and `release.yml`
builds the zip, attaches it to the GitHub release and opens a PR on `edgafner/dorka`. What this document says about
Marketplace, `publishPlugin` and `PUBLISH_TOKEN` is history.

## Intent

Jonathan wants the end user to install only the Monet Claude Code plugin. One "Install and connect" step then brings
in the IDE plugin. For that, the IDE plugin must be on JetBrains Marketplace: a running 2026.3 IDE installs a
Marketplace plugin from an install link, shows its own dialog, and loads Monet with no restart (main spec §4.3 B,
§8.2 step 3). This document covers the groundwork:
- make the plugin fit for Marketplace;
- set up the same workflows as the family's other plugins;
- produce the zip for the first upload, which Jonathan does by hand.

"Install and connect" itself is the next project, with its own design. It can be tested only once the Marketplace
listing is live.

## Goals

- **First upload.** A Marketplace-ready zip of version `2026.3.1`, built from `main`, for Jonathan's manual first
  upload at plugins.jetbrains.com.
- **Automatic releases.** Every later release is published by the release workflow when a GitHub release is
  created, as in the family's other plugins.
- **CI on every PR and on `main`:** build, the tier a gate, and the plugin verifier. The tier b UI tests run on
  request.
- **Public repository.** The repo `edgafner/Monet` becomes public (decided). This is also what lets end users add
  the Claude marketplace.

## Non-goals

- "Install and connect" from Claude Code. That is the next project.
- The Claude plugin's own marketplace listing beyond the repo-root `marketplace.json`, which already exists.
- Obfuscation. Monet is public, so there is nothing to hide (decided). The gateway also reads the IDE's private
  fields by name, which renamed classes would break.
- A private repo for some of the code. The tracked-file scan on 2026-11-29 found no secrets and nothing private.
  Jonathan saw no such parts either.

## Constraints (checked 2026-11-29)

- **First upload by hand.** `publishPlugin` can only add versions to a plugin that already exists on Marketplace.
  Jonathan uploads the first version through the website. JetBrains reviews new plugins before they are listed,
  usually within a few working days.
- **Plugin id.** The id is `com.gafner.monet`, in `plugin.xml`. Marketplace and the install link use it. The upload
  adds only a numeric page id.
- **Name.** "Monet" is free on Marketplace: a search showed no plugin with that name. It meets the rule against
  "IntelliJ" in names.
- **Vendor.** The family's vendor block is `Dorkag`, with the moderation-contact email and `https://dorkag.com`.
  JirAI, GBrowser and AZD use it. The email is then public in `plugin.xml`, as it already is for GBrowser.
- **Target build.** ~~263.8311.100 is the 2026.3.1 RC, with `since-build` 263 and `until-build` 263.*. Marketplace
  accepts it. The UI tests stay on `useRC()` until GA.~~ *(2026-11-30, Jonathan: the same target as JirAI and AZD.)*
  `platformVersion=2026.3`, the 2026.3 release (263.7307.200); the UI tests launch it with `useRelease(platformVersion)`,
  which never expires. `since-build` 263, `until-build` 263.*. The verifier also checks the 2026.3.1 RC (263.8311.100).
  One measured difference: 2026.3's Compose has no static `PostDelayedCancellationException`, so the warm-up's
  "pins none of the caller's classes" check has nothing to measure there (EngineEndToEndTest says so and returns).
- **Zip size.** The zip is about 62 MB, of which 58 MB is the bundled Kotlin compiler. That is within Marketplace's
  limits.
- **Runner safety.** On a public repo, a pull request from a fork can run its code on any runner the workflow names.
- **Dependabot.** Since the first push, Dependabot has opened 8 PRs (#1–#8). They run on hosted runners.

## Approaches

### Where the IDE plugin comes from (decided by Jonathan: Marketplace)

1. **JetBrains Marketplace (picked).**
   - For: no restart; the IDE shows its own consent dialog; updates come through the IDE's normal check; no
     download code in the connector.
   - Against: a public listing, and JetBrains reviews each version.
2. **GitHub Releases.** The connector downloads the zip, checks a checksum pinned in the Claude plugin, and places
   the files.
   - Against: one restart, and we own the download and unpack code.
3. **Ship the zip inside the Claude plugin.**
   - Against: about 60 MB in git for every version, and still one restart.

### Runners (my call, because the repo is public)

1. **GitHub-hosted runners for everything (picked).** They are free on a public repo, and no fork PR can reach a
   machine of Jonathan's. Tier b runs on `ubuntu-latest` under Xvfb, only when a PR carries the `ready` label or the
   run is started by hand.
2. **Self-hosted runners as in JirAI.** JirAI runs on `mac-m2` and on Linux and macOS machines.
   - Against: on a personal account each runner belongs to one repo, so they would need registering again. A
     labeled fork PR would also run on Jonathan's machine.
   - GBrowser runs one self-hosted macOS UI job on a public repo. Monet can add the same later, triggered only by
     the owner, if the Linux UI tests miss a macOS-only case.

**Changed 2026-11-30 (Jonathan's call):** tier b moved to the family's self-hosted Linux runner `[ self-hosted, Linux, X64 ]`
(an organization runner, so nothing is registered again). Guards, as in GBrowser: the job runs only for a PR from a branch
of this repository with `ready`, or a manual run; the repo setting "Require approval for all external contributors" stays
on; the org runner group must allow Monet (and public repositories once Monet is public). Build, verifier, release and the
Claude workflows stay on GitHub-hosted runners, because they run for every PR, forks included.

## The design

- **Version and changelog.**
  - `pluginVersion=2026.3.1` in `gradle.properties`, in the family's `YYYY.<IDE minor>.<n>` form, replacing
    `1.0.0-SNAPSHOT`.
  - `claude-plugin/.claude-plugin/plugin.json` carries the same version; the build already fails when they differ.
  - `CHANGELOG.md` gets `## [Unreleased]` plus `## [2026.3.1]`, with emoji bullets in the family's style, managed by
    `org.jetbrains.changelog`.
- **`plugin.xml` for the listing.**
  - The family's vendor block.
  - `<description>` from the README's Marketplace section, the way the template feeds it.
  - Change notes from the changelog.
  - `pluginIcon.svg` and `pluginIcon_dark.svg`.
  - The Marketplace error reporter stays removed. Main spec §11 removed it, and adding it back is a separate
    decision.
- **License.** Apache-2.0, as GBrowser (my call). A `LICENSE` file at the root, and the license named in the
  README.
- **Workflows**, based on GBrowser, the family's public Marketplace plugin, with JirAI's newer details where they
  apply. All run on hosted runners:
  - `build.yml`: build and upload the zip, the tier a gate, and the plugin verifier. On PRs and on pushes to `main`.
  - `run-ui-tests.yml`: tier b (`uiTest`, then `uiTestRustRover`) on `ubuntu-latest` under Xvfb. It runs only with
    the `ready` label, or when started by hand.
  - `release.yml`: on a GitHub release, it patches the changelog, runs `publishPlugin` with `PUBLISH_TOKEN`,
    attaches the zip to the release, and opens the changelog PR.
  - `claude.yml` and `claude-code-review.yml`, with `CLAUDE_CODE_OAUTH_TOKEN`.
  - `cleanup_caches.yml`, `cleanup_merge_caches.yml` and `dependency-submission.yml`.
  - `dependabot.yml` stays.
  - `code-inspection.yml` (Qodana) stays manual unless a `QODANA_TOKEN` is added. GBrowser runs Qodana in its build
    with that token.
- **Making the repo public.** Before the switch, local machine paths in tracked docs become `~`; 7 files have
  them. Jonathan then switches the visibility himself.
- **The first-upload zip.** It is built by `./gradlew buildPlugin --no-scan` from the release commit, on a clean
  tree, after the verifier passes. The tier a and tier b gates must pass on the same commit.
- **Dependabot PRs.** The open ones are combined into one PR after this work lands, with `/combine-dependabot`.

## What Jonathan does (only he can)

1. **Secrets.** Add the repository secrets `PUBLISH_TOKEN` (a Marketplace permanent token) and
   `CLAUDE_CODE_OAUTH_TOKEN`. `CODECOV_TOKEN` and `QODANA_TOKEN` are optional.
2. **Visibility.** Switch `edgafner/Monet` to public after the path cleanup.
3. **First upload.** At plugins.jetbrains.com, upload the 2026.3.1 zip and fill in the listing: license
   Apache-2.0, the repository link, and tags. Then wait for JetBrains' review.
4. **The release tag.** Create the GitHub release `2026.3.1` by hand, or let the release workflow handle the next
   release only. This document leaves that open; the plan decides.

## What changes in the main spec

- §8.2 "Where the releases live: local only for now (decided)" is replaced by "JetBrains Marketplace, decided
  2026-11-29". Its "for the day the plugin is published" rules about checksums and GitHub downloads no longer apply
  to the IDE plugin, because the IDE installs Marketplace plugins itself.
- §11 "Remove the Marketplace error reporter (the plugin is not published)" stays as built. A later decision can
  add it back.

## Left to the builder

- **Workflow details:** the exact contents, adapted from GBrowser's and JirAI's `origin/main`, including the
  disk-space step, Gradle cache and Node 24 setup, and Xvfb for the UI tests.
- **The jetbrainsd step.** Whether the macOS-only quarantine step in the UI-test setup is skipped cleanly on Linux.
- **Listing text and icon:** the description text and the icon artwork. The icon is a simple mark, no trademarked
  logos.
