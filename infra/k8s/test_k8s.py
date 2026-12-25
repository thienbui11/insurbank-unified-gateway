"""Test phần không cần cụm của các script Kubernetes. Chạy: `python -m unittest discover -s infra/k8s`."""

import subprocess
import unittest
from unittest import mock

import cluster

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
        failed = subprocess.CompletedProcess([], 1, stdout="", stderr="namespaces \"insurbank\" not found\n")
        with mock.patch.object(cluster.subprocess, "run", return_value=failed):
            with self.assertRaisesRegex(cluster.ClusterError, "not found"):
                cluster.kubectl("get", "pods")


if __name__ == "__main__":
    unittest.main()
