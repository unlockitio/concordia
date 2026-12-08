# Demo identity provisioning

Intake FULL and INCREMENTAL share the dedicated Intake user and journal, but run
sequentially. FULL exits after its durable checkpoint; INCREMENTAL starts only
after Resolver/Executor first-cycle readiness, alongside Reviewer. The published
identity mapping and governor pin are read-only configuration, not new secrets.
Resolver/Executor keep independent users and journals. No per-round review gate
or live acceptance is claimed.

Bootstrap provisions four distinct participant-local users and checks the complete
rights returned by `listUserRights`, including cardinality:

- The configured reader user (normally `babycdf-agent`) has exactly
  `[CanReadAs opener]`, with opener as primary party. There is no member read
  grant and no actAs grant.
- `<reader-user>-intake` has exactly `[CanActAs opener]`, with opener as primary
  party. CanActAs includes reads, so no redundant explicit CanReadAs is granted.

- `<reader-user>-resolver` and `<reader-user>-executor` each have exactly
  `[CanActAs opener]`, with opener as primary party. Neither receives member
  rights or redundant opener CanReadAs. Each has its own persistent journal.

`readback`, `readback-intake`, `readback-resolver` and `readback-executor` each
retain five fields: ledger port, opener party, deployed implementation package ID,
governor contract ID, user ID. Publication requires exact verified service rights.
`executable-package` separately pins the Executable interface package.
Resolver and Executor use independent Java entrypoints and containers; their
health modes read only and cannot submit. No GitHub or LLM secrets are mounted.

Reviewer and the demo Advisory entrypoint use the opener party filter for
StateService reads of EffectiveRule and AgendaProposal. Opener signs both
these templates; reading does not exercise the member-controlled ApplyRule
choice. Advisory's `--read-only-sandbox port party package-id` reuses the
state-query gateway, not the command-submitting SandboxBallots adapter. Its
ledger counts are textual readback, not voted-rule authority for its pinned
GitHub fixture review. The existing explicit submission CLI is not reachable
through this read-only mode or the demo entrypoint.

Provisioned rights are not proof of endpoint authorization enforcement. In an
unauthenticated sandbox, user rights readback establishes configuration, not an
API security boundary. This slice does not enable authentication or change
Canton deployment configuration. The readers construct no actAs requests in
their read-only mode; only an authenticated, rights-enforcing deployment can
turn the user grants into a caller authorization boundary.
