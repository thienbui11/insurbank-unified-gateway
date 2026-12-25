# Kubernetes (weeks 9-10)

Kustomize, running on Kind or Minikube.

```text
k8s/
├── base/                 # Deployment, Service, ConfigMap, HPA for each service
└── overlays/
    ├── dev/              # 1 replica, small resources
    └── staging/          # 2+ replicas, PodDisruptionBudget
```

Principles: readiness/liveness probes use `/actuator/health/readiness|liveness` (Java; the Gateway serves them on its management port 8084, which must not be exposed by the Ingress) and `/health` (Python); secrets come from Kubernetes Secrets (never committed); images are built from the multi-stage Dockerfile in each service.

Deploy order: register the `contracts/events/*.avsc` of the release, for each topic and its `.DLT`, **before** rolling out the pods, and never delete older versions of a subject. Services look up the schema they were built with ([ADR-0020](../../docs/adr/0020-producers-write-with-their-own-schema.md)); until it is registered their events wait in the outbox, and a rollback needs the older versions.
