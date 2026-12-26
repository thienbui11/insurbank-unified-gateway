"""Nói chuyện với cụm k3d và hạ tầng Compose đi kèm: phần dùng chung của deploy.py, check.py và scenarios.py.

Chỉ dùng thư viện chuẩn để CI và máy local không phải cài gì.
"""

import json
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NAMESPACE = "insurbank"
CONTEXT = "k3d-insurbank"
NODE = "k3d-insurbank-server-0"
PROJECT = "insurbank-k8s"  # project Compose của hạ tầng, tách khỏi `make infra-up`
NETWORK = f"{PROJECT}_default"
# Lỗi của kubectl khi kết nối còn chưa bắt tay xong, tức lệnh chắc chắn chưa tới cụm
NOT_REACHED = "TLS handshake timeout"
CONNECT_ATTEMPTS = 5


class ClusterError(RuntimeError):
    """Một lệnh thất bại; thông báo là những gì lệnh đó in ra."""


def run(*command: str, stdin: str | None = None) -> str:
    # encoding ghi rõ: mặc định trên Windows là cp1252, log tiếng Việt sẽ làm hỏng cả lệnh
    done = subprocess.run(command, input=stdin, capture_output=True, encoding="utf-8", errors="replace", check=False)
    if done.returncode != 0:
        raise ClusterError(done.stderr.strip() or done.stdout.strip() or f"{command[0]} thoát mã {done.returncode}")
    return done.stdout


def kubectl(*args: str, stdin: str | None = None) -> str:
    """Luôn gọi đích danh cụm k3d: máy có thể đang trỏ `kubectl` sang một cụm khác.

    Vài JVM cùng khởi động là chiếm hết CPU của node, kết nối mới bị bỏ sau 10 giây. Chỉ chạy lại khi lệnh chưa tới cụm:
    các lỗi khác có thể xảy ra sau khi cụm đã làm theo lệnh.
    """
    for _ in range(CONNECT_ATTEMPTS - 1):
        try:
            return run("kubectl", "--context", CONTEXT, *args, stdin=stdin)
        except ClusterError as e:
            if NOT_REACHED not in str(e):
                raise
            time.sleep(1)
    return run("kubectl", "--context", CONTEXT, *args, stdin=stdin)


def apply(*resources: dict) -> None:
    """Áp ở phía server: kiểu cũ chép cả nội dung, gồm mật khẩu, vào annotation mà `kubectl describe` in ra."""
    kubectl(
        "apply",
        "--server-side",
        "-f",
        "-",
        stdin=json.dumps({"apiVersion": "v1", "kind": "List", "items": list(resources)}),
    )


def compose(env_file: Path, *args: str) -> str:
    """Compose của hạ tầng cụm, cùng file và project với K8S_INFRA trong Makefile."""
    files = [ROOT / "infra/docker" / name for name in ("docker-compose.yml", "docker-compose.k8s.yml")]
    chosen = [part for file in files for part in ("-f", str(file))]
    return run("docker", "compose", "-p", PROJECT, *chosen, "--env-file", str(env_file), *args)


def read_env(env_file: Path) -> dict[str, str]:
    """Để chính Compose đọc file env. Nó đã đặt mật khẩu cho các DB; tự đọc theo cách khác (dấu nháy, `$`, ghi chú cuối
    dòng) thì service báo sai mật khẩu mà không rõ vì sao."""
    lines = compose(env_file, "config", "--environment").splitlines()
    return dict(line.split("=", 1) for line in lines if "=" in line)


def container(service: str) -> str:
    """Tên container mà Compose đặt cho một thành phần hạ tầng."""
    return f"{PROJECT}-{service}-1"


def psql(db: str, sql: str) -> list[list[str]]:
    """Chạy SQL trong container của DB, trả từng dòng đã tách cột. `db` là tên service, VD `payment-db`."""
    out = run(
        "docker", "exec", "-i", container(db), "sh", "-c",
        'exec psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -qAt -F "\t" -v ON_ERROR_STOP=1 -f -',
        stdin=sql,
    )  # fmt: skip
    return [line.split("\t") for line in out.splitlines()]


def endpoint_slice(service: dict, ip: str) -> dict:
    """Trỏ một Service không selector tới container ở ngoài cụm."""
    name = service["metadata"]["name"]
    return {
        "apiVersion": "discovery.k8s.io/v1",
        "kind": "EndpointSlice",
        "metadata": {
            "name": f"{name}-external",
            "namespace": NAMESPACE,
            "labels": {"kubernetes.io/service-name": name},
        },
        "addressType": "IPv4",
        "ports": [
            {"name": p["name"], "port": p["targetPort"], "protocol": p["protocol"]} for p in service["spec"]["ports"]
        ],
        "endpoints": [{"addresses": [ip]}],
    }


def connect_infra() -> None:
    """Ghi IP hiện tại của từng container vào cụm. Container khởi động lại có thể đổi IP, nên lần triển khai nào cũng
    đọc lại."""
    services = json.loads(kubectl("-n", NAMESPACE, "get", "service", "-l", "insurbank.dev/external=true", "-o", "json"))
    slices = []
    for service in services["items"]:
        name = service["metadata"]["name"]
        networks = json.loads(run("docker", "inspect", "-f", "{{json .NetworkSettings.Networks}}", container(name)))
        ip = networks.get(NETWORK, {}).get("IPAddress")
        if not ip:
            raise ClusterError(
                f"Container {container(name)} không chạy trong mạng {NETWORK}. Chạy `make k8s-up` trước."
            )
        slices.append(endpoint_slice(service, ip))
    apply(*slices)


def use_utf8() -> None:
    """Console Windows mặc định cp1252, in tiếng Việt sẽ văng lỗi."""
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8", line_buffering=True)
