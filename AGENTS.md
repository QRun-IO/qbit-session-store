# qbit-session-store

Level: Installed by others

## Before editing

Read [README.md](README.md), [CONTRIBUTING.md](CONTRIBUTING.md), [CODE_STYLE.md](CODE_STYLE.md) for setup and conventions on this branch.
For vulnerability reports, follow [SECURITY.md](SECURITY.md).

## Where to work

Start in `src/`. Check dependencies and build plugins in `pom.xml`.
Use `checkstyle/` for style rules.
Review `docs/` when changing public behavior or configuration.
Check both allowed and denied access with synthetic users. Keep credentials and session data out of logs.

## Checks

Check active profiles in `pom.xml` and use the test procedure for the affected module.
Update `CHANGELOG.md` for user-visible changes.
Run `git diff --check` and report failed or skipped checks, including any missing prerequisites.

## Differences

This branch has no root Maven wrapper. Check its Maven and JDK requirements before building.
