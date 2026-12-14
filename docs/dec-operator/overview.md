# Decentralized operator

![The on-ledger contracts of a decentralized operator and the off-ledger services that act on them](images/dec-operator.svg)

## Must cover

- What a decentralized operator is: members who operate a decentralized party through a rules contract.
- What Daml enforces and what the DecOperator service reconciles in topology, with links to `ON-LEDGER.md` and `OFF-LEDGER.md`.
- How an app uses it: its rules template implements `DecOperatorRules` and `Voting`, and adds its own actions next to the `DOA_*` variants (0004, 0023).
- The member lifecycle: bootstrap, admission, activation, removal and readmission (0030 is Open).
- Synchronizer states and package vetting.
- How a decentralized operator moves to a new package version (`NextPackageVersion.validFrom`, 0025; 0039 is Open).
