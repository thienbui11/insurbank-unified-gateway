"""Xác thực JWT với khóa RSA sinh trong test và issuer giả (discovery + JWKS qua `httpx.MockTransport`)."""

import asyncio
import logging
import time
from typing import Any
from uuid import uuid4

import httpx
import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi.testclient import TestClient

from insurbank_ai.api.v1.auth import AuthenticationFailed, JwksKeySource, JwtVerifier, get_jwt_verifier
from insurbank_ai.api.v1.ocr import get_job_repository
from insurbank_ai.application.ports.ocr_jobs import Owner
from insurbank_ai.core.config import Settings
from insurbank_ai.main import create_app
from tests.unit.api.test_ocr_api import InMemoryJobs

ISSUER = "http://idp.test/realms/insurbank"
_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
_OTHER_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)


class FakeIssuer:
    def __init__(self) -> None:
        jwk = jwt.algorithms.RSAAlgorithm.to_jwk(_KEY.public_key(), as_dict=True)
        self.jwks = {"keys": [{**jwk, "kid": "k1", "alg": "RS256", "use": "sig"}]}
        self.requests: list[str] = []

    def handler(self, request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        self.requests.append(url)
        if url == f"{ISSUER}/.well-known/openid-configuration":
            return httpx.Response(200, json={"issuer": ISSUER, "jwks_uri": f"{ISSUER}/certs"})
        if url == f"{ISSUER}/certs":
            return httpx.Response(200, json=self.jwks)
        return httpx.Response(404)

    def verifier(self) -> JwtVerifier:
        client = httpx.AsyncClient(transport=httpx.MockTransport(self.handler))
        return JwtVerifier(ISSUER, JwksKeySource(ISSUER, client))


def _token(key: Any = _KEY, kid: str = "k1", **overrides: Any) -> str:
    claims: dict[str, Any] = {
        "iss": ISSUER,
        "sub": "user-42",
        "azp": "claim-service",
        "exp": int(time.time()) + 300,
        "aud": "account",
    }
    claims.update(overrides)
    claims = {k: v for k, v in claims.items() if v is not None}
    return jwt.encode(claims, key, algorithm="RS256", headers={"kid": kid})


def _client(issuer: FakeIssuer) -> TestClient:
    app = create_app(Settings())
    verifier = issuer.verifier()
    app.dependency_overrides[get_jwt_verifier] = lambda: verifier
    app.dependency_overrides[get_job_repository] = InMemoryJobs
    return TestClient(app)


def _get_job(client: TestClient, token: str | None) -> httpx.Response:
    headers = {} if token is None else {"Authorization": f"Bearer {token}"}
    return client.get(f"/v1/ocr/jobs/{uuid4()}", headers=headers)


def test_valid_token_passes_auth() -> None:
    # Qua được xác thực thì tới bước tra job: job không có → 404, không phải 401.
    assert _get_job(_client(FakeIssuer()), _token()).status_code == 404


@pytest.mark.parametrize(
    "token",
    [
        None,
        "not-a-jwt",
        _token(key=_OTHER_KEY),  # chữ ký bằng khóa khác, cùng kid
        _token(kid="unknown"),
        _token(exp=int(time.time()) - 60),
        _token(exp=None),
        _token(sub=None),
        jwt.encode({"iss": ISSUER, "sub": "x", "exp": int(time.time()) + 300}, None, algorithm="none"),
    ],
    ids=["missing", "garbage", "bad-signature", "unknown-kid", "expired", "no-exp", "no-sub", "alg-none"],
)
def test_missing_or_bad_token_is_401(token: str | None) -> None:
    response = _get_job(_client(FakeIssuer()), token)

    assert response.status_code == 401
    assert response.headers["content-type"].startswith("application/problem+json")
    assert response.headers["WWW-Authenticate"] == "Bearer"
    assert response.json()["type"] == "https://insurbank.dev/problems/unauthorized"


def test_wrong_issuer_is_401() -> None:
    response = _get_job(_client(FakeIssuer()), _token(iss="http://evil.test/realms/insurbank"))

    assert response.status_code == 401
    assert response.json()["type"] == "https://insurbank.dev/problems/unauthorized"


def test_owner_from_azp_and_sub() -> None:
    verifier = FakeIssuer().verifier()

    with_azp = asyncio.run(verifier.owner(_token(azp="claim-service", sub="user-42")))
    without_azp = asyncio.run(verifier.owner(_token(azp=None, sub="svc-account")))

    assert with_azp == Owner(client_id="claim-service", subject="user-42")
    assert without_azp == Owner(client_id="svc-account", subject="svc-account")


def test_jwks_is_cached_between_requests() -> None:
    issuer = FakeIssuer()
    client = _client(issuer)

    for _ in range(3):
        assert _get_job(client, _token()).status_code == 404

    assert issuer.requests.count(f"{ISSUER}/certs") == 1


def test_issuer_unreachable_is_401_not_500() -> None:
    issuer = FakeIssuer()
    issuer.handler = lambda request: httpx.Response(503)  # type: ignore[method-assign]

    assert _get_job(_client(issuer), _token()).status_code == 401


def test_discovery_with_other_issuer_is_rejected() -> None:
    issuer = FakeIssuer()

    def lying(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"issuer": "http://evil.test", "jwks_uri": f"{ISSUER}/certs"})

    issuer.handler = lying  # type: ignore[method-assign]

    assert _get_job(_client(issuer), _token()).status_code == 401


class _Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


class _RotatingIssuer:
    """Issuer có thể đổi bộ khóa, chậm tùy chỉnh, hoặc sập (503); đếm số lần tải JWKS."""

    def __init__(self, delay: float = 0.0) -> None:
        self.delay = delay
        self.down = False
        self.jwks_fetches = 0
        self.publish(_KEY, "k1")

    def publish(self, key: Any, kid: str) -> None:
        jwk = jwt.algorithms.RSAAlgorithm.to_jwk(key.public_key(), as_dict=True)
        self.jwks = {"keys": [{**jwk, "kid": kid, "alg": "RS256"}]}

    async def handler(self, request: httpx.Request) -> httpx.Response:
        await asyncio.sleep(self.delay)
        if self.down:
            return httpx.Response(503)
        if str(request.url).endswith("/.well-known/openid-configuration"):
            return httpx.Response(200, json={"issuer": ISSUER, "jwks_uri": f"{ISSUER}/certs"})
        self.jwks_fetches += 1
        return httpx.Response(200, json=self.jwks)

    def verifier(self, clock: _Clock) -> JwtVerifier:
        client = httpx.AsyncClient(transport=httpx.MockTransport(self.handler))
        return JwtVerifier(ISSUER, JwksKeySource(ISSUER, client, monotonic=clock))


async def test_concurrent_cold_requests_all_succeed_and_fetch_jwks_once() -> None:
    issuer = _RotatingIssuer(delay=0.2)
    verifier = issuer.verifier(_Clock())
    token = _token()

    owners = await asyncio.gather(*(verifier.owner(token) for _ in range(3)), return_exceptions=True)

    assert owners == [Owner(client_id="claim-service", subject="user-42")] * 3
    assert issuer.jwks_fetches == 1


async def test_failed_ttl_refresh_keeps_cached_keys(caplog: pytest.LogCaptureFixture) -> None:
    issuer, clock = _RotatingIssuer(), _Clock()
    verifier = issuer.verifier(clock)
    token = _token()
    assert await verifier.owner(token)

    clock.now += 3600  # cache hết hạn TTL
    issuer.down = True
    with caplog.at_level(logging.WARNING):
        owner = await verifier.owner(token)

    assert owner.subject == "user-42"
    assert "JWKS" in caplog.text
    assert token not in caplog.text


async def test_new_kid_after_rotation_is_accepted_once_refreshed() -> None:
    issuer, clock = _RotatingIssuer(), _Clock()
    verifier = issuer.verifier(clock)
    assert await verifier.owner(_token())

    issuer.publish(_OTHER_KEY, "k2")
    clock.now += 61  # qua ngưỡng chống dồn dập
    owner = await verifier.owner(_token(key=_OTHER_KEY, kid="k2"))

    assert owner.subject == "user-42"
    assert issuer.jwks_fetches == 2


async def test_unknown_kid_refresh_is_throttled_to_once_per_minute() -> None:
    issuer, clock = _RotatingIssuer(), _Clock()
    verifier = issuer.verifier(clock)
    assert await verifier.owner(_token())
    bogus = _token(kid="bogus")

    for _ in range(5):
        clock.now += 10
        with pytest.raises(AuthenticationFailed):
            await verifier.owner(bogus)
    # 50 s sau lần tải đầu: chưa được tải lại; 70 s: tải lại đúng một lần.
    assert issuer.jwks_fetches == 1
    clock.now += 20
    with pytest.raises(AuthenticationFailed):
        await verifier.owner(bogus)
    assert issuer.jwks_fetches == 2
