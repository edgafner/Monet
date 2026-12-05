# Monet 2026.3.1: the first JetBrains Marketplace upload

*(2026-12-02)* Superseded for distribution by `docs/superpowers/specs/2026-11-30-dorka-plugin-repository-design.md`. The
Marketplace listing is deleted and the IDE plugin is released through dorka's custom plugin repository. This page stays as
history; for releases, follow step 5 below.

The first version of a plugin is uploaded by hand: `publishPlugin` (and so `release.yml`) can only add versions to a
plugin that already exists on Marketplace. Every step below is Jonathan's; nothing here runs on its own.

## The zip

- **File:** `build/distributions/Monet-2026.3.1.zip`, built with `./gradlew buildPlugin --no-scan` on 2026-11-29 from the
  tree of `feature/marketplace-release` at `c03dbda` (the "Impression, Sunrise" logo). Later commits on that branch change
  docs only, not the zip.
- **SHA-256:** `28bc28217f4313fe97c0025933fa4f3ca22687a8b3f55a902174f272b8db30ea`
- **Size:** 62,354,959 bytes (about 59 MB, of which most is the bundled Kotlin compiler in `Monet/compiler/`).
- **Gates on that tree:**
  - `verifyTestCounts -Ptier=a --rerun-tasks --no-build-cache`: root 115, backend 228, connector 17;
  - `verifyTestCounts -Ptier=b` (macOS): uiTest 12 (1 allowed skip), uiTestRustRover 1;
  - `verifyPlugin`: Compatible on IU-263.8311.100, IU-263.7307.200 and RR-263.7307.349;
  - `claude plugin validate .` passed; `claude plugin test claude-plugin`: 11 pass.
- `build/distributions/` may also hold an older `Monet-1.0.0-SNAPSHOT.zip`; upload only `Monet-2026.3.1.zip`.
- A rebuild gives a zip with the same contents but another checksum (file times). Check with
  `shasum -a 256 build/distributions/Monet-2026.3.1.zip` before uploading, and rebuild from `main` after the merge if you
  prefer uploading a zip built from `main`.

## Steps, in order

1. **Secrets.** In `edgafner/Monet`, Settings, Secrets and variables, Actions, add:
   - `PUBLISH_TOKEN`: a Marketplace permanent token (plugins.jetbrains.com, your profile, My Tokens);
   - `CLAUDE_CODE_OAUTH_TOKEN`: for `claude.yml` and `claude-code-review.yml`.
2. **Visibility.** Switch `edgafner/Monet` to public (Settings, General, Danger Zone).
   - The tracked files no longer hold local paths or the local user name, but **earlier commits still do** (for example
     the first commit and the part 1 docs). Making the repo public publishes that history. Decide first: accept it, or
     rewrite the history before the switch.
   - Keep "Require approval for all external contributors" on for Actions, as in GBrowser.
3. **First upload.** At plugins.jetbrains.com, choose "Upload plugin" and pick the zip above. Set:
   - license: Apache-2.0;
   - source code / repository: `https://github.com/edgafner/Monet`;
   - tags, for example AI, Tools Integration, Code tools.
   Then submit for review. JetBrains reviews a new plugin before it is listed, usually within a few working days.
4. **After approval: a git tag only.** Tag the commit on `main` whose tree the zip was built from (after the merge):
   `git tag 2026.3.1 <that commit> && git push origin 2026.3.1`.
   - Do **not** create a GitHub release for 2026.3.1. A release starts `release.yml`, and its `publishPlugin` would fail,
     because Marketplace already has that version.
5. **Later releases.** Bump `version` in `gradle.properties` and `version` in `claude-plugin/.claude-plugin/plugin.json`,
   and add the version's `CHANGELOG.md` section, in a PR. Merge it, then create the GitHub release `<version>` on `main`.
   `release.yml` checks that the tag equals `version`, publishes, attaches the zip and opens the changelog PR.

   *(2026-12-02)* Later releases no longer go to Marketplace. The flow is now: GitHub release → `release.yml` builds the
   plugin, checks that the tag equals `version`, attaches the zip and opens the changelog PR, and opens a PR on
   `edgafner/dorka` that adds the version to `src/main/resources/plugins/monet.json` → merge that PR and publish dorka's
   release draft. There is no `publishPlugin` and no `PUBLISH_TOKEN` any more.
   - **The release draft** *(2026-12-02)*: after each green `build.yml` run on `main`, a draft GitHub release waits for the
     version in `gradle.properties`, with the `[Unreleased]` section as its notes and the tested commit as its target. So a
     release is: merge the version-bump PR (changes under `[Unreleased]`, not a version section), wait for the build, open
     the draft under Releases and publish it as a full release. A version that is already released gets no draft. Each
     green build replaces every draft release, hand-made ones included, so change the notes in `CHANGELOG.md`, not in
     the draft.
   - **Pre-releases** open no dorka PR: the zip stays on the GitHub release for manual testing. Promoting the
     pre-release to a release opens it.
   - **Secret:** the dorka PR needs the `DORKA_PR_TOKEN` secret in `edgafner/Monet`: a fine-grained token for
     `edgafner/dorka` only, with contents and pull requests: write. Without it the step is skipped with a warning.
   - **Dropping an IDE line by hand:** open a dorka PR that deletes that entry from `src/main/resources/plugins/monet.json`,
     merge it and publish dorka's release draft.
   - **If a release run fails:** fix the cause (for example add `DORKA_PR_TOKEN`), then use "Re-run all jobs" on the release
     run. Each step skips what already exists: the zip is replaced, an existing changelog PR or branch is left alone, and
     an open dorka PR is left alone. The same holds when a pre-release is promoted to a release.
