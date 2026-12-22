# Maintenance Tools

Detail for maintenance workflows and helpers in this folder. The agent-facing rules stay in [validation and runtime proof](../../design/developer-workflows/validation-and-runtime-proof.md).

## Local Renovate Extraction

When changing Renovate configuration or dependency declaration forms, optionally use the official CLI's [local platform](https://docs.renovatebot.com/modules/platform/local/) and [extract-only dry run](https://docs.renovatebot.com/self-hosted-configuration/#dryrun) alongside the repository authority checks (`bash dev-tools/tests/workflow-version-authority-contract.sh`). This temporary tool does not require a global installation, a service, or a new wrapper, and is not a required step for every PR. From the repository root, select the exact Renovate version being verified and run:

```bash
LOG_LEVEL=debug npm exec --yes \
  --package="renovate@${FIREMUD_RENOVATE_VERSION:?select the Renovate version being verified}" \
  -- renovate --platform=local --dry-run=extract --force-cli=true
```

Use a Node runtime supported by both the selected Renovate version and its optional RE2 dependency. RE2 must actually load for the repository's regex patterns; invoking npm exec or npx alone does not prove native optional dependencies installed successfully. If initialization skips because of the environment, report that limitation rather than treating exit zero as success.

Confirm the logs show actual repository initialization and dependency extraction with the expected package names, tags, and digests and no configuration skip. Extract-only proof does not check available-release compatibility or replace required CI and container execution proof.

## Daemon JDK Artifact Maintenance

Renovate moves the five links in the [daemon criteria](../../gradle/gradle-daemon-jvm.properties) in its weekly update. Its `temurin-25-daemon-jdk` datasource reads Adoptium's official Java 25 GA releases and lists a release only when the Linux and macOS (x64 and AArch64) and Windows x64 HotSpot JDK files all exist under their expected names, so all five links always move to one release. Windows AArch64 is left out because Temurin 25 publishes no build for it; set up a compatible JDK there by hand.

Change the links through that rule, not by running `updateDaemonJvm` on its own: it writes the resolver's download links, which the rule no longer matches. Moving to another Java feature version means changing the rule, its datasource, and `toolchainVersion` together.
