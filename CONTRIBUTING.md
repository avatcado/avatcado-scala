# Contributing

Use a JDK 17 or newer, sbt 1.12.4 and Python 3.10 or newer. The included `scripts/sbt` launcher downloads a checksum-pinned sbt JAR into `.build` when needed. The Scala client and shared core resolve from the Avatcado Maven repository after release. Third-party dependencies and sbt resolve from Maven Central. All SDK tests run on synthetic data without API credentials.

## Bootstrap the JVM core

A Java 21 build of the shared core produces the reviewed binary while targeting Java 17. Start from the reviewed commit in a sibling [Java checkout](https://github.com/avatcado/avatcado-java). Use JDK 21 and Maven 3.9 for that build even when testing this client on JDK 17 or 25.

```sh
for project in ../avatcado-java/pom.xml ../avatcado-java/avatcado-jvm-core/pom.xml; do
  mvn -B -ntp -N -f "$project" -Dmaven.repo.local="$PWD/.build/m2" \
    -Dmaven.artifact.threads=1 -Daether.connector.http.retryHandler.count=0 clean install || exit 1
done
python3 -B scripts/verify_core.py --source .build/m2 --out .build/core
export AVATCADO_CORE_REPOSITORY="$PWD/.build/core"
```

The verifier checks the binary, its POM and the parent POM against [the public checksums](tests/core.sha256) before adding them to a new local repository. Use a fresh output directory for each run. After an approved release, use `python3 -B scripts/verify_core.py --avatcado --out .build/core` to stage those same three files from the [Avatcado Maven repository](https://www.avatcado.com/maven). Update the checksums only from an independently reviewed release record. Never derive them from the download being checked.

CI accepts `AVATCADO_JVM_CORE_REVISION` as a public 40-character lowercase commit ID from `avatcado/avatcado-java` before publication. Leave it unset to test the published Avatcado repository. The legacy `--central` flag is an alias for `--avatcado` in the verification script. Both paths use the same file pins. No account or credentials are required. The downloader accepts only the versioned Avatcado path, the matching immutable GitHub Release asset in `avatcado/avatcado-java` and the GitHub asset host. It checks every file against the reviewed SHA-256 pins before use.

The **Verify JVM core** job prepares just the parent POM, core POM and JAR once per run. Each JDK job downloads that run's verified files, rechecks all three pins in a fresh repository and only then starts sbt. The jobs run one at a time to limit requests to Maven Central. The gateway and the exact binary copied to the distribution get a separate check. A missing or mismatched file blocks the build. Rerun the full workflow to prepare a new handoff for a new attempt.

## Build and verify

Start with a failing test. Run `scripts/sbt test` frequently. Keep the fixture version in [the contract corpus](tests/fixtures/contract-v1.json) synchronized with the API. Any new operation needs a corresponding typed client method and consumer adapter. Never add keys, customer data or unredacted delivery records to fixtures.

```sh
scripts/sbt clean test 'Compile / packageSrc' 'Compile / packageDoc' makePom gatewayClasspath
python3 scripts/test_gates.py
python3 scripts/verify_package.py --out .build/distribution
```

After publication, run `sbt checkout/run effects/run` in `examples` to resolve the published Scala client. No repository credentials are needed.

These checks verify the archive contents, POM, Scaladoc, test reports and a fresh sbt consumer outside the checkout. The consumer compiles the [checkout](examples/checkout) and [Cats Effect](examples/effects) examples on Scala 3.3.8 and 3.8.4. The Cats Effect example maps fiber cancellation to a fresh client cancellation token for each evaluation. The client itself has no effect runtime dependency.

The optional output directory receives a reproducible ZIP containing only the Maven POM, binary, sources and Scaladoc. Choose a new directory for the next run. Existing archives are never overwritten.

The build creates a local Maven repository under `target/repository` and an isolated runner under `target/gateway`. The runner command is `java -cp 'target/gateway/*' com.avatcado.scalasdk.GatewayCheck tests/fixtures/contract-v1.json`. Run it only in an isolated gateway test. It requires `AVATCADO_BASE_URL` to point explicitly to `127.0.0.1` over HTTP with a port. A missing target, unapproved host, redirect, missing operation or altered callback fails verification.

Protected checks must validate the intended deployment and package digests before promotion. Local gateway rehearsal alone does not verify staging. Registry access, publishing, previous release comparison and post-release verification are separate release responsibilities. Public CI has read-only access.

Update the README, examples and changelog for user-facing changes. Include tested versions and any limits in your pull request.
