# SAR Server — Coding Agent Guide

Read [AGENT_GUIDE.md](AGENT_GUIDE.md) in full before changing code. It preserves
the complete architecture, configuration, deployment, development rules, and documentation
index. Start at `STATUS.md` for current project state.

Spring Boot 4 / Java 25 multi-module Gradle backend for Save-A-Recipe.
The `extractor/` directory is Gradle module `:cookbook`; `recipe-sdk/` is `:recipe-sdk`.
Run commands from the checkout root, including when working in a worktree:

```sh
./gradlew build
./gradlew :cookbook:test
./gradlew :cookbook:intTest
./gradlew :cookbook:checkCoverage
```

- Follow Controllers → Services → Repositories/Clients and existing validation/security.
- Preserve entitlement/quota enforcement, Firebase authentication, and secure secrets handling.
- Read the guide's GraalVM reflection guidance before changing native-image behavior.
- Features described in the full guide may be branch-specific; check the active code.
- Deployment uses GitHub Actions and the sibling sar-infra repository. Follow the
  guide's deployment and branch-protection rules; merging/deploying is separate work.

The detailed guide was moved out of this entrypoint to avoid instruction truncation.

## Version bumps

The version is the `version = "X.Y.Z-SNAPSHOT"` line in `extractor/build.gradle.kts`. Every deploy from
`main` releases it as `X.Y.Z` and then raises the patch number by itself. Agents decide the minor bump:

| Change | Bump |
|---|---|
| New or changed capability for users, API clients or operations: an endpoint or response field, a storage backend, auth, quota or billing behavior, a new extraction path, monitoring | **Minor**, in the same PR |
| Breaking API or stored-data change, or a platform upgrade (Spring Boot major, Java release) | **Minor**, in the same PR; name what breaks in the PR description |
| Bug or security fix, performance, refactoring, prompt or model tuning, dependencies, tests, CI | None: the deploy raises the patch |
| Docs only (`**.md`, `docs/**`) | None: it does not deploy |
| Major (`1.0.0` and later) | Only when the user asks |

- **How:** take the version on current `origin/main`, raise the minor, reset the patch and keep the suffix:
  `0.15.37-SNAPSHOT` → `0.16.0-SNAPSHOT`. Change only that line and keep its format, because
  `extractor/scripts/version-updater.sh` matches it exactly.
- **When:** make it the last commit before merging. Every deploy edits the same line on `main`, so an early
  bump conflicts; resolve it by raising the minor of the version now on `main`.
- **Once per feature:** if a feature takes several PRs, bump in the one that makes it available. A PR with
  several features gets one bump.
- **Missed bump:** released versions keep their numbers. If features shipped as patches, the next feature PR
  raises the minor once for all of them.
- **Say it in the PR description:** `Version: minor, 0.16.0` or `Version: patch (automatic)`.
- **Merge one deploying PR at a time:** wait for the `chore: bump version to …` commit on `main` before
  merging the next. Otherwise both deploys use the same version and the second cannot create its tag.

## Product context

Read `../AGENTS.md` when the sibling SAR umbrella exists. It describes the product,
shared contracts, and cross-repository documentation. A standalone checkout may lack it.
