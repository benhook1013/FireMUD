# Disposable Kind application prototype

The branch prototype exercises a separate offline application owner alongside the existing stock-cluster [factory inventory workflow](../../../.github/workflows/game-session-factory-qualification.yml). The [prototype test](test-kind-application-prototype.py) supplies an inert, local image receipt and independently pins its exact bytes, the source commit, the run identity, and the [authored inventory](../../deploy/held-login-compose-inventory.json). The resulting digest binds that evidence to the workload plan. The test runs in memory with image references under `example.invalid`.

The plan maps the 21 authored workload identities and their input references to fixed Pod and storage requirements. It assigns `restartPolicy: Never`, disables service-account token mounts, and carries shared keys for the signer, JWKS and authored-world receipt inputs. `ProjectedInput` and `IsolatedRunStorage` describe input and backing requirements. Effective configuration values, portable storage, startup dependencies, workload incarnations, and complete owner-family and cleanup declarations remain rollout inputs.

The offline owner reserves one installation for one World operation. A disconnect preserves the reservation. Exact committed or positively aborted evidence permits one cleanup instruction bound to the run, installation digest and operation. The caller in these tests plays the trusted terminal evidence role. The cleanup instruction is data and has no execution path.

Run the local checks from the repository root.

```bash
python3 dev-tools/hosted/account-bootstrap/test-kind-application-mapping.py
python3 dev-tools/hosted/account-bootstrap/test-kind-application-owner.py
python3 dev-tools/hosted/account-bootstrap/test-kind-application-prototype.py
```

## Rollout decision

A trusted run would need approval for an exact candidate-image intake and a job-local application owner on the existing pinned runner. Keep the job's private cluster credential with the owner. Resolve the full workload plan and complete owner and input declarations under the [installation contract](../../../design/architecture/system-architecture-deployment-runbook.md#runtime-ownership-installation-inventory). The owner must verify the completed installation and enforce replacement exclusion across Kubernetes control paths and workload restarts through World’s actual transaction. It can then supply the real `HeldInstallation` interface and prove terminal commit and abort with an isolated workload. Teardown requires attributable terminal evidence. A lost runner makes that generation unusable and its result unqualified.

## Local installation qualification

The [input compiler](kind_application_inputs.py) binds resolved Compose environment values to immutable Secrets in the selected namespace and requires explicit backing for every mapped mount. The [manifest compiler](kind_application_manifest.py) uses those inputs and the pinned image plan to emit 21 fixed Pods and cluster-internal Services. It preserves dependency and fixed-address obligations in annotations for the run owner. A single-node local volume can back a shared writable source without a `hostPath` Pod volume. The owner must establish that volume's custody and bind it to an actual node and claim.

This manifest is ready for schema admission after compiling with local inputs. The Game Session Pod waits at its entry point for an immutable startup marker bound to its observed UID and IP. That marker is the only optional mount. The run owner must first observe the receiver address, mint the signer projection for it, and satisfy the recorded startup dependencies. Only then can the owner issue the marker for that same Pod. The rendered plan and image receipt are inputs to installation verification. Complete owner-family and cleanup declarations and independent installed readback are required before World can acquire an installation artifact.

The [local hold transport](kind_installation_hold.py) and [World receiver](../../../services/world-management-service/src/main/java/net/firedevops/firemud/worldmanagement/tenant/LocalKindProtectedInstallationSource.java) use a private Unix socket for qualification. The receiver pins the exact bytes. The owner verifies that the seal is still current before handing over bytes and again during the hold. An interrupted issued scope prevents new acquisitions. Closing the scope does not authorize physical teardown. Keep cluster teardown under the owner until independent terminal evidence is available.

For a disposable `dev` installation, World composes the socket-backed registry when the `run-owned-kind-world-installation` profile and the initial-admission fixture flag are both enabled. Configure `firemud.world.kind-installation.socket` with the absolute socket path in the private run-owned volume and `firemud.world.kind-installation.artifact-digest` with the owner's independently verified SHA-256 digest. For an installation that must migrate before the owner seals its artifact, enable `firemud.world.kind-installation.late-pin` instead of passing a digest. World reads `expected-digest` beside the socket at the first acquisition. The file must be private, owner-controlled and contain one SHA-256 digest followed by a newline. Acquisition stays unavailable until that file is present and rejects changes to the accepted pin. The profile is disabled under `prod`. The socket transport carries the held artifact and currentness checks. The run owner remains responsible for exclusion and terminal readback.

The proposed hosted intake is a separate trusted operation. Keep the pinned runner and existing job-private kubeconfig. Build only an approved same-repository source comparison in a credential-free build job, bind its full head, base and merge SHAs to the resolved OCI digest receipt, and pass same-run artifacts to the isolated owner. The owner checks all declared workload identities and immutable image digests before applying anything. Qualification requires the normal held-LOGIN run and authenticated cleanup on that exact installation.
