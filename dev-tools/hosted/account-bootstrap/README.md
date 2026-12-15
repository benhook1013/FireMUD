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
