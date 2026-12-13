# Checks and failures

## Must cover

- `Check` and `Unmet`: a check returns its unmet conditions, and `requireMet` aborts on them.
- `expectMet`: a function that returns a value with the problems it found lets the caller abort on any problem or take the value alone.
- Aborting or ignoring: the `ignore*` filters and `applyFilters`, and when closing code skips an input instead of failing.
- The naming of checks (`valid*`, `validate*`, `ignore*`), with a link to `NAMING.md`.
- What a client can rely on in failure messages. Typed failures are Open (0048).
