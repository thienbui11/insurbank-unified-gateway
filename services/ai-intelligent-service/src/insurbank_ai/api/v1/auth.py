"""Xác thực JWT (resource server), giống Payment Service: service tự kiểm token, không tin Gateway.

- Khóa lấy từ JWKS của issuer, địa chỉ JWKS đọc từ `{JWT_ISSUER_URI}/.well-known/openid-configuration`.
  JWKS được cache; gặp `kid` lạ (issuer xoay khóa) thì tải lại, tối đa một lần mỗi phút để token
  bịa `kid` không biến service thành máy bắn request vào IdP.
- Kiểm chữ ký, `iss`, `exp` (bắt buộc có `exp`, `iss`, `sub`). Không kiểm `aud`, như Payment.
- Chỉ nhận thuật toán bất đối xứng, và phải khớp khóa trong JWKS: chặn kiểu tấn công `alg=none`
  hoặc dùng khóa công khai làm bí mật HMAC.
- Chủ sở hữu: `client_id = azp or sub`, `subject = sub` (thiết kế 5.8). Không bao giờ đọc danh tính
  từ header do client tự khai.
- Mọi lỗi xác thực trả cùng một 401 chung chung; lý do cụ thể chỉ ghi log (loại lỗi, không ghi token).
"""

import asyncio
import logging
import time
from collections.abc import Callable
from typing import Annotated, Final

import httpx
import jwt
from fastapi import Depends, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from insurbank_ai.api.v1.problems import ProblemError
from insurbank_ai.application.ports.ocr_jobs import Owner

logger = logging.getLogger(__name__)

ALLOWED_ALGORITHMS: Final = frozenset(
    {"RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384"}
)
_MAX_OWNER_LENGTH: Final = 255
"""Khớp `VARCHAR(255)` của `client_id` / `subject` trong `ocr_job`."""

_bearer = HTTPBearer(auto_error=False, description="Access token JWT do issuer `JWT_ISSUER_URI` cấp")


class AuthenticationFailed(Exception):  # noqa: N818 - lỗi nội bộ, đổi thành problem 401 ở biên
    """Lý do (chỉ để log) khi token không dùng được."""


class JwksKeySource:
    """Tải và cache JWKS của issuer qua OIDC discovery.

    - Mọi lần tải nằm trong một `asyncio.Lock`. Request thấy cache cũ hoặc `kid` lạ luôn vào khóa rồi
      kiểm lại: nếu request khác vừa tải xong thì dùng luôn kết quả đó, IdP chỉ bị gọi một lần (cả lúc
      khởi động lạnh có nhiều request đồng thời).
    - `_fetched_at` chỉ ghi khi tải **thành công**; `_last_attempt_at` ghi mỗi lần thử và giới hạn số
      lần gọi IdP ở mức một lần mỗi `min_refresh_seconds` (chống token bịa `kid`, và không dồn dập khi
      IdP sập).
    - Tải lại thất bại thì giữ khóa cũ: token có `kid` đã cache vẫn được chấp nhận; chỉ `kid` thật sự
      không biết mới bị từ chối.
    """

    def __init__(
        self,
        issuer: str,
        http: httpx.AsyncClient,
        *,
        ttl_seconds: float = 3600,
        min_refresh_seconds: float = 60,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        self._issuer = issuer
        self._http = http
        self._ttl = ttl_seconds
        self._min_refresh = min_refresh_seconds
        self._monotonic = monotonic
        self._lock = asyncio.Lock()
        self._keys: dict[str, jwt.PyJWK] = {}
        self._fetched_at: float | None = None
        self._last_attempt_at: float | None = None

    async def key(self, kid: str | None) -> jwt.PyJWK:
        if self._stale() or not self._knows(kid):
            async with self._lock:
                # Kiểm lại trong khóa: request đi trước có thể vừa tải xong (hoặc vừa thử và thất bại).
                if (self._stale() or not self._knows(kid)) and self._attempt_allowed():
                    await self._refresh()
        if kid is None and len(self._keys) == 1:
            return next(iter(self._keys.values()))
        if kid is None or kid not in self._keys:
            raise AuthenticationFailed("kid không có trong JWKS")
        return self._keys[kid]

    def _knows(self, kid: str | None) -> bool:
        return kid in self._keys if kid is not None else len(self._keys) == 1

    def _stale(self) -> bool:
        return self._fetched_at is None or self._monotonic() - self._fetched_at >= self._ttl

    def _attempt_allowed(self) -> bool:
        return self._last_attempt_at is None or self._monotonic() - self._last_attempt_at >= self._min_refresh

    async def _refresh(self) -> None:
        """Tải JWKS; lỗi chỉ ghi log và giữ nguyên khóa đang cache (không ném)."""
        self._last_attempt_at = self._monotonic()
        try:
            discovery = await self._get_json(self._issuer.rstrip("/") + "/.well-known/openid-configuration")
            if discovery.get("issuer") != self._issuer:
                raise ValueError("issuer trong discovery khác cấu hình")
            jwks_uri = discovery.get("jwks_uri")
            if not isinstance(jwks_uri, str):
                raise ValueError("discovery không có jwks_uri")
            key_set = jwt.PyJWKSet.from_dict(await self._get_json(jwks_uri))
        except (httpx.HTTPError, ValueError, jwt.PyJWTError) as exc:
            logger.warning(
                "Không tải được JWKS của issuer (%s), dùng %d khóa đang cache",
                type(exc).__name__,
                len(self._keys),
            )
            return
        self._keys = {k.key_id: k for k in key_set.keys if k.key_id is not None}
        self._fetched_at = self._monotonic()

    async def _get_json(self, url: str) -> dict[str, object]:
        response = await self._http.get(url)
        response.raise_for_status()
        data = response.json()
        if not isinstance(data, dict):
            raise ValueError("JSON không phải object")
        return data


class JwtVerifier:
    def __init__(self, issuer: str, keys: JwksKeySource) -> None:
        self._issuer = issuer
        self._keys = keys

    async def owner(self, token: str) -> Owner:
        """Owner của token hợp lệ; token không dùng được thì `AuthenticationFailed`."""
        try:
            kid = jwt.get_unverified_header(token).get("kid")
            key = await self._keys.key(kid if isinstance(kid, str) else None)
            if key.algorithm_name not in ALLOWED_ALGORITHMS:
                raise AuthenticationFailed("thuật toán của khóa không được phép")
            claims = jwt.decode(
                token,
                key,
                algorithms=[key.algorithm_name],
                issuer=self._issuer,
                options={"require": ["exp", "iss", "sub"], "verify_aud": False},
            )
        except jwt.PyJWTError as exc:
            raise AuthenticationFailed(type(exc).__name__) from exc
        subject = claims.get("sub")
        azp = claims.get("azp")
        if not isinstance(subject, str) or not _fits_column(subject):
            raise AuthenticationFailed("sub rỗng hoặc quá dài")
        client_id = azp if isinstance(azp, str) and azp else subject
        if not _fits_column(client_id):
            raise AuthenticationFailed("azp quá dài")
        return Owner(client_id=client_id, subject=subject)


def _fits_column(value: str) -> bool:
    return 0 < len(value) <= _MAX_OWNER_LENGTH


def get_jwt_verifier(request: Request) -> JwtVerifier:
    """Verifier dựng trong lifespan; test thay bằng `dependency_overrides`."""
    verifier: JwtVerifier = request.app.state.jwt_verifier
    return verifier


def unauthorized() -> ProblemError:
    return ProblemError(
        401,
        "UNAUTHORIZED",
        "Chưa xác thực",
        "Thiếu access token hoặc token không hợp lệ",
        headers={"WWW-Authenticate": "Bearer"},
    )


async def current_owner(
    credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(_bearer)],
    verifier: Annotated[JwtVerifier, Depends(get_jwt_verifier)],
) -> Owner:
    if credentials is None:
        raise unauthorized()
    try:
        return await verifier.owner(credentials.credentials)
    except AuthenticationFailed as exc:
        logger.info("Từ chối access token: %s", exc)
        raise unauthorized() from None
