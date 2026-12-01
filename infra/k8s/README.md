# Kubernetes (Tuần 9-10)

Kustomize, chạy trên Kind hoặc Minikube.

```text
k8s/
├── base/                 # Deployment, Service, ConfigMap, HPA cho từng service
└── overlays/
    ├── dev/              # 1 replica, resource nhỏ
    └── staging/          # 2+ replica, PodDisruptionBudget
```

Nguyên tắc: readiness/liveness dùng `/actuator/health/readiness|liveness` (Java) và `/health` (Python); secret lấy từ Secret (không commit), image build bằng Dockerfile multi-stage ở từng service.
