# Build and test Concordia

Install the toolchain, build every package, run the Daml Script tests and depend on Concordia from your own package

Concordia builds with `dpm`, the Daml Project Manager, and Daml SDK 3.7.7. No Concordia package is released, so you build the DARs from source and reference them from your package.

## Install the toolchain

CI pins the versions in `.github/workflows/ci.yml`:

| Tool | Version | Used for |
|---|---|---|
| `dpm` | 1.0.10 | Building, testing and running a sandbox |
| Daml SDK | 3.7.7 | The `sdk-version` of every `daml.yaml` |
| JDK | 17 | `dpm test`, `dpm sandbox` and `dpm script` |

1. Install a JDK 17 and put `java` on your `PATH`.
2. Install `dpm` on Mac or Linux:
   ```bash
   curl https://get.digitalasset.com/install/install.sh | sh
   export PATH="${HOME}/.dpm/bin:${PATH}"
   ```
   For Windows and for a manual install, see [dpm](https://docs.canton.network/sdks-tools/cli-tools/dpm).
3. Install the SDK that the packages pin:
   ```bash
   dpm install 3.7.7
   ```
4. Check the versions:
   ```bash
   dpm --version
   java -version
   ```

The install script installs the latest `dpm`. CI downloads the bare `dpm` 1.0.10 binary from `europe-docker.pkg.dev/da-images/public/components/dpm` instead. If a newer `dpm` fails on this repository, install 1.0.10 the same way.

## Build every package

From the repository root:

```bash
dpm build --all
```

`dpm build --all` builds the packages listed in `multi-package.yaml`, in that order: `cap-core`, `cap-governance`, `dec-operator`, `cap-exchange`, `cap-auctions`, then `examples/`. A package references the DARs of the packages it depends on by path, so a package builds only after its dependencies.

Each package writes its DAR to `<package>/.daml/dist/<name>-<version>.dar`. For example, `cap-core/utils` writes `cap-core/utils/.daml/dist/cap-core-utils-0.1.0.dar`. `.gitignore` excludes these DARs.

The Token Standard DARs are not built here. The API packages are committed in `lib/`, and the test registries that the ledger tests and demos run against in `cap-exchange/testing/lib/`.

## Run the tests

`dpm test --package-root <package>` runs every Daml Script of one package on the in-memory ledger of Daml Script. Run `dpm build --all` first: the test packages reference the library DARs by path.

**Library tests.**

```bash
dpm test --package-root cap-core/tests/unit
dpm test --package-root cap-core/tests/ledger
dpm test --package-root cap-governance/tests/unit
dpm test --package-root dec-operator/tests/unit
dpm test --package-root cap-exchange/tests/unit
dpm test --package-root cap-exchange/tests/ledger
dpm test --package-root cap-auctions/tests/unit
dpm test --package-root cap-auctions/tests/ledger
```

CI runs every package that matches `.*/tests/[^/]*`, which is each of the above.

**Demos and end-to-end flows.**

```bash
dpm test --package-root examples/dec-name-registry/e2e
dpm test --package-root examples/dec-name-registry/demo
dpm test --package-root examples/auctions/sealed-single-lot/demo
dpm test --package-root examples/auctions/dutch-single-lot/demo
dpm test --package-root examples/exchange/otc-offer/demo
```

`examples/dec-name-registry/e2e` runs the governance flow and the auction flow through the members' services and the app backend. The `demo` of the name registry has one script per case. Those of the auctions run one whole auction, and that of the sealed auction also tests the choices that allocate in the same transaction. `examples/exchange/otc-offer/demo` has one script per template.

## Run the demos on a sandbox

`scripts/sandbox-test.sh` runs the scripts of the demo and end-to-end DARs on a Canton sandbox instead of the Daml Script ledger:

```bash
dpm build --all
./scripts/sandbox-test.sh
```

For each DAR, the script starts `dpm sandbox --static-time` on `localhost:6865`, uploads the DAR, runs every script in it with `dpm script --all`, and stops the sandbox. Each DAR gets a new sandbox, because the scripts of different DARs allocate parties with the same hints and set the ledger time. The script exits with status 1 if a DAR is missing or a script fails.

| Variable | Default | Effect |
|---|---|---|
| `LEDGER_HOST` | `localhost` | A host other than `localhost`, `127.0.0.1` or `::1` runs every DAR on that ledger, without starting a sandbox. |
| `LEDGER_PORT` | `6865` | The Ledger API port. |
| `FRESH_SANDBOX` | unset | When set, the script exits if the port is in use instead of reusing the process on it. |

If a sandbox already listens on the port, the script runs every DAR on it and leaves it running. That sandbox must run with `--static-time`, and it keeps its state between DARs: a later DAR can fail on the parties and time of an earlier one. If a process other than `java` holds the port, the script exits.

The script uses `lsof` to find the process on the port. Without `lsof`, it always starts its own sandbox, which fails if the port is in use.

## Depend on Concordia from your package

Until the first release, build Concordia from source and add its DARs to the `data-dependencies` of your `daml.yaml`:

1. Clone this repository and check out the commit you build against.
2. Run `dpm build --all`.
3. Reference the DARs of the packages you use, and the Token Standard DARs they depend on, from `lib/`:

```yaml
sdk-version: 3.7.7
name: my-app
version: 0.1.0
source: daml
dependencies:
- daml-prim
- daml-stdlib
data-dependencies:
- <concordia>/lib/splice-api-token-metadata-v1-1.0.0.dar
- <concordia>/cap-core/authentic-id/types/.daml/dist/cap-core-authentic-id-v1-0.1.0.dar
- <concordia>/cap-core/utils/.daml/dist/cap-core-utils-0.1.0.dar
- <concordia>/cap-governance/execution/.daml/dist/cap-governance-execution-v1-0.1.0.dar
build-options:
- --target=2.3
```

Replace `<concordia>` with the path of your clone.

**List the DAR of every Concordia package that you import**, as `examples/dec-name-registry/names/daml.yaml` does.

**Use Daml-LF target 2.3 or later.** Every Concordia package builds with `--target=2.3`. A package cannot depend on a package that targets a later Daml-LF version than its own.

**Pin the commit.** Every Concordia package has version `0.1.0`, and its package ID depends on its source. A rebuild from another commit gives a package with the same name and version and another package ID. A participant rejects the second package on upload with `KNOWN_PACKAGE_VERSION`. To run a new build on the same participant, start from a new sandbox. Concordia is pre-release, and its interfaces, choices and package names still change between commits.

## Next steps

- [Packages](../overview/packages.md): where each package is in the repository.
- [Examples](../../README.md#examples)
