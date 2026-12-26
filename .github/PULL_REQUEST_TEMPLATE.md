## What and why

<!-- What does this change, and why is it needed? Link the issue: Fixes #123 -->

## How it was tested

<!-- Tests added or changed, and the commands you ran. Name any integration or E2E tests (*IT) you ran locally;
CI does not run them. -->

## Checklist

See [CONTRIBUTING.md](https://github.com/slavus/spaas/blob/main/CONTRIBUTING.md) and the
[Development guide](https://github.com/slavus/spaas/blob/main/docs/guide/development.md).

- [ ] Tests first: a failing test was written before the fix or feature
- [ ] Checks for the parts I changed pass: controller unit tests, vitest and svelte-check, site build, tests and `lint:copy`
- [ ] GUI text is in all 12 i18n catalogues; new error codes are in `error-codes.txt`
- [ ] New or changed REST endpoints have `@Requires` (or `@AnyUser` / `@Public`) and the regenerated `EndpointPolicies.java`
- [ ] No secrets in git, logs, API responses or command-line arguments
- [ ] A changelog entry in `changelog/unreleased/` (or the label `no-changelog`), and the guides in `docs/guide/` updated for user-visible changes
- [ ] Commit messages in English, `type(scope): summary`
