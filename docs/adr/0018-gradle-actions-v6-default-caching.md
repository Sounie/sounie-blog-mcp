# 18. gradle/actions v6 with its default caching

Date: 2026-12-28

## Status
Accepted (2026-12-28, by the owner; branch `chore/gradle-actions-v6`).

## Context
All three workflows (`ci.yml`, `dependabot-verification-metadata.yml`, `dependency-submission.yml`) pinned
`gradle/actions` v5.0.2. Its caching is MIT-licensed and includes cleanup, deduplication across jobs and prefix restore
keys. v5 has had no release since February 2026, and v5.0.2 is in range of GHSA-chpw-2mqm-95cc (High, fixed in 6.4.1).
That advisory concerns `download-and-submit` mode, which this repo doesn't use.

From v6.0.0, the default ("enhanced") cache provider is Gradle's closed-source `gradle-actions-caching` component.
Using it accepts its licence and the Gradle Technologies Terms of Use from Gradle, Inc. In outline:
- Free for public repositories, which this one is. Private repositories are in a Free Preview, and pricing for large
  commercial organisations is planned.
- Gradle may change the terms with notice on its site, and may suspend or end access at its discretion. The software
  comes with no warranty and liability is capped. The user indemnifies Gradle. Disputes go to individual arbitration
  under California law, with an opt-out by written notice within 30 days of first accepting.
- The licence allows use "solely for internal CI/CD purposes" and bars reverse engineering and redistribution.
- Gradle says it uses only metadata, such as cache keys, to run the service. Cached content stays in GitHub's cache.
  Being closed source, the component can't be audited.

## Decision
Upgrade all three workflows to v6.5.0 (pinned by commit SHA) and keep the default cache provider, accepting those terms.

- No `verification-metadata.xml` change is needed:
  - The build verifies checksums only. The v6.4.0 signing-key note applies to signature verification.
  - `dependency-submission` turns dependency verification off for its own run, as v5 did.
  - `setup-gradle` applies no extra plugins with the inputs used here.
- Issue gradle/actions#1088 is still open, so its note stays in `dependency-submission.yml`.

## Alternatives
- **Stay on v5.0.2.** Keeps MIT caching with cleanup and deduplication, but gets no further fixes, including the
  6.4.1 security fix.
- **v6 with `cache-provider: basic`.** MIT, avoids the terms. The whole Gradle User Home is cached under a key hashed
  from the build files, with no restore keys, cleanup or deduplication. So every dependency bump starts with an empty
  cache, and PR branches (read-only) re-download everything, including the pinned Hugging Face model files, on each run.
- **Disable caching.** Avoids the terms, but every run downloads everything.

## Consequences
- The first run after the upgrade has a cache miss (v6.3.0 invalidated existing entries).
- The submitted dependency graph gains `gradle-core` as a development-scope dependency.
- A fork running these workflows uses the component too, and so accepts the terms itself.
- If Gradle withdraws the component or changes its terms, switch to `cache-provider: basic`, one input per step.
- `dependency-submission` runs only on push to `main` or by hand, so the PR's CI doesn't exercise it. Check its first
  run after merge.
