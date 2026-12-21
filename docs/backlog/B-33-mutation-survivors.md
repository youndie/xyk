---
id: B-33
title: "What the replay of three server fixes under kaputt left alive"
status: open
priority: P3
size: S
stage: stage-1-product
epic: feature-ingest
blocked_by: []
---

# B-33 — What no test pins on the lines of three recent fixes

The server applies sborka's `sborka.mutation` convention: kaputt, with its version pinned by sborka (youndie/kaputt#5).

## How it was run

The first mutation run replayed the last three `fix(server)` commits on the lines they changed, on the JVM target:

- #17 `4d97e7a`, bind SQL values as parameters;
- #19 `9ea8cf5`, count a refusal only against an endpoint that exists;
- #21 `2e7f279`, log the message of a failed sweep.

```bash
./gradlew --no-configuration-cache :server:mutationTest -Pmutation.since=4d97e7a~1 -Pmutation.targets=jvm
```

`mutationTest` covers 203 mutants: 145 killed, 58 survived, 43 s. Of these, 108 sit on lines the three fixes wrote:

| fix | killed | survived |
|---|---|---|
| #17 `4d97e7a` | 65 | 19 |
| #19 `9ea8cf5` | 12 | 6 |
| #21 `2e7f279` | 0 | 6 |

## Holes

1. **#21's own change is untested** (`Main.kt:124`, `:135`, `:278`). The log lines for a failed checkpoint, retention sweep and rejection flush can each be deleted, `println` and all, and every test still passes. That log line was the whole fix.
2. **`Sqlx4kDeliveryRepository` never runs in a unit test** (`:29`, `:83`, `:97`). The due-deliveries query, the attempt update and the attempts query are never executed. #17 rewrote all three to bound parameters, and no test reads them back.
3. **Adding a subscriber with a valid URL is never exercised** (`RegistryRouting.kt:153`). Turning `?.let` into `!!` would throw on every good request, and that mutant is never reached.
4. **NUL errors name the wrong field and no test notices** (`RegistryRouting.kt:52`, `:104`; `Rules.kt:47–48`). The field names `scheme`, `secret`, `schemeConfig.prefix` and `schemeConfig.encoding` can be emptied. A test sends NUL in other fields only.
5. **The journal's endpoint filter** (`Sqlx4kJournalRepository.kt:120`). Dropping the filter's bound value survives, so no listing filtered by endpoint is checked against what comes back.
6. **The endpoint list's order** (`Sqlx4kRegistryRepository.kt:18`). ` ORDER BY e.created_at DESC` can be removed. No test lists two endpoints and reads their order.

## Equivalent

- `Sqlx4kJournalRepository.kt:145`, `limit + 1` → `limit + 2`. Fetching one row more changes neither the page, which is `take(limit)`, nor `next`, which only asks `rows.size > limit`.
- `Sqlx4kEventRepository.kt:69–70`, `?.` → `!!`. The only caller, `endpointToBlame`, wraps `enabledScheme` in `suspendRunCatching`, so a throw on an unknown endpoint becomes the same `null`.
- `AcceptEventUseCase.kt:98`, `scheme in verifiers` → `true`. `schemeProblem` refuses to store a scheme that is not implemented, and every implemented scheme has a verifier. A stored endpoint therefore never fails this test.

## Not holes

- **Message text** in `ErrorResponses.kt:52–53`, `IngestRouting.kt:155` and `Sql.kt:32`. These are log lines, or a message whose class is what is tested. A test of the 500 path would cover the first, together with hole 1.
