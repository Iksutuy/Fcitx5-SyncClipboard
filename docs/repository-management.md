# Repository management — Fcitx5-SyncClipboard

## Layout and remotes

| Remote | URL | Purpose |
| --- | --- | --- |
| `origin` | `https://github.com/Iksutuy/Fcitx5-SyncClipboard.git` | Fork; PRs and releases target its `master` |
| `upstream` | `https://github.com/qh7574/Fcitx5-SyncClipboard.git` | Upstream source; never force-push, only merge forward |

Local `master` tracks `origin/master`. Feature branches are based on `master`
and pushed to `origin`; every change reaches `master` through a pull request.

```powershell
git fetch origin --prune
git fetch upstream --prune
git switch -c fix/<topic> origin/master
# ... commit with Conventional Commits ...
git push -u origin fix/<topic>
gh pr create --base master --head fix/<topic> --fill
```

## Branch and PR rules

- One concern per branch/PR: feature, fix, docs/CI, or upstream sync.
- PR titles use Conventional Commits: `feat:`, `feat(scope):`, `fix:`,
  `fix(scope):`, `perf:`, `docs:`, `chore:`, `ci:`, `refactor:`, `test:`,
  `build:`, `revert:`. `!:` or `BREAKING CHANGE:` marks a breaking change.
- CI (`CI / test`, `CI / pr-title`) must pass before merge.
- Squash merging is allowed for small changes; merge commits are kept when the
  individual commits carry useful release-note history.
- `master` is protected: no direct pushes (except the release workflow, which
  uses the `RELEASE_TOKEN` secret), no force pushes, PR + CI required.

## Versioning and releases

- `VERSION` is the single source of truth for the plugin version (`X.Y.Z`).
- `CHANGELOG.md` follows Keep a Changelog; historical entries are kept.
- `docs/releases/vX.Y.Z.md` is the GitHub Release body for each version.
- `scripts/auto_release.py` computes the next version from conventional commits
  since the last release tag:
  - `feat` → minor; `fix`/`perf` → patch; breaking → major (minor while 0.x);
  - `docs`/`chore`/`ci`/`test`/`refactor`/`build` alone do not release.
- `.github/workflows/auto-release.yml` runs on every push to `master`:
  1. bumps `VERSION`, `CHANGELOG.md`, `docs/releases/vX.Y.Z.md` and
     `app/build.gradle.kts` (`versionName`, `versionCode`);
  2. builds a signed release APK;
  3. commits `chore(release): vX.Y.Z`, tags `vX.Y.Z`, pushes, and publishes a
     GitHub Release with the APK attached.
- `versionCode` mapping: `0.1.z → 100000 + z`; `0.y.z (y >= 1) →
  100000 + (y - 1) * 1000 + z`; `1.y.z → 1000000 + y * 1000 + z`.
- Manual re-release of an existing version: run the **Auto Release** workflow
  with `release_version` set (for example `0.1.4`); it rebuilds, re-tags/force-updates
  the tag and updates the release without re-bumping `VERSION`.

### Required repository secrets

| Secret | Purpose |
| --- | --- |
| `SIGN_KEY_BASE64` | Base64 of the test signing keystore (`syncclipboard-test.jks`) |
| `SIGN_KEY_PWD` | Keystore/key password |
| `SIGN_KEY_ALIAS` | Key alias |
| `RELEASE_TOKEN` | GitHub token with `repo` scope; used for commits/tags/PR creation by workflows so pushes bypass protected-branch restrictions and trigger CI |

If `SIGN_KEY_BASE64` is absent the release build fails rather than publishing an
unsigned APK. The signing key used for test builds is a test key, not a
production release key.

## CI

`.github/workflows/ci.yml` runs on PRs and pushes to `master`:

- `pr-title`: validates the PR title is a Conventional Commit;
- `test`: runs `python3 scripts/test_auto_release.py`,
  `./gradlew testDebugUnitTest assembleDebug lintDebug`, and uploads the debug APK.

## Upstream sync

`.github/workflows/upstream-sync.yml` checks weekly (Monday 03:00 UTC) and on
manual dispatch. It fetches `upstream/master`, and when the fork is behind it
creates/updates `chore/sync-upstream-YYYYMMDD` and opens a PR
`chore: sync upstream master`. If the merge conflicts, resolve locally:

```powershell
git fetch upstream
git switch -c chore/sync-upstream-$(Get-Date -Format yyyyMMdd) origin/master
git merge upstream/master
# resolve conflicts; keep fork-specific files and upstream changes
git push -u origin HEAD
gh pr create --base master --fill
```

Do not rewrite upstream history; always merge upstream forward. Fork-only files
(`VERSION`, `CHANGELOG.md`, release workflows, docs) should stay merge-friendly
and avoid editing upstream source unless required.

## GitHub access

The current session uses the `gh` CLI (authenticated as `Iksutuy`). The DSH
`@deepseek-ai/dsh-mcp-client` package is installed but no GitHub MCP server is
configured in the profile; to switch to MCP later, add an `mcp-github` entry to
`.dsh/profiles/desktop/cordis.patch.yml` with a token and restart DSH.

## Local verification before pushing

```powershell
python scripts/test_auto_release.py
.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon --console=plain
python scripts/auto_release.py --dry-run
```
