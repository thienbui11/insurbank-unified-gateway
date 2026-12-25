"""Triển khai bốn service lên cụm k3d theo đúng thứ tự (ADR-0021):

1. namespace, Service của hạ tầng, quyền mạng, Secret;
2. đăng ký hợp đồng sự kiện, vì service không tự đăng ký (ADR-0020);
3. migration, chạy từ đúng image sắp triển khai;
4. thay pod.

Bước nào hỏng thì dừng ở đó: pod đang chạy giữ nguyên. Chạy lại bao nhiêu lần cũng được.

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
from cluster import NAMESPACE, NODE, ClusterError, kubectl

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("policy-service", "payment-service", "api-gateway", "ai-intelligent-service")
MIGRATIONS = "app.kubernetes.io/component=migration"
MIGRATION_TIMEOUT_S = 180
ROLLOUT_TIMEOUT_S = 300


def read_env(text: str) -> dict[str, str]:
    """Đọc file .env như Compose đọc: hai bên lệch nhau thì service báo sai mật khẩu mà không rõ vì sao."""
    env = {}
    for line in text.splitlines():
        if not line.strip() or line.lstrip().startswith("#") or "=" not in line:
            continue
        name, value = line.split("=", 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        else:
            value = re.sub(r"(^|\s+)#.*$", "", value)
        env[name.strip()] = value
    return env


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
        raise ClusterError(f"Không biết tag của image {left[0]}")
    return manifest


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


def migrate(tags: dict[str, str]) -> None:
    kubectl(
        "-n", NAMESPACE, "delete", "job", "-l", MIGRATIONS, "--ignore-not-found"
    )  # Job không sửa được, phải tạo lại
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
    kubectl("apply", "-f", "-", stdin=with_tags(kubectl("kustomize", str(ROOT / "infra/k8s/overlays" / overlay)), tags))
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
        made = secrets(read_env(args.env_file.read_text(encoding="utf-8-sig")))
        kubectl("apply", "-k", str(ROOT / "infra/k8s/platform"))
        cluster.apply(*made)
        cluster.connect_infra()

    def register() -> None:
        cluster.run(sys.executable, str(ROOT / "contracts/register.py"), "--registry", args.registry)

    try:
        tags = step("Nạp image", load_images)
        step("Hạ tầng và Secret", prepare)
        step("Đăng ký schema", register)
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
