"""Triển khai bốn service lên cụm k3d theo đúng thứ tự (ADR-0021):

1. namespace, Service của hạ tầng, quyền mạng, Secret;
2. topic, tạo lại nếu Kafka đã khởi động lại và mất dữ liệu;
3. đăng ký hợp đồng sự kiện, vì service không tự đăng ký (ADR-0020);
4. migration, chạy từ đúng image sắp triển khai;
5. thay pod.

Bước nào hỏng thì dừng ở đó; hỏng trước bước 5 thì pod đang chạy giữ nguyên. Chạy lại bao nhiêu lần cũng được.

Chạy: `make k8s-deploy`, sau `make k8s-up` và `make k8s-images`.
"""

import argparse
import json
import re
import sys
import time
from collections.abc import Callable
from pathlib import Path
from urllib.parse import quote

import cluster
from cluster import NAMESPACE, NODE, ROOT, ClusterError, kubectl

sys.path.insert(0, str(ROOT / "contracts"))
import register  # noqa: E402

SERVICES = ("policy-service", "payment-service", "api-gateway", "ai-intelligent-service")
MIGRATIONS = "app.kubernetes.io/component=migration"
DNS_TIMEOUT_S = 120
MIGRATION_TIMEOUT_S = 180
ROLLOUT_TIMEOUT_S = 300


def secrets(env: dict[str, str]) -> list[dict]:
    """Mỗi service một Secret, chỉ chứa thứ service đó dùng: pod này bị lộ thì không lộ mật khẩu của pod khác."""

    def need(name: str) -> str:
        if not env.get(name):
            raise ClusterError(f"Thiếu {name} trong file env")
        return env[name]

    ai_user, ai_password = env.get("AI_DB_USER") or "ai_app", quote(need("AI_DB_PASSWORD"), safe="")
    values = {
        "policy-service": {
            "DB_USER": env.get("POLICY_DB_USER") or "policy_app",
            "DB_PASSWORD": need("POLICY_DB_PASSWORD"),
            "POLICY_SERVICE_CLIENT_SECRET": need("POLICY_SERVICE_CLIENT_SECRET"),
        },
        "payment-service": {
            "DB_USER": env.get("PAYMENT_DB_USER") or "payment_app",
            "PAYMENT_DB_PASSWORD": need("PAYMENT_DB_PASSWORD"),
            "REDIS_PASSWORD": need("REDIS_PASSWORD"),
        },
        "api-gateway": {
            "REDIS_PASSWORD": need("REDIS_PASSWORD"),
            "GATEWAY_CLIENT_SECRET": need("GATEWAY_CLIENT_SECRET"),
        },
        "ai-intelligent-service": {
            "DATABASE_URL": f"postgresql+asyncpg://{ai_user}:{ai_password}@ai-db:5432/ai_db",
        },
    }
    return [
        {"apiVersion": "v1", "kind": "Secret", "metadata": {"name": name, "namespace": NAMESPACE}, "stringData": data}
        for name, data in values.items()
    ]


def with_tags(manifest: str, tags: dict[str, str]) -> str:
    """Ghim image theo nội dung: tag cố định như `latest` thì không biết pod chạy bản nào, và không quay lui được."""
    for service, tag in tags.items():
        manifest = manifest.replace(f"insurbank/{service}:unset", f"insurbank/{service}:{tag}")
    left = re.search(r"\S+:unset\b", manifest)
    if left:
        raise ClusterError(f"Chưa biết phiên bản của {left[0]}")
    return manifest


def with_secret_versions(manifest: str, versions: dict[str, str]) -> str:
    """Ghi phiên bản của Secret vào pod. Pod chỉ đọc Secret lúc khởi động, nên đổi mật khẩu mà Deployment không đổi gì
    thì pod cũ chạy tiếp với mật khẩu cũ và triển khai vẫn báo xong."""
    for service, version in versions.items():
        manifest = manifest.replace(f"secret/{service}:unset", f"secret/{service}:{version}")
    return manifest


def missing_topics() -> list[str]:
    listed = cluster.run(
        "docker", "exec", cluster.container("kafka"), "kafka-topics", "--bootstrap-server", "kafka:29092", "--list"
    )  # fmt: skip
    return sorted({name for topic in register.TOPICS for name in (topic, f"{topic}.DLT")} - set(listed.split()))


def job_state(job: dict) -> str:
    done = {c["type"] for c in job["status"].get("conditions", []) if c["status"] == "True"}
    return "failed" if "Failed" in done else "complete" if "Complete" in done else "running"


def images_in_node() -> set[str]:
    listed = json.loads(cluster.run("docker", "exec", NODE, "crictl", "images", "-o", "json"))
    return {tag.removeprefix("docker.io/") for image in listed["images"] for tag in image.get("repoTags") or []}


def load_images() -> dict[str, str]:
    """Đưa image của `make k8s-images` vào node, trả về tag của từng service."""
    tags, missing = {}, []
    present = images_in_node()
    for service in SERVICES:
        built = f"insurbank/{service}:build"
        try:
            image_id = cluster.run("docker", "image", "inspect", "-f", "{{.Id}}", built).strip()
        except ClusterError as e:
            raise ClusterError(f"Chưa có image {built}. Chạy `make k8s-images` trước.") from e
        tags[service] = image_id.removeprefix("sha256:")[:12]
        pinned = f"insurbank/{service}:{tags[service]}"
        if pinned not in present:
            cluster.run("docker", "tag", built, pinned)
            missing.append(pinned)
    if missing:
        try:
            cluster.run("k3d", "image", "import", "-m", "direct", "-c", "insurbank", *missing)
        finally:
            cluster.run("docker", "rmi", *missing)  # chỉ gỡ tag tạm; image vẫn còn dưới tag `build`
        lost = set(missing) - images_in_node()
        if lost:
            raise ClusterError(f"k3d báo xong nhưng node không có {', '.join(sorted(lost))}")
    return tags


def explain(selector: str) -> str:
    """Vì sao các pod này chưa chạy được: trạng thái, sự kiện của Kubernetes và cuối log."""
    lines = []
    for pod in json.loads(kubectl("-n", NAMESPACE, "get", "pods", "-l", selector, "-o", "json"))["items"]:
        name, status = pod["metadata"]["name"], pod["status"]
        container = (status.get("containerStatuses") or [{}])[0]
        if container.get("ready") or status["phase"] == "Succeeded":
            continue
        waiting = container.get("state", {}).get("waiting", {})
        lines.append(f"--- {name}: {status['phase']} {waiting.get('reason', '')} {waiting.get('message', '')}".rstrip())
        # Container đã khởi động lại thì lần chạy trước mới có lỗi
        previous = ["--previous"] if container.get("restartCount") else []
        try:
            lines.append(kubectl("-n", NAMESPACE, "logs", name, "--tail=60", *previous))
        except ClusterError as e:
            lines.append(f"(chưa có log: {e})")
    return "\n".join(lines)


def wait_for_dns() -> None:
    """`k3d cluster create` xong thì DNS của cụm còn đang tải image. Pod chạy lúc đó không tìm ra tên của database."""
    deadline = time.monotonic() + DNS_TIMEOUT_S
    while True:
        ready = kubectl(
            "-n", "kube-system", "get", "endpointslices", "-l", "kubernetes.io/service-name=kube-dns",
            "-o", "jsonpath={.items[*].endpoints[*].conditions.ready}",
        )  # fmt: skip
        if "true" in ready.split():
            return
        if time.monotonic() > deadline:
            raise ClusterError(f"DNS của cụm chưa chạy sau {DNS_TIMEOUT_S} giây. Xem pod coredns ở kube-system")
        time.sleep(1)


def migrate(tags: dict[str, str]) -> None:
    wait_for_dns()  # các Job dưới đây là pod đầu tiên của lần triển khai
    # Job không sửa được, phải tạo lại. Chờ cả pod cũ tắt hẳn: hai pod cùng migrate một DB thì Alembic không có khóa
    kubectl("-n", NAMESPACE, "delete", "job", "-l", MIGRATIONS, "--ignore-not-found", "--cascade=foreground")
    kubectl("apply", "-f", "-", stdin=with_tags(kubectl("kustomize", str(ROOT / "infra/k8s/jobs")), tags))
    deadline = time.monotonic() + MIGRATION_TIMEOUT_S
    while True:
        jobs = json.loads(kubectl("-n", NAMESPACE, "get", "job", "-l", MIGRATIONS, "-o", "json"))["items"]
        states = {job["metadata"]["name"]: job_state(job) for job in jobs}
        if set(states.values()) == {"complete"}:
            return
        if "failed" in states.values() or time.monotonic() > deadline:
            unfinished = ", ".join(f"{name} {state}" for name, state in states.items() if state != "complete")
            raise ClusterError(f"Migration chưa xong ({unfinished}); chưa pod nào bị thay.\n{explain(MIGRATIONS)}")
        time.sleep(1)


def roll_out(overlay: str, tags: dict[str, str]) -> None:
    made = json.loads(kubectl("-n", NAMESPACE, "get", "secret", *SERVICES, "-o", "json"))["items"]
    versions = {secret["metadata"]["name"]: secret["metadata"]["resourceVersion"] for secret in made}
    manifest = with_secret_versions(kubectl("kustomize", str(ROOT / "infra/k8s/overlays" / overlay)), versions)
    kubectl("apply", "-f", "-", stdin=with_tags(manifest, tags))
    deadline = time.monotonic() + ROLLOUT_TIMEOUT_S
    for service in SERVICES:
        left = max(1, int(deadline - time.monotonic()))
        try:
            kubectl("-n", NAMESPACE, "rollout", "status", f"deployment/{service}", f"--timeout={left}s")
        except ClusterError as e:
            detail = explain(f"app.kubernetes.io/name={service}")
            raise ClusterError(f"{service} chưa sẵn sàng: {e}. Pod cũ vẫn phục vụ.\n{detail}") from e


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Triển khai bốn service lên cụm k3d")
    parser.add_argument("--overlay", default="dev", choices=["dev", "ci"])
    parser.add_argument("--env-file", type=Path, default=ROOT / ".env.example")
    parser.add_argument("--registry", default="http://localhost:8085", help="Schema Registry, gọi từ máy này")
    args = parser.parse_args(argv)
    started = time.monotonic()

    def step[T](name: str, action: Callable[[], T]) -> T:
        begin = time.monotonic()
        result = action()
        print(f"{name}: xong sau {time.monotonic() - begin:.0f} giây")
        return result

    def prepare() -> None:
        made = secrets(cluster.read_env(args.env_file))
        kubectl("apply", "-k", str(ROOT / "infra/k8s/platform"))
        cluster.apply(*made)
        cluster.connect_infra()

    def topics() -> None:
        if not missing_topics():
            return
        cluster.compose(args.env_file, "run", "--rm", "--no-deps", "-T", "kafka-init")
        if left := missing_topics():
            raise ClusterError(f"Kafka vẫn thiếu topic: {', '.join(left)}")

    def register_schemas() -> None:
        cluster.run(sys.executable, str(ROOT / "contracts/register.py"), "--registry", args.registry)

    try:
        tags = step("Nạp image", load_images)
        step("Hạ tầng và Secret", prepare)
        step("Topic", topics)
        step("Đăng ký schema", register_schemas)
        step("Migration", lambda: migrate(tags))
        step("Thay pod", lambda: roll_out(args.overlay, tags))
    except (ClusterError, OSError) as e:
        print(f"Triển khai dừng: {e}", file=sys.stderr)
        return 1
    print(f"Triển khai xong sau {time.monotonic() - started:.0f} giây. Mở http://localhost:8080")
    return 0


if __name__ == "__main__":
    cluster.use_utf8()
    sys.exit(main(sys.argv[1:]))
