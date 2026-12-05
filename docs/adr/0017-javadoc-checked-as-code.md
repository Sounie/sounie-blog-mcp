# 17. Javadoc checked as code

Date: 2026-12-05

## Status
Accepted (2026-12-05, by the owner; branch `refactor/javadoc-checks`).

## Context
Main code carries about 1,000 Javadoc blocks, with 165 `{@link}` references and about 145 citations of `docs/`
sections. Nothing checked them: `-Xlint:all` does not include doclint, and `check` does not run the `javadoc` task.
So a rename or a deleted member could leave a dangling reference with the build still green. Some comments also
repeated values owned by another type. The clearest case was `ImageRejection`, whose comments and user-facing
explanations hard-coded the redirect, size and minimum-side limits held in adapter and other domain classes.

## Decision
1. `compileJava` runs with `-Xdoclint:all,-missing`. Under `-Werror`, a broken `{@link}` or `{@value}`, a misplaced tag
   or malformed HTML fails the build. `missing` is off, so no comment is ever required. Test sources are not checked.
2. A comment that names a value or member owned by another type uses `{@value}` or `{@link}`, which doclint checks,
   rather than a copied number or a type name in `{@code}`, wherever the layering allows the reference.
3. Text that must state a limit is derived from the owning constant. The redirect limit and minimum side moved from the
   adapters into `search.domain.image.ImageLimits`, which the adapters alias (as `HttpImageSource.MAX_BYTES` already
   aliased `ImageQuery.MAX_FILE_BYTES`). `ImageRejection` builds its explanations from those constants, and
   `ImageRejectionTest` still pins the exact texts, so changing a limit forces a review of the wording.
4. The `code-reviewer` checklist flags comments that restate behaviour owned elsewhere or that a change made untrue,
   including stale `docs/` section citations.

## Alternatives
- **Run the `javadoc` task in `check`.** It catches the same errors but generates HTML on every build and is slower.
  The compiler flag checks at compile time with no extra task.
- **Automate the `docs/` citation check** (a test matching each "(x.md N.N)" against headings). Deferred: renumbering
  has not happened yet, so review covers it for now.

## Consequences
- Doc comments get the same safety as code for references; their meaning still relies on review.
- Imports used only by Javadoc links are allowed. ArchUnit reads bytecode, so it cannot see them: a link must respect
  every ArchUnit rule as if it were code, including the narrow ones (`app.mcp` does not depend on the rest of `app`;
  `shared.query` and `shared.storage` use JDK types only; no sub-package cycles). Where a link would cross one of those
  rules, keep the name in `{@code}`.
