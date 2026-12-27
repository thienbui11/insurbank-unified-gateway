# Kubernetes (k3d)

The four services run on a one-node [k3d](https://k3d.io) cluster. Databases, Kafka, Redis, the Schema Registry and Keycloak stay outside the cluster, in Docker Compose, the way a bank keeps them outside in managed services. The reasons are in [ADR-0021](../../docs/adr/0021-stateless-services-on-kubernetes.md).

```mermaid
flowchart LR
    B([Browser]) -->|127.0.0.1:8080| GW
    B -->|keycloak.localhost:9000| KC
    subgraph k3d["k3d cluster, namespace insurbank"]
        GW[api-gateway] --> P[policy-service] --> AI[ai-intelligent-service]
        GW --> PAY[payment-service]
        P --> PAY
    end
    subgraph compose["Docker Compose, same Docker network"]
        KC[Keycloak]
        DB[(PostgreSQL x3)]
        K[[Kafka + Schema Registry]]
        R[(Redis)]
    end
    k3d -->|Services without a selector| compose
```

## Run it

Needs Docker, `k3d` 5.8, `kubectl` 1.34 or newer, GNU Make and Python 3.12. Stop `make infra-up` first: both use ports 8085 and 9000.

```bash
make k8s-up        # infrastructure, topics, cluster
make k8s-images    # build the four images
make k8s-deploy    # schemas, migrations, then the pods
make k8s-check     # sign-in, permissions, schemas, network rules
make k8s-scenarios # optional, see below; deploy with K8S_OVERLAY=ci first
make k8s-down      # delete the cluster and its infrastructure
```

Open <http://localhost:8080> and sign in as `officer` or `reviewer` with the demo passwords from `.env.example`. All data lives in memory and is gone after `make k8s-down`, so the sample passwords are enough; to use other ones pass `K8S_ENV_FILE=...` to every command. After changing code, run `make k8s-images k8s-deploy` again.

`make k8s-logs` prints pods, events and logs when something fails.

## What a deployment does

`deploy.py` stops at the first step that fails. Up to and including migrations, no running pod has been touched:

1. **Topics.** Recreated if Kafka restarted, because it keeps its data in memory here.
2. **Schemas.** Registers `contracts/events/*.avsc` for each topic and its `.DLT`. Services never register schemas themselves; without this step their events wait in the outbox ([ADR-0020](../../docs/adr/0020-producers-write-with-their-own-schema.md)). Older versions stay, because a rollback needs them.
3. **Migrations.** One Job per service, from the exact image about to be rolled out, once the cluster's DNS answers. Pods do not migrate on startup.
4. **Rollout.** A new pod must be ready before an old one stops, so a broken release never reduces the number of pods serving traffic. All four services roll at once: if one fails, the others may already run the new version, so fix it and deploy again, or undo each one. Pods are also replaced when their Secret changes.

Roll back with `kubectl --context k3d-insurbank -n insurbank rollout undo deployment/payment-service`. The database is never rolled back, so **every migration must also work with the previous version of the code**.

## Proof that no premium is charged twice

`make k8s-scenarios` keeps adding premiums that are due today and changes the cluster while they are being collected. It needs two Payment pods, so deploy with `K8S_OVERLAY=ci`. CI runs it whenever it deploys, which is when the cluster files, the infrastructure, an event contract, a migration or a service's configuration changes.

| Scenario | What happens | What must hold, besides the checks below |
| --- | --- | --- |
| `rolling-update` | Every Payment and Policy pod is replaced | Money moved before, during and after the old pods stopped, and collection never paused for more than 30 seconds |
| `bad-release` | A version that cannot start is deployed, then rolled back | Both old pods stay ready, and collection never pauses for more than 30 seconds |
| `crash-mid-debit` | A Payment process gets `SIGKILL` while its debits wait for the bank, so **no money has moved yet** | At least one debit was abandoned, reconciliation closed it, and the premium was collected by a second payment |
| `crash-after-debit` | Every Payment process gets `SIGKILL` when **the bank has taken the money** but Payment has not recorded it. The scenario creates that moment by locking the outbox table, so the result cannot be saved | At least one premium was in that state, and reconciliation recorded the debit instead of repeating it |

After each one, every premium is `PAID` by exactly one payment, every account has exactly one debit and the right balance, no event is left in an outbox and every dead-letter topic is empty. A scenario in which no money moved at the critical moment fails, even if the books are right.

Five runs in a row on one laptop cluster passed, 20 of 20. In each update 30 to 45 debits ran while the old pods were stopping, with pauses of at most 7 seconds. Recovery from a kill depends on what the bank knows:

- **The bank had taken the money** (3 premiums in each run, 15 in all, none debited again): settled in 48 to 57 seconds, mostly the restart and the 30-second lease of the dead pod's lock.
- **The bank had not:** settled in 134 to 139 seconds. About two minutes of that is deliberate, because an unanswered debit stays valid that long and may not be collected again before it expires ([ADR-0012](../../docs/adr/0012-payment-reconciliation.md)).

The checks were also broken on purpose. Each of these turned them red: a second ledger entry (tried on the comparison of the books alone), a rollout that may stop old pods early, disabled reconciliation, and a bank that forgets debits it made. The last one charged three accounts twice, and the scenario named all three.

## Layout

| Path | Content |
| --- | --- |
| `k3d.yaml` | Cluster: one node, no Traefik, no load balancer |
| `platform/` | Namespace, Services pointing at the infrastructure, network policies |
| `base/` | Deployment and Service of each service |
| `pod-defaults/` | Security settings shared by every pod and Job |
| `jobs/` | Migration Jobs |
| `overlays/dev`, `overlays/ci` | One pod per service; two Payment and Policy pods with short job intervals |
| `cluster.py`, `deploy.py`, `check.py`, `scenarios.py` | Python standard library only. `make k8s-test` runs their unit tests without a cluster |

## Security

- The namespace enforces the `restricted` Pod Security Standard: no root, no extra privileges, no capabilities. The root filesystem is read-only except `/tmp`.
- Each service gets its own Secret with only the values it uses. Secrets are created from the env file at deploy time and are never committed.
- Network policies deny all incoming traffic, then allow exactly: anyone → Gateway 8080, Gateway → Policy and Payment, Policy → Payment and AI. The Gateway's management port 8084 is reachable only by the kubelet.

## Not done, on purpose

| Missing | Why, and what production needs |
| --- | --- |
| Autoscaling | Kafka has 3 partitions and each pod may hold 20 database connections, so scaling on CPU exhausts PostgreSQL before it collects premiums faster. Scale on consumer lag once partitions grow |
| PodDisruptionBudget | Protects against node drains; there is one node |
| Outgoing traffic rules, TLS | Needed in production, together with an Ingress |
| Secret manager | Plain Kubernetes Secrets are only base64 encoded in etcd |
| More than one Gateway pod | Sessions are in memory; they must move to Redis first |
| AI model | There is no Ollama in the cluster and no Gemini key, so a submitted claim is accepted and then waits for its invoice to be read. Premium collection works fully; for the claim flow use the [claim demo runbook](../../docs/demo/README.md) |
| Real bank adapter | Payment runs with the `local` profile, which contains the simulated bank |
