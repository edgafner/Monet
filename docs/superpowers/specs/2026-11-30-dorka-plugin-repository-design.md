# Monet from dorka: a custom plugin repository instead of JetBrains Marketplace

- **Date:** 2026-11-30.
- **Status:** draft for Jonathan's approval. Items marked *(my call)* were not decided in the conversation; check them.
  A reviewer read the first draft as a builder would; its questions are answered in place (see "Questions from the
  builder check").
- **Repos:**
  - `edgafner/Monet` (public): this document, the release flow, the update source.
  - `edgafner/dorka` (private, the Ktor app behind https://dorkag.com): the repository routes and the version list.
- **Evidence:** the spike of 2026-11-30, run in a Starter-launched IU 263.7307.200. Its findings are summarized under
  "Constraints" below. The throwaway code is in worktree `.worktrees/spike-custom-repo`.

## Why

- **Marketplace is closed to Monet for now.** Monet still uses about 127 IntelliJ internal API usages that have no
  public alternative: the installer, `DynamicPlugins`, the descriptor model, the startup script and the update source
  (`2026-11-30-internal-api-reduction-design.md`). Marketplace's approval guidelines (v1.3, §2.1.d) list "does not
  violate JetBrains' internal API usage". Jonathan deleted the Marketplace listing on 2026-11-30.
- **IntelliJ has a supported alternative:** a custom plugin repository. A user adds a repository URL in Settings, and
  the IDE then lists, installs and updates the plugins in that repository's `updatePlugins.xml` like any other.
- **Why dorka:** it already serves dorkag.com, the family's documentation site, so Monet gets a stable URL of the
  family's own without a new service.

## Goals

1. **dorka serves Monet's repository** at `https://dorkag.com/plugins/monet/updatePlugins.xml` *(my call: the
   path)*. Each IDE gets the newest Monet build for its own branch, chosen from the `build` the IDE sends.
2. **Two or three Monet lines at a time (decided).** The supported lines are the previous IDE release, the current one,
   and the EAP when there is one. A Monet release changes only its own line; the others keep their versions
   (decided). Example: a 2026.3 patch moves the 263 line from 2026.3.2 to 2026.3.3, while the 262 and 271 lines
   stay as they were.
3. **Each Monet release reaches dorka by a PR (decided).** This mirrors how the docs reach dorka.
   - Monet's release workflow opens a PR on dorka that changes exactly that release's line.
   - The release goes live when Jonathan merges the PR and publishes dorka's release.
4. **Updates reach users.** An installed Monet is offered every newer build of its line that dorka serves.
5. **The user does one manual step (decided):** they add the repository URL once in Settings → Plugins → ⚙ → Manage
   Plugin Repositories. After that, installing and updating Monet is the IDE's normal flow.
6. **Releases no longer target Marketplace.** The Marketplace publishing step is removed from `release.yml`. The plugin's
   zip stays on Monet's own GitHub release.

## Non-goals

- **A small Marketplace-valid plugin whose only job is to add the repository** (Jonathan: "a later phase"). Its own
  design comes later.
- **"Install and connect" from Claude Code** (the next project). This document only records what the spike learned for
  it; see "Constraints".
- **Signing the plugin.** The IDE does not check signatures for custom repositories by default.
- **Reserving the plugin id `com.gafner.monet` with JetBrains.** That needs an email, which Jonathan said to hold. It is
  listed under "Risks".
- **Hosting the zip anywhere but GitHub.**

## Anti-goals

- **A Monet release that waits on a code change in dorka.** dorka's code stays generic, and only its data file changes
  per release.
- **A repository that offers an IDE a build for another IDE branch**, or offers nothing when a matching line exists.
- **Logging users' IP addresses.** dorka already keeps `/api` out of its access logs for this reason. The repository
  routes follow the same rule *(my call)*.

## Constraints (spike, IU 263.7307.200)

1. **The IDE fetches the repository URL often.**
   - Each fetch is `GET <url>?os=<os>&build=<product>-<build>&arch=<arch>`, e.g. `build=IU-263.7307.200`, and RustRover
     sends `RR-…`.
   - The IDE fetches without caching and without conditional headers: 25 times in one session, about 5 in the first
     10 s after startup.
   - Plain http is accepted, but dorka serves https anyway.
2. **The download follows a 302**, and a `.zip` or `.jar` works. GitHub's own 302 to `objects.githubusercontent.com` is
   **not yet tested**.
3. **Live install works.** `installAndEnable`, which is what both the built-in server's `/api/installPlugin` and the
   `jetbrains://` link call, installs from the custom repository and loads the plugin with no restart.
   - **That install leaves the plugin's update source empty.**
4. **Updates depend on the update source.**
   - The update-source feature is **on by default** in 263 (`platform.enable.plugin.update.source.feature=true`), and
     updates are filtered by source.
   - An update is offered only when the plugin's update source is a custom repository whose "host" equals the
     configured repository URL **exactly**, with the query string and trailing `/` removed.
   - Monet's current own source, the made-up host `updates.monet.invalid` (main spec §6.5), therefore blocks every
     update. An empty source blocks them too.
   - The IDE assigns sources only once per config (`PluginUpdateSourceInitializer`).
5. **One consent, the first time.** The IDE shows its one-time "Third-Party Plugins Notice" ("aren't coming from
   JetBrains … Only proceed if you trust the plugins") on the first install from a non-JetBrains source.
   - Cancel aborts the install.
   - The consent is one app-wide flag and is not asked again for updates.
6. **For "Install and connect" (the next project).**
   - `/api/installPlugin` called with `Origin: http://localhost` (a local process) skips the "trust this host?" prompt
     and shows the IDE's "Choose Plugins to Install or Enable" dialog. A web page on dorkag.com would get the trust
     prompt first.
   - The plugin is found only if the repository is already configured.
7. **dorka's rules (its CLAUDE.md).**
   - Application-level plugins are installed only in `common()`; other modules only add routes.
   - The docs are baked into the image at build time.
   - A dorka GitHub release builds the image and deploys it.
   - Versions are dated (`dorkaVersion=YYYY.MM.DD`).

## Approaches

1. **dorka reads Monet's GitHub releases at run time** and caches them for a few minutes.
   - For: live with no dorka release.
   - Against: dorka's run time depends on GitHub's API. Since the PR model was chosen it is no longer needed.
2. **dorka only redirects** to `releases/latest/download/updatePlugins.xml`.
   - For: about 10 lines of code.
   - Against: "latest" serves one build to every IDE, which breaks with two or three lines.
3. **Monet's release opens a PR on dorka that changes one line of a data file**, baked in like the docs.
   - **Picked by Jonathan.** Every version change is reviewed and kept in git.
   - Cost: two clicks per Monet release, the merge and dorka's release.

## The design

### dorka: the data

`src/main/resources/plugins/monet.json` *(my call: the file name and JSON format)*. Each IDE line has one entry, keyed by
its IDE branch, with at most 3 entries:

```json
{
  "pluginId": "com.gafner.monet",
  "name": "Monet",
  "description": "<the same text as plugin.xml's description>",
  "lines": [
    { "branch": "263", "version": "2026.3.2", "sinceBuild": "263", "untilBuild": "263.*",
      "zipUrl": "https://github.com/edgafner/Monet/releases/download/2026.3.2/Monet-2026.3.2.zip" }
  ]
}
```

- A test in dorka refuses a file with these problems:
  - more than 3 lines;
  - a duplicate branch;
  - overlapping build ranges;
  - a `zipUrl` that is not https on `github.com/edgafner/Monet/releases/download/`.

### dorka: the routes

dorka gets a new module, `plugins`, that adds routes only, following dorka's module rule.

**`GET /plugins/monet/updatePlugins.xml?build=…`**

- **Which line it serves.**
  - It strips the product prefix (`IU-`, `RR-`, …) from `build` and compares the rest with each line's range: since is
    inclusive, and `263.*` means any build of branch 263.
  - It returns `<plugins>` with the one matching line.
  - With no `build`, or one it cannot parse, it returns every line, as a browser would want *(my call)*. With no
    matching line it returns an empty `<plugins/>`.
- **The `<plugin>` element.** It has the attributes `id`, `version` and `url`, the last pointing at
  `https://dorkag.com/plugins/monet/download/<version>`. Inside are `<idea-version since-build until-build>`, `<name>`
  and `<description>`.
- **Serving.** The XML is built in memory at startup (the data file is in the image) and served with
  `Content-Type: application/xml` and a short `Cache-Control` (`max-age=300`) *(my call)*. The route is cheap, because
  the IDE fetches it often.

**`GET /plugins/monet/download/{version}`**

- It answers 302 to that version's `zipUrl`, and 404 for a version dorka doesn't list.
- Owning the URL means the zip can move later with no change to what users configured *(my call)*.
- It counts each download per version in App Insights, without IP *(my call)*. dorka already has an App Insights
  client for AZD.

**Logging.** Neither route appears in the access log, as with `/api` *(my call)*.

### Monet: releasing

`release.yml`, on a GitHub release of Monet:

1. **Kept:** the tag check, the changelog patch, the build, and the zip upload to the GitHub release (`gh release
   upload`), plus the changelog PR.
2. **Removed:** `publishPlugin` and the `PUBLISH_TOKEN` secret. With no Marketplace listing they have nothing to
   publish to. The publishing `channels` in `build.gradle.kts` go too.
3. **New: the PR on dorka.**
   - **The line.** It reads `version`, `pluginSinceBuild` and `pluginUntilBuild` from `gradle.properties`. The line's
     branch is `pluginSinceBuild`, e.g. `263`.
   - **The edit.** It checks out `edgafner/dorka` with the secret `DORKA_PR_TOKEN`, a fine-grained token limited to that
     repository with write access to contents and pull requests. It then edits `monet.json`:
     - it replaces the entry of that branch, or adds it;
     - if that makes 4 entries, it drops the one with the lowest branch, so that drop is visible in the PR.
   - **dorka's version (decided by Jonathan, option A).** The same PR bumps dorka, so dorka's release draft gets a new
     version and notes:
     - `dorkaVersion` in `gradle.properties` and `src/main/resources/application.conf` becomes today's date
       (`YYYY.MM.DD`, UTC);
     - if dorka already has a published release with that version, it takes the next day that has none *(my call)*. A
       suffix such as `2026.11.30.1` is not possible: dorka's changelog plugin reads headers with
       `(\d+\.\d+\.\d+)`, so it would collide with `2026.11.30`;
     - if `main`'s `dorkaVersion` is already newer than the last published release (a docs bump waits unreleased), it is
       kept as is *(my call)*;
     - one line under `## [[Unreleased]]` → `### Changed`: `- Monet <version> for IDE <branch>`.
     - Two dorka PRs open at once both touch the version line; the second needs a rebase. Accepted.
   - **The PR.** It opens branch `monet-<version>` with the title "Monet `<version>` for IDE `<branch>`".
   - **Idempotent** *(my call)*. When dorka's `main` already lists that version for that branch, or a PR from branch
     `monet-<version>` is open, it opens nothing. So a pre-release later promoted to a full release, or a re-run, does
     not open a second PR.
   - ~~**Pre-releases open PRs too** *(my call)*. The EAP line is released as GitHub pre-releases, and the PR is the only
     way an EAP build reaches users.~~ *(2026-12-02, Jonathan: pre-releases open no dorka PR. A beta for the same IDE
     line would replace the stable entry. A pre-release stays on GitHub for manual testing; promoting it fires
     `released`, which opens the PR.)*
   - **Without the secret** the step is skipped with a warning, the same rule `edgafner.github.io` uses for
     `DORKA_UPLOAD_TOKEN`.
   - **Where the logic lives.** The edit is a script under `.github/scripts/` so it can be tested on its own *(my
     call)*. A test in Monet's `build.yml` runs it against sample files: replace, add, drop the oldest, and an
     unchanged file when the version is already there.
4. **Release branches** *(my call)*. A patch for an older line is released from a branch named like AZD's,
   `release/<YYYY.M>-fixes` (e.g. `release/2026.3-fixes` while `main` targets 271). `release.yml` uses the branch the
   tag was cut from (`target_commitish`) as the base of its changelog PR, instead of the fixed `main`. Without this, a
   patch for a line that is not `main`'s cannot be released.
5. **Going live:** Jonathan merges the dorka PR and publishes dorka's release draft. Two clicks.

Removing a line by hand stays possible: a dorka PR that deletes the entry. The platform-bump checklist gets that
step.

### Monet: its own update source

Today, at each IDE start, Monet gives itself the made-up source `updates.monet.invalid` (`StartupReconciler.kt:95`,
`Platform263Gateway.assignUpdateSource`). That blocks its updates (constraint 4).

The new rule:

- **For Monet's own plugin:** when the update-source feature is on, Monet sets its own source to the **configured
  repository URL** that serves it.
  - That is the user's configured custom repository URL (stored hosts and the `idea.plugin.hosts` property) whose path,
    without its query string, ends in `/plugins/monet/updatePlugins.xml`, taken exactly as configured.
  - If none matches, it uses the canonical `https://dorkag.com/plugins/monet/updatePlugins.xml`.
  - If the source is already that value, it changes nothing.
- **Customizations keep the made-up host.** They are built locally and must never be offered an update.
- **This also covers installs through the install endpoint and `jetbrains://`,** which leave the source empty: Monet
  fixes its own source at its next start, or when Monet loads.
- **Internal API.** It uses the same `PluginUpdateSourceService` calls Monet already makes. The configured hosts come
  from `RepositoryHelper.getCustomPluginRepositoryHosts()`, which is public in 263 (a public final class, no
  `@ApiStatus.Internal`; checked at `idea/263.7307.200`). It merges the stored hosts, the `idea.plugin.hosts` property,
  the update-settings providers and the built-in custom repository. So `internalApiBaseline` stays at 127.

### The user's one step, and the docs

- **README and `claude-plugin/README.md`:** "Install the IDE plugin" becomes:
  1. Settings → Plugins → ⚙ → Manage Plugin Repositories → add `https://dorkag.com/plugins/monet/updatePlugins.xml`;
  2. search "Monet" on the Marketplace tab (custom repository plugins are listed there) and install it;
  3. accept the IDE's third-party notice.
- **A dorkag.com docs page** (in `edgafner.github.io`) shows the same step with a screenshot *(my call; it goes through
  the docs' own flow)*.
- **Dated notes, with no past text rewritten, are added to:**
  - main spec §6.5, the update source;
  - main spec §8, where the IDE plugin comes from;
  - `2026-11-29-marketplace-release-and-ci-design.md`;
  - `docs/release/first-marketplace-upload.md`.
- **CHANGELOG `[Unreleased]`:** one line for the new install source.

### The first version

*(my call)* dorka's `monet.json` starts with no lines, so the repository serves an empty `<plugins/>` until the first
release. That first release is **2026.3.2**, and it already contains the new own-source rule, so the first build users
install from dorka can be updated.

2026.3.1 was only uploaded to Marketplace while the listing was hidden and in review, and the listing is deleted, so
only Jonathan's own IDE can have it. It keeps the made-up source and needs one reinstall from dorka. That goes in no
README.

## Verification

- **dorka:**
  - route tests:
    - the line chosen for `IU-263.7307.200`, `RR-263.7307.349` and an EAP build;
    - no `build`, and a bad `build`;
    - no match;
    - the 302 and the 404;
    - `Content-Type`;
    - the access log excludes the routes;
  - a test of the data file rules.
- **Monet:**
  - the dorka-edit script's tests (above);
  - a light test of the own-source rule: configured URL used as is; query string ignored; canonical fallback;
    customizations untouched; nothing changes when the feature is off;
  - tier a, tier b and `checkInternalApiBaseline` stay green.
- **End to end, once, by hand (the acceptance), in a real IU 2026.3:**
  1. release Monet 2026.3.2, whose GitHub 302 is real (closes constraint 2);
  2. merge the dorka PR and release dorka;
  3. add the URL, install Monet, accept the notice;
  4. release Monet 2026.3.3, merge and release dorka, and see the update offered in the IDE's own notification.

  Real versions, so nothing has to be cleaned up afterwards.

  The spike could not prove the notification (Starter cannot reach JetBrains' update service).

## Risks

- **The plugin id is not reserved.** Anyone may publish `com.gafner.monet` on Marketplace. An IDE with both sources
  could then be offered that copy, although the update-source filter (constraint 4) limits Monet to dorka once its
  source is set. Reserving the id is a JetBrains email, on hold.
- **dorka down means no listing and no updates** for that time. Installed Monets keep working.
- **A user who mistypes the URL** gets no Monet. Monet's own source rule finds the URL as the user configured it, so
  updates still match once installed.

## Left to the builder

- The dorka module's file layout and test names. The JSON parser: kotlinx.serialization, which dorka already uses.
- How the dorka-edit script is written (jq or a small Kotlin script) and run in CI.
- The exact `description` text: the same as `plugin.xml`'s.

## Questions from the builder check

| Question | Answer |
|---|---|
| Does the Monet PR also bump dorka's version and changelog? | Yes (Jonathan, option A). See "Monet: releasing", step 3. |
| Do GitHub pre-releases open dorka PRs? | ~~Yes~~ No *(2026-12-02, Jonathan)*: only releases do, including a promoted pre-release. The script is idempotent. |
| How is a patch for a line that is not `main`'s released? | From `release/<YYYY.M>-fixes`; the changelog PR goes to that branch *(my call)*. |
| What does dorka serve before the first release? | Nothing; the first entry is 2026.3.2 *(my call)*. |
| Is reading the configured hosts internal API? | No: `RepositoryHelper.getCustomPluginRepositoryHosts()` is public. |
