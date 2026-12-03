# Rule documents

Both versions require shared reusable ecosystem public goods, no duplicate funding
of the same work/deliverable/cost, and at least 50% of the full award (including
engineering and maintenance) conditional on qualifying adoption. Missing evidence
is INCONCLUSIVE. Another grant to an organization alone is not duplicate funding.
V1's direct-customer-only adoption restriction is a demo governance policy choice,
not an official Canton rule. V2 also admits verified end-customer workflows through
providers/integrations, counting each customer once with component-version and
real-usage verification. Delivery, CI, deployment alone, LOIs and interest do not
qualify in either version. Step 2 still votes normally to activate v2.

The terms example is a bounded extract, not proof of fulfilled milestones, from
proposal #970 at commit `154de6262b994aadabf02afa951e15610277c255`, path
`rfps/security-assurance-incident-readiness/2026-11-Noves-open-source-canton-subledger.md`
in `canton-foundation/canton-dev-fund`. It permits provider/integration use and
allocates up to 6,500,000 CC of 9,500,000 CC total to verified adoption (68.42%).
Admissible terms alone do not establish funding-overlap clearance or grant approval.

The authoritative ledger reference carries an opaque location, optional commit
and SHA-256. Hash exact file bytes, including whitespace and terminal newline;
do not hash reserialized JSON.

Schema `babycdf.rule/1` has version and unique clauses. Kinds and indicators live
here, not in the ledger schema. PRESENCE_REQUIRED requires nonempty indicators;
CONTRADICTION_OR_SUPPORT rejects nonempty indicators. Unknown fields/kinds fail
closed. Relative paths resolve beneath an explicitly trusted local rule root;
remote locations must use approved HTTPS GitHub immutable commit URLs.
