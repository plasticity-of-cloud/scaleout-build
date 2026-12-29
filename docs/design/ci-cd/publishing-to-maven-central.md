# Publishing to Maven Central

Status: **deferred to a manual release workflow.** Community release tags publish Maven artifacts to
GitHub Packages automatically. Maven Central publication is intentionally a separate, manual action after
the `cloud.plasticity` namespace and publisher account are authorised in the Central Portal.

The `v2.0.0` Central deployment verified that signing, metadata, and credentials reach the Portal, but the
Portal rejected every artifact with `Namespace is not allowed`. GitHub Packages publication succeeded and is
the temporary source for the community, including Pro CI and local Pro development.

## Manual Central publication

Run **Publish Maven Central** from the Actions tab and provide an existing release tag such as `v2.0.1`.
The workflow:

1. validates and checks out that exact immutable tag;
2. verifies the matching `cloud.plasticity` client POM already exists in GitHub Packages;
3. builds, signs, and deploys the Maven artifacts from that tag to Central.

Maven Central cannot import a GitHub Packages artifact directly. Its Portal needs a fresh, signed Maven
bundle, so the workflow rebuilds the exact release tag rather than republishing a mutable main checkout. Do
not dispatch it until the Central namespace is authorised and the Central/GPG repository secrets are
configured. Central versions are immutable.

## Why bother at all

GitHub Packages **requires a token even for public packages** — measured, not assumed: an anonymous `GET` of
our own published `.pom` returns 401, the same URL with a token returns 302. Central needs no token. That is
the entire benefit, and it is a real adoption barrier for a plugin: every consumer must configure
`settings.xml` before their build resolves.

## Central readiness and prerequisites

**POM metadata, sources, javadocs, GPG signing, and Central Portal credentials** are configured and were
exercised by the `v2.0.0` deployment attempt. The unresolved prerequisite is Central Portal authorisation
for the `cloud.plasticity` namespace. Claim and verify it in the Portal before dispatching the manual
workflow again.

The project may also require a paid Central publisher tier because it is build tooling associated with a
commercial offering. Resolve that with Sonatype before enabling Central publication. GitHub Packages remains
the supported community source until then.

**Checksums** require no special configuration. Maven generates them during deployment.

## One thing worth checking before Central publication

Central's requirements page says: *"We discourage the usage of `<repositories>` and `<pluginRepositories>`."*
Our parent declares neither today, but the agent module and the example app reference repositories in places —
worth re-checking against the effective POM of each published module before a first deployment, since a
consumer resolving from Central should not be redirected to GitHub Packages for a transitive dependency.

## Version pinning note

`maven-source-plugin`'s newest published version is `4.0.0-beta-1`. This pins **3.4.0**, the newest plain
`x.y.z`, because [`.kiro/steering/tech.md`](../../../.kiro/steering/tech.md) rejects pre-release identifiers.
All three plugin versions were resolved against Central rather than taken from memory, per the same steering.
