## Summary

<!-- What changed and why. Link the related issue/report if any. -->

## Type of change

- [ ] `feat` — new capability (minor bump)
- [ ] `fix` / `perf` — bug fix (patch bump)
- [ ] `BREAKING CHANGE` — incompatible change (major, or minor while 0.x)
- [ ] `docs` / `chore` / `ci` — no release by itself

## Verification

- [ ] Unit tests (`testDebugUnitTest`) pass locally or in CI
- [ ] `lintDebug` passes
- [ ] `assembleDebug` passes
- [ ] Manual/device verification notes (if applicable)

## Release

- [ ] PR title uses Conventional Commits (`fix:`, `feat(scope):`, etc.)
- [ ] `VERSION` / `CHANGELOG.md` were reviewed; auto-release will update them and `docs/releases/` on merge when a bump-worthy commit is present
- [ ] Signing/release secrets are configured (for release PRs)
