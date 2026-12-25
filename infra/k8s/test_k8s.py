"""Test phần không cần cụm của các script Kubernetes. Chạy: `python -m unittest discover -s infra/k8s`."""

import re
import subprocess
import unittest
from pathlib import Path
from unittest import mock

import cluster
import deploy

ROOT = Path(__file__).resolve().parents[2]
KEYCLOAK = {
    "metadata": {"name": "keycloak", "labels": {"insurbank.dev/external": "true"}},
    "spec": {"ports": [{"name": "http", "port": 9000, "targetPort": 8080, "protocol": "TCP"}]},
}


class EndpointSliceTest(unittest.TestCase):
    def test_points_the_service_at_the_container_port(self) -> None:
        piece = cluster.endpoint_slice(KEYCLOAK, "172.30.0.5")

        self.assertEqual(piece["apiVersion"], "discovery.k8s.io/v1")
        self.assertEqual(piece["metadata"]["labels"]["kubernetes.io/service-name"], "keycloak")
        self.assertEqual(piece["metadata"]["namespace"], "insurbank")
        self.assertEqual(piece["addressType"], "IPv4")
        # Tên cổng phải trùng tên trong Service, còn số là cổng của container chứ không phải của Service
        self.assertEqual(piece["ports"], [{"name": "http", "port": 8080, "protocol": "TCP"}])
        self.assertEqual(piece["endpoints"], [{"addresses": ["172.30.0.5"]}])


class KubectlTest(unittest.TestCase):
    def test_always_names_the_cluster(self) -> None:
        """Máy có thể đang trỏ sang một cụm khác: script không bao giờ dùng context mặc định."""
        done = subprocess.CompletedProcess([], 0, stdout="pod/a\n", stderr="")
        with mock.patch.object(cluster.subprocess, "run", return_value=done) as run:
            out = cluster.kubectl("get", "pods")

        self.assertEqual(run.call_args.args[0][:3], ("kubectl", "--context", "k3d-insurbank"))
        self.assertEqual(out, "pod/a\n")

    def test_reports_what_kubectl_said(self) -> None:
        failed = subprocess.CompletedProcess([], 1, stdout="", stderr='namespaces "insurbank" not found\n')
        with mock.patch.object(cluster.subprocess, "run", return_value=failed):
            with self.assertRaisesRegex(cluster.ClusterError, "not found"):
                cluster.kubectl("get", "pods")


class ImageUserTest(unittest.TestCase):
    def test_every_service_image_runs_as_a_numeric_user(self) -> None:
        """Kubernetes không biết `USER app` có phải root không, nên từ chối chạy khi pod đặt runAsNonRoot."""
        dockerfiles = sorted(ROOT.glob("services/*/Dockerfile"))
        self.assertEqual(len(dockerfiles), 4)
        for dockerfile in dockerfiles:
            with self.subTest(service=dockerfile.parent.name):
                users = re.findall(r"^USER\s+(\S+)", dockerfile.read_text(encoding="utf-8"), re.MULTILINE)
                self.assertRegex(users[-1], r"^[1-9]\d*$")


class ReadEnvTest(unittest.TestCase):
    def test_reads_windows_line_endings_and_values_with_equals_signs(self) -> None:
        text = '# ghi chú\r\n\r\nREDIS_PASSWORD=a=b=\r\nQUOTED="x y"\r\nNOTE=v   # giải thích\r\nEMPTY=\r\n'

        self.assertEqual(deploy.read_env(text), {"REDIS_PASSWORD": "a=b=", "QUOTED": "x y", "NOTE": "v", "EMPTY": ""})


class SecretsTest(unittest.TestCase):
    ENV = {
        "POLICY_DB_PASSWORD": "p-policy",
        "PAYMENT_DB_PASSWORD": "p-payment",
        "AI_DB_PASSWORD": "p@ss/word",
        "REDIS_PASSWORD": "p-redis",
        "GATEWAY_CLIENT_SECRET": "s-gateway",
        "POLICY_SERVICE_CLIENT_SECRET": "s-policy",
    }

    def test_gives_each_service_only_what_it_needs(self) -> None:
        made = {s["metadata"]["name"]: s["stringData"] for s in deploy.secrets(self.ENV)}

        self.assertEqual(sorted(made), sorted(deploy.SERVICES))
        self.assertEqual(
            made["payment-service"],
            {"DB_USER": "payment_app", "PAYMENT_DB_PASSWORD": "p-payment", "REDIS_PASSWORD": "p-redis"},
        )
        self.assertEqual(
            made["policy-service"],
            {"DB_USER": "policy_app", "DB_PASSWORD": "p-policy", "POLICY_SERVICE_CLIENT_SECRET": "s-policy"},
        )
        self.assertEqual(made["api-gateway"], {"REDIS_PASSWORD": "p-redis", "GATEWAY_CLIENT_SECRET": "s-gateway"})
        # Mật khẩu nằm trong URL nên ký tự đặc biệt phải được mã hóa
        self.assertEqual(
            made["ai-intelligent-service"],
            {"DATABASE_URL": "postgresql+asyncpg://ai_app:p%40ss%2Fword@ai-db:5432/ai_db"},
        )

    def test_names_the_missing_variable_without_leaking_the_others(self) -> None:
        env = {**self.ENV, "REDIS_PASSWORD": ""}
        with self.assertRaises(cluster.ClusterError) as caught:
            deploy.secrets(env)

        self.assertIn("REDIS_PASSWORD", str(caught.exception))
        for value in filter(None, env.values()):
            self.assertNotIn(value, str(caught.exception))


class ServiceAddressTest(unittest.TestCase):
    # AI chưa đọc hai biến Kafka; cụm cố ý không có Ollama (base/ai-intelligent-service.yaml)
    NOT_USED = {"KAFKA_BOOTSTRAP_SERVERS", "SCHEMA_REGISTRY_URL", "OLLAMA_BASE_URL"}

    def test_no_service_falls_back_to_localhost(self) -> None:
        """Quên một địa chỉ thì pod lặng lẽ gọi vào chính nó: vẫn báo sẵn sàng, chỉ hỏng khi có người dùng."""
        made = {s["metadata"]["name"]: s["stringData"] for s in deploy.secrets(SecretsTest.ENV)}
        for service in deploy.SERVICES:
            source = ROOT / "services" / service / "src"
            if service == "ai-intelligent-service":
                config = (source / "insurbank_ai/core/config.py").read_text(encoding="utf-8")
                wanted = {name.upper() for name in re.findall(r"^    (\w+): str = .*localhost", config, re.MULTILINE)}
                wanted -= self.NOT_USED
            else:
                config = (source / "main/resources/application.yml").read_text(encoding="utf-8")
                wanted = set(re.findall(r"\$\{(\w+):[^}]*localhost", config))
            manifest = (ROOT / "infra/k8s/base" / f"{service}.yaml").read_text(encoding="utf-8")
            given = set(re.findall(r"- name: ([A-Z_]+)$", manifest, re.MULTILINE)) | set(made[service])
            with self.subTest(service=service):
                self.assertTrue(wanted)
                self.assertEqual(wanted - given, set())


class ImageTagTest(unittest.TestCase):
    MANIFEST = "image: insurbank/policy-service:unset\nimage: insurbank/api-gateway:unset\n"

    def test_pins_every_image_to_its_content(self) -> None:
        pinned = deploy.with_tags(self.MANIFEST, {"policy-service": "aaa", "api-gateway": "bbb"})

        self.assertEqual(pinned, "image: insurbank/policy-service:aaa\nimage: insurbank/api-gateway:bbb\n")

    def test_refuses_a_manifest_with_an_unknown_image(self) -> None:
        with self.assertRaisesRegex(cluster.ClusterError, "insurbank/api-gateway:unset"):
            deploy.with_tags(self.MANIFEST, {"policy-service": "aaa"})


class JobStateTest(unittest.TestCase):
    def test_reads_the_conditions_kubernetes_sets(self) -> None:
        def job(*conditions: tuple[str, str]) -> dict:
            return {"status": {"conditions": [{"type": t, "status": s} for t, s in conditions]}}

        self.assertEqual(deploy.job_state({"status": {}}), "running")
        self.assertEqual(deploy.job_state(job(("SuccessCriteriaMet", "True"), ("Complete", "True"))), "complete")
        self.assertEqual(deploy.job_state(job(("FailureTarget", "True"))), "running")
        self.assertEqual(deploy.job_state(job(("FailureTarget", "True"), ("Failed", "True"))), "failed")


if __name__ == "__main__":
    unittest.main()
