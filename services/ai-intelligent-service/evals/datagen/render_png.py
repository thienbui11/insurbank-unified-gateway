"""HTML → PNG bằng Playwright Chromium. Module duy nhất của bộ sinh được import `playwright`.

Viewport A4 cố định (794 × 1123 CSS px ở 96 dpi), `device_scale_factor` 1,5 (khoảng 144 dpi): đủ nét
cho Vision LLM mà file không quá nặng. Mở một trình duyệt cho cả lần build.
"""

from pathlib import Path
from types import TracebackType
from typing import Final, Self

from playwright.sync_api import Browser, Playwright, ViewportSize, sync_playwright

VIEWPORT: Final[ViewportSize] = {"width": 794, "height": 1123}
DEVICE_SCALE_FACTOR: Final = 1.5


class PngRenderer:
    def __enter__(self) -> Self:
        self._playwright: Playwright = sync_playwright().start()
        self._browser: Browser = self._playwright.chromium.launch()
        self._page = self._browser.new_page(viewport=VIEWPORT, device_scale_factor=DEVICE_SCALE_FACTOR)
        return self

    def __exit__(
        self,
        exc_type: type[BaseException] | None,
        exc: BaseException | None,
        traceback: TracebackType | None,
    ) -> None:
        self._browser.close()
        self._playwright.stop()

    def render(self, html_path: Path) -> bytes:
        """Mở file HTML (font nạp theo đường dẫn tương đối), chờ font xong rồi chụp cả trang."""
        self._page.goto(html_path.resolve().as_uri())
        self._page.evaluate("() => document.fonts.ready.then(() => true)")
        return self._page.screenshot(full_page=True, type="png")
