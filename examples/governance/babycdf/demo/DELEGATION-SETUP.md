# Synthetic delegation setup

`up` runs this setup after bootstrap, then publishes `delegated-identities.json`
and `delegated-governor` before one-shot Intake FULL. Both FULL and INCREMENTAL
read those files from the read-only state mount. Seven stakeholders authorize
delegation; ordinary rounds still have five primary ballots. Resolver and Executor
complete a first cycle, then Reviewer and INCREMENTAL start together. There is
no per-round review gate. No live acceptance has been performed.

The host setup script acts as the synthetic stakeholders. Intake does not accept
credentials for them. Matching setup reruns reuse the collective authorization;
partially accepted collective proposals retain their original scope and interval.

When forming a new collective, an individual credential is reusable only when its
expiry covers the entire new collective interval. More than one reusable
credential for a stakeholder is refused rather than selected arbitrarily.

Publication writes the governor pin before the identity mapping. Both files are
removed by the existing fresh-network `up` and `down` cleanup paths. This does not
make the whole stack startup resumable.

The publisher checks validity with the host UTC clock. Clock skew can therefore
refuse an otherwise ledger-valid configuration or temporarily accept a locally
valid timestamp. This host check is only a publication preflight: the ledger
checks validity independently in delegation acceptance and authorization use.
