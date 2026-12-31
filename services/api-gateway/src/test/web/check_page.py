"""Kiểm trang web bằng Chromium trên hồ sơ mẫu, chụp mọi trạng thái vào target/web-shots/.

Chạy `make web-check`. Không cần Docker, Keycloak hay AI: `preview.mjs` phục vụ trang với đúng CSP của Gateway.
CI không chạy file này (job Gateway không có Playwright); luật hiển thị và luật tĩnh đã có `make web-test`.
"""

import json
import os
import re
import struct
import subprocess
import sys
import time
import urllib.request
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from playwright.sync_api import Browser, Page, expect, sync_playwright

HERE = Path(__file__).resolve().parent
SHOTS = HERE.parents[2] / "target" / "web-shots"
WIDTHS = (320, 390, 768, 901, 1100, 1360, 1920)
PACE_MS = 700  # mỗi bước giả lập của preview.mjs
QUEUE = re.compile(r"/v1/claims\?status=AWAITING_REVIEW$")
REVIEWER = "5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02"
EMPTY_VALUE = re.compile(r"\b(undefined|NaN|null|\[object)\b")

# Trang phải hiện đúng câu mà claimView trả ra cho người duyệt đang đăng nhập
VIEWS = """
import { all } from './fixtures.mjs';
import { claimView, ocrView } from '../../main/resources/static/claim-view.js';
const me = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02';
const out = {};
for (const [name, { claim, ocr, payout }] of Object.entries(all)) {
  const view = claimView({ claim, ocr: ocrView(ocr.status === 410 ? 410 : 200, ocr), payout, canApprove: true, me, now: Date.now() });
  out[name] = { id: claim.claimId, headline: view.headline, steps: view.steps.map((s) => s.value), mode: view.review.mode };
}
console.log(JSON.stringify(out));
"""

# Chữ không đủ tương phản với nền đặc gần nhất (WCAG AA). Nền gradient của <mark> tính là màu vàng nhạt
CONTRAST = """() => {
  const rgb = (c) => (c.match(/[\\d.]+/g) || []).map(Number);
  const lum = ([r, g, b]) => [r, g, b].map((v) => { v /= 255; return v <= .03928 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4; })
    .reduce((s, v, i) => s + v * [.2126, .7152, .0722][i], 0);
  const back = (n) => { for (; n; n = n.parentElement) { if (n.tagName === 'MARK') return [255, 210, 124];
    const c = rgb(getComputedStyle(n).backgroundColor); if (c.length === 3 || c[3] === 1) return c; } return [255, 255, 255]; };
  const bad = [];
  const walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
  while (walk.nextNode()) {
    const node = walk.currentNode.parentElement;
    if (!walk.currentNode.textContent.trim() || !node.checkVisibility() || node.closest('option, :disabled')) continue;
    const style = getComputedStyle(node);
    const [a, b] = [lum(rgb(style.color)), lum(back(node))].sort((x, y) => y - x);
    const size = parseFloat(style.fontSize);
    const need = size >= 24 || (size >= 18.6 && style.fontWeight >= 700) ? 3 : 4.5;
    const ratio = (a + .05) / (b + .05);
    if (ratio < need) bad.push(`${ratio.toFixed(2)} ${walk.currentNode.textContent.trim().slice(0, 40)}`);
  }
  return bad;
}"""

# Tràn ngang, giá trị của hai mốc cạnh nhau chạm nhau, chữ tràn khỏi khung chứa nó
LAYOUT = """() => {
  const bad = [];
  const over = document.documentElement.scrollWidth - innerWidth;
  if (over > 0) bad.push(`tràn ngang ${over}px`);
  const boxes = [...document.querySelectorAll('.steps .value')].map((n) => {
    const r = document.createRange(); r.selectNodeContents(n); return [n.textContent, r.getBoundingClientRect()]; });
  boxes.forEach(([text, r], i) => { const after = boxes[i + 1]?.[1];
    if (after && r.right > after.left - 4 && Math.abs(r.top - after.top) < 4) bad.push(`mốc "${text}" chạm mốc sau`); });
  for (const n of document.querySelectorAll('main *, .hero h1, .hero p')) {
    // .work: ở màn hình hẹp, cột quyết định cố ý kéo ra sát hai mép bằng lề âm
    if (!n.checkVisibility() || !n.childNodes.length || n.closest('select, pre') || n.matches('.work')) continue;
    if (n.scrollWidth > n.clientWidth + 1 && n.clientWidth && getComputedStyle(n).display !== 'inline') bad.push(`chữ tràn khung: ${n.className || n.tagName}`);
  }
  // Trình duyệt cắt chữ trong ô chọn mà không báo tràn, nên phải tự đo; 20px là mũi tên
  const pen = document.createElement('canvas').getContext('2d');
  for (const n of document.querySelectorAll('select')) {
    if (!n.checkVisibility()) continue;
    const s = getComputedStyle(n); pen.font = `${s.fontWeight} ${s.fontSize} ${s.fontFamily}`;
    const room = n.clientWidth - parseFloat(s.paddingLeft) - parseFloat(s.paddingRight) - 20;
    const cut = pen.measureText(n.selectedOptions[0].text).width - room;
    if (cut > 0) bad.push(`ô chọn "${n.selectedOptions[0].text}" bị cắt ${Math.ceil(cut)}px`);
  }
  return bad;
}"""


class Checks:
    def __init__(self) -> None:
        self.failed: list[str] = []
        self.count = 0

    def that(self, name: str, ok: object, detail: object = "") -> None:
        self.count += 1
        if not ok:
            self.failed.append(name)
            print(f"  LỖI  {name}  {detail}")


def png(size: tuple[int, int] = (300, 400)) -> bytes:
    """Ảnh hóa đơn giả: một khung hồng, không có chữ."""

    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    width, height = size
    rows = b"".join(b"\0" + bytes((255, 250, 250)) * width for _ in range(height))
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)) + chunk(
        b"IDAT", zlib.compress(rows)
    ) + chunk(b"IEND", b"")


def image(name: str = "golden-E3.png", data: bytes | None = None) -> dict:
    return {"name": name, "mimeType": "image/png", "buffer": data or png()}


class Site:
    """Mở trang như một người dùng, ghi lại mọi lỗi console và vi phạm CSP."""

    def __init__(self, browser: Browser, url: str, checks: Checks) -> None:
        self.browser, self.url, self.checks = browser, url, checks
        self.broken: list[Page] = []  # trang được cho dữ liệu hỏng, console có lỗi là đúng

    def open(self, where: str = "", user: str = "reviewer", clock: bool = False, **options: object) -> Page:
        """clock: đồng hồ của trang chạy bình thường, nhưng tua nhanh được bằng page.clock."""
        context = self.browser.new_context(**{"viewport": {"width": 1360, "height": 860}, "locale": "vi-VN", **options})
        context.set_default_timeout(5000)
        context.add_cookies([{"name": "preview_user", "value": user, "url": self.url}])
        page = context.new_page()
        if clock:
            page.clock.install()
        page.on("pageerror", lambda error: self.checks.that("trang không ném lỗi", False, error))
        page.on("console", self.console)
        page.goto(f"{self.url}/#{where}")
        return page

    def console(self, message) -> None:
        expected = "Failed to load resource" in message.text or message.page in self.broken  # 403, 410, 503 cố ý của hồ sơ mẫu
        self.checks.that("console không có lỗi", message.type != "error" or expected, message.text)


def every_state(site: Site, views: dict) -> None:
    checks = site.checks
    page = site.open()
    page.evaluate("document.fonts.ready")
    for name, view in views.items():
        page.set_viewport_size({"width": 1360, "height": 860})
        page.evaluate("(id) => { location.hash = id; }", view["id"])
        expect(page.locator("#subject")).to_contain_text(view["id"])
        expect(page.locator("#claim-view")).to_be_visible()
        shown = page.locator("h1").inner_text()
        checks.that(f"{name}: tiêu đề", shown == view["headline"], shown)
        values = page.locator(".steps .value").all_inner_texts()
        checks.that(f"{name}: năm mốc", values == view["steps"], values)
        checks.that(f"{name}: đúng nút", page.locator("#approve").count() == (view["mode"] == "approve")
                    and page.locator("#reject").count() == (view["mode"] in ("approve", "rejectOnly")))
        text = page.locator("body").inner_text()
        checks.that(f"{name}: không lộ giá trị rỗng", not EMPTY_VALUE.search(text))
        if "cộng khớp tổng tiền" in text:
            *parts, total = [int(cell.replace(".", "")) for cell in page.locator("#invoice td:last-child").all_inner_texts()]
            checks.that(f"{name}: các dòng trên hóa đơn cộng đúng bằng tổng", sum(parts) == total, (parts, total))
        low = page.evaluate(CONTRAST)
        checks.that(f"{name}: tương phản", not low, low)
        page.screenshot(path=SHOTS / f"{name}.png", full_page=True)
        for width in WIDTHS:
            page.set_viewport_size({"width": width, "height": 860})
            bad = page.evaluate(LAYOUT)
            checks.that(f"{name} ở {width}px", not bad, bad)
        if name in ("e3Awaiting", "h4Awaiting", "e3"):
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(100)
            page.screenshot(path=SHOTS / f"{name}-390.png", full_page=True)
            tops = page.evaluate("['decision', 'invoice'].map((id) => document.getElementById(id).getBoundingClientRect().top)")
            checks.that(f"{name}: trên điện thoại quyết định nằm trước hóa đơn", tops[0] < tops[1], tops)
    page.context.close()


def typing_survives_polling(site: Site, views: dict) -> None:
    page = site.open(views["e3Awaiting"]["id"])
    page.fill("#review-amount", "900000")
    page.fill("#review-note", "đang gõ dở")
    page.evaluate("document.querySelector('#review-note').setSelectionRange(2, 4)")
    asked = []
    page.on("request", lambda request: asked.append(request.url))
    page.wait_for_timeout(4600)
    state = page.evaluate("""[document.querySelector('#review-amount').value, document.querySelector('#review-note').value,
      document.activeElement.id, document.activeElement.selectionStart, document.activeElement.selectionEnd]""")
    site.checks.that("hỏi API không xóa chữ đang gõ", len(asked) >= 2
                     and state == ["900.000", "đang gõ dở", "review-note", 2, 4], (len(asked), state))
    page.context.close()


def amount_rules(site: Site, views: dict) -> None:
    page = site.open(views["e3Awaiting"]["id"])
    button = page.locator("#approve")
    expect(button).to_have_text("Duyệt chi 960.000 ₫")
    page.fill("#review-amount", "1100000")
    expect(button).to_have_text("Duyệt chi 1.100.000 ₫")
    page.fill("#review-amount", "1300000")
    expect(page.locator("#reject")).to_be_enabled()  # qua giây khóa đầu, không thì nút khóa vì lý do khác
    site.checks.that("quá trần thì không bấm được và có lời giải thích",
                     button.is_disabled() and page.locator("#amount-error").inner_text(), button.inner_text())
    page.screenshot(path=SHOTS / "over-cap.png")
    page.context.close()

    page = site.open(views["h5Awaiting"]["id"])
    expect(page.locator("#reject")).to_be_enabled()
    site.checks.that("AI giữ số tiền thì ô để trống, chưa bấm được",
                     page.locator("#review-amount").input_value() == "" and page.locator("#approve").is_disabled())
    page.context.close()


def submitter_cannot_decide(site: Site, views: dict) -> None:
    page = site.open(views["e3Awaiting"]["id"], user="owner")
    expect(page.locator("#decision")).to_contain_text("Bạn là người nộp")
    site.checks.that("người nộp có quyền duyệt cũng không thấy nút", page.locator("#decision button").count() == 0)
    page.context.close()


def late_answer_is_dropped(site: Site, views: dict) -> None:
    slow, other = views["e3"], views["m4"]
    page = site.open()

    def late(route) -> None:
        time.sleep(0.6)
        route.continue_()

    page.route(re.compile(slow["id"]), late)
    page.evaluate("(id) => { location.hash = id; }", slow["id"])
    page.evaluate("(id) => { location.hash = id; }", other["id"])
    expect(page.locator("h1")).to_have_text(other["headline"])
    page.wait_for_timeout(900)
    text = page.locator("body").inner_text()
    site.checks.that("câu trả lời muộn của hồ sơ trước không hiện ra", "960.000" not in text and slow["headline"] not in text)
    page.context.close()

    # Hồ sơ về kịp, nhưng lệnh chi và nội dung đọc ảnh của nó về sau khi đã sang hồ sơ khác
    page = site.open()
    # Chỉ làm trễ của hồ sơ trước: trễ cả hai thì hồ sơ sau vẽ sau cùng và che mất lỗi
    page.route(re.compile(f"claimId={slow['id']}|{slow['id']}/ocr"), late)
    with page.expect_response(re.compile(slow["id"] + "$")):
        page.evaluate("(id) => { location.hash = id; }", slow["id"])
    page.evaluate("(id) => { location.hash = id; }", other["id"])
    page.wait_for_timeout(1500)
    text = page.locator("body").inner_text()
    site.checks.that("lệnh chi về muộn không hiện dưới hồ sơ khác", other["headline"] in text and "960.000" not in text)
    page.context.close()

    # Phần đầu của câu trả lời lỗi về kịp, phần thân về sau khi đã sang hồ sơ khác
    page = site.open()
    page.evaluate("""(id) => {
      const real = window.fetch;
      window.fetch = (url, options) => !String(url).endsWith(id) ? real(url, options) : Promise.resolve(new Response(new ReadableStream({
        start(body) {
          setTimeout(() => { body.enqueue(new TextEncoder().encode('{"detail":"Lỗi của hồ sơ trước"}')); body.close(); }, 1500);
        },
      }), { status: 503, headers: { 'Content-Type': 'application/problem+json' } }));
      location.hash = id;
    }""", slow["id"])
    page.wait_for_timeout(200)
    page.evaluate("(id) => { location.hash = id; }", other["id"])
    expect(page.locator("h1")).to_have_text(other["headline"])
    page.wait_for_timeout(1700)
    site.checks.that("lỗi về muộn không hiện dưới hồ sơ khác", "Lỗi của hồ sơ trước" not in page.locator("body").inner_text())
    page.context.close()


def silent_service_does_not_block(site: Site, views: dict) -> None:
    """Payment hoặc AI nhận yêu cầu rồi im lặng: kết quả duyệt vẫn phải hiện, và không đoán tiền đã đi hay chưa."""
    page = site.open(views["e3Awaiting"]["id"])
    expect(page.locator("#approve")).to_be_visible()
    page.route("**/disbursements**", lambda route: None)
    page.click("#approve")
    expect(page.locator("h1")).to_have_text("Đã duyệt 960.000 ₫", timeout=9000)
    expect(page.locator("#lead")).to_contain_text("Chưa hỏi được lệnh chi")
    page.context.close()

    page = site.open()
    page.route("**/ocr", lambda route: None)
    page.evaluate("(id) => { location.hash = id; }", views["m4"]["id"])
    expect(page.locator("h1")).to_have_text(views["m4"]["headline"], timeout=9000)
    expect(page.locator("#invoice")).to_contain_text("AI Service chưa trả lời")
    page.context.close()


def broken_claim_leaves_nothing_behind(site: Site, views: dict) -> None:
    """Lỗi giữa lúc vẽ: số tiền và nút duyệt của hồ sơ trước không được nằm dưới tên hồ sơ này."""
    page = site.open(views["e3Awaiting"]["id"])
    site.broken.append(page)
    expect(page.locator("#approve")).to_be_visible()
    page.route("**/disbursements**", lambda route: route.fulfill(json={"items": [{"id": "x", "status": None}]}))
    page.evaluate("(id) => { location.hash = id; }", views["e3Paying"]["id"])
    expect(page.locator("#notice")).to_contain_text("Trang không hiện được hồ sơ này")
    site.checks.that("không còn nút duyệt, số tiền của hồ sơ trước", page.locator("#approve").is_hidden()
                     and page.locator("#claim-view").is_hidden() and page.locator("#journey").is_hidden())
    page.context.close()


def unclear_answer_keeps_the_key(site: Site, views: dict) -> None:
    """Chưa chắc máy chủ đã ghi hay chưa thì lần bấm sau phải dùng lại khóa, không thì thành hồ sơ thứ hai."""
    posts = []

    def press(page: Page, button: str, answer) -> list[str]:
        posts.clear()
        page.route("**/api/policy/v1/claims", answer)
        page.click(button)
        expect(page.locator("#submit-one")).to_be_enabled()
        page.unroute("**/api/policy/v1/claims")
        return sorted(request.headers["idempotency-key"] for request in posts)

    def ready(*images: dict) -> Page:
        page = site.open("nop")
        page.on("request", lambda request: posts.append(request) if request.method == "POST" else None)
        page.set_input_files("#image", list(images))
        return page

    def lose_second(route) -> None:
        lost.append(route)
        route.abort() if len(lost) == 2 else route.continue_()

    lost: list = []
    page = ready(image("a.png"), image("b.png"))
    first = press(page, "#submit-two", lose_second)
    expect(page.locator("#submit-result")).to_contain_text("Mất kết nối")
    expect(page.locator("#submit-result")).to_contain_text("Đã nhận CLM-")
    again = press(page, "#submit-two", lambda route: route.continue_())
    site.checks.that("nộp cặp, mất một câu trả lời: bấm lại dùng đúng hai khóa cũ", len(first) == 2 and first == again, (first, again))
    page.context.close()

    page = ready(image("c.png"))
    first = press(page, "#submit-one", lambda route: route.abort())
    for name, answer in {
        "429 của Gateway": lambda route: route.fulfill(status=429),
        "403 không có thân": lambda route: route.fulfill(status=403),
        "202 đứt giữa chừng": lambda route: route.fulfill(status=202, body='{"claimId": "CLM-'),
    }.items():
        same = press(page, "#submit-one", answer)
        site.checks.that(f"mất mạng rồi gặp {name} vẫn giữ khóa", same == first, (first, same))
    site.checks.that("câu trả lời đứt giữa chừng thì báo mất kết nối, bằng tiếng Việt",
                     "Mất kết nối" in page.locator("#submit-result").inner_text(), page.locator("#submit-result").inner_text())
    site.checks.that("lần cuối vẫn khóa đó", press(page, "#submit-one", lambda route: route.continue_()) == first)
    page.context.close()


def approve_with_keyboard(site: Site, views: dict) -> None:
    checks = site.checks
    page = site.open(views["h5Awaiting"]["id"], viewport={"width": 390, "height": 700})
    posts = []
    page.on("request", lambda request: posts.append(request) if request.method == "POST" else None)
    expect(page.locator("#review-amount")).to_be_visible()

    expect(page.locator("#reject")).to_be_enabled()  # nút khóa trong giây đầu

    # Mất mạng ở lần bấm đầu: gửi lại phải giữ khóa, không thì có thể thành hai quyết định
    page.route("**/review", lambda route: route.abort())
    page.focus("#review-amount")
    page.keyboard.type("50000000")
    page.keyboard.press("Tab")
    page.keyboard.type("Đã đối chiếu sổ cái")
    page.keyboard.press("Tab")
    checks.that("Tab đi từ số tiền, ghi chú tới nút Duyệt", page.evaluate("document.activeElement.id") == "approve")
    page.keyboard.press("Enter")
    expect(page.locator("#review-result")).to_contain_text("Mất kết nối")
    page.unroute("**/review")
    page.focus("#approve")
    page.keyboard.press("Enter")
    expect(page.locator("h1")).to_contain_text("50.000.000", timeout=8000)
    keys = [request.headers.get("idempotency-key") for request in posts]
    checks.that("gửi lại sau khi mất mạng dùng cùng khóa", len(keys) == 2 and keys[0] and keys[0] == keys[1], keys)
    body = json.loads(posts[-1].post_data)
    checks.that("gửi đúng số tiền", body == {
        "decision": "APPROVE", "note": "Đã đối chiếu sổ cái", "approvedAmount": {"amount": "50000000", "currency": "VND"}}, body)
    for _ in range(40):  # không dùng wait_for_function: nó chạy eval trong trang và bị CSP chặn, đúng như mong muốn
        if page.evaluate("scrollY") == 0:
            break
        page.wait_for_timeout(50)
    checks.that("duyệt xong thì cuộn lên đầu trang", page.evaluate("scrollY") == 0)
    checks.that("tiêu điểm về tiêu đề", page.evaluate("document.activeElement.id") == "headline")
    page.context.close()


def money_arrives_then_rests(site: Site, views: dict) -> None:
    page = site.open(views["e3Duplicate"]["id"])
    link = page.locator("#decision a")
    site.checks.that("trùng hóa đơn: có link tới hồ sơ đã được duyệt chi", link.get_attribute("href") == f"#{views['e3']['id']}")
    page.context.close()

    page = site.open(views["e3Awaiting"]["id"])
    page.click("#approve")
    page.wait_for_timeout(500)
    page.screenshot(path=SHOTS / "money-moving.png")
    expect(page.locator(".steps li").nth(4)).to_have_class(re.compile("arrived"), timeout=8000)
    page.wait_for_timeout(5000)
    first = page.locator("#ribbon").screenshot()
    page.wait_for_timeout(400)
    site.checks.that("tiền tới nơi thì dải dừng", first == page.locator("#ribbon").screenshot())
    page.screenshot(path=SHOTS / "money-arrived.png")
    page.context.close()


def reduced_motion(site: Site, views: dict) -> None:
    page = site.open(views["e3Reading"]["id"], reduced_motion="reduce")
    expect(page.locator("#claim-view")).to_be_visible()
    page.wait_for_timeout(300)
    first = page.locator("#ribbon").screenshot()
    page.wait_for_timeout(1000)
    site.checks.that("giảm chuyển động: dải đứng yên", first == page.locator("#ribbon").screenshot())
    page.context.close()


def waiting_is_cheap(site: Site, views: dict) -> None:
    """AI chạy bằng CPU của chính máy này nên trang chờ không được tranh CPU với nó."""
    page = site.open(views["e3Reading"]["id"])
    expect(page.locator("#claim-view")).to_be_visible()
    page.wait_for_timeout(1500)
    session = site.browser.new_browser_cdp_session()

    def cpu() -> float:
        return sum(p["cpuTime"] for p in session.send("SystemInfo.getProcessInfo")["processInfo"])

    before, start = cpu(), time.perf_counter()
    page.wait_for_timeout(5000)
    share = (cpu() - before) / (time.perf_counter() - start)
    print(f"  CPU lúc chờ AI: {share:.1%} một nhân")
    site.checks.that("chờ AI tốn dưới 10% một nhân", share < 0.10, f"{share:.1%}")
    page.context.close()


def focus_is_visible(site: Site, views: dict) -> None:
    for where in ("nop", "duyet", views["e3Awaiting"]["id"]):
        page = site.open(where)
        expect(page.locator("#logout-form")).to_be_visible()
        page.wait_for_timeout(300)
        seen = []
        for _ in range(40):
            page.keyboard.press("Tab")
            name, ok = page.evaluate("""() => { const n = document.activeElement; if (n === document.body) return ['', true];
              const box = n.type === 'file' ? n.closest('label') : n; const s = getComputedStyle(box);
              return [n.id || (n.hash ?? '') + n.textContent, s.outlineStyle !== 'none' && parseFloat(s.outlineWidth) >= 2]; }""")
            if not name or name in seen:
                break
            seen.append(name)
            site.checks.that(f"tiêu điểm nhìn thấy được: {name}", ok)
        site.checks.that(f"{where}: đi hết các nút bằng Tab", len(seen) >= 6, seen)
        page.context.close()


def submit_screen(site: Site, views: dict) -> None:
    checks = site.checks
    page = site.open("nop")
    expect(page.locator("#submit-view")).to_be_visible()
    page.evaluate("document.fonts.ready")
    posts = []
    page.on("request", lambda request: posts.append(request) if request.method == "POST" else None)
    error = page.locator("#submit-result")

    checks.that("ca E3 được điền sẵn", page.evaluate("['policy-id', 'benefit', 'event-date'].map((id) => document.getElementById(id).value)")
                == ["0193f000-0000-7000-8000-000000000108", "OUTPATIENT", "2026-11-12"])
    page.click("#submit-one")
    expect(error).to_contain_text("Chọn ảnh hóa đơn")
    page.set_input_files("#image", [image("a.png", png() + b"\0" * (5 * 1024 * 1024))])
    page.click("#submit-one")
    expect(error).to_contain_text("5 MB")
    page.set_input_files("#image", [image("a.png"), image("b.png")])
    page.click("#submit-one")
    expect(error).to_contain_text("chỉ chọn một ảnh")
    checks.that("hai ảnh thì xem trước cả hai", page.locator("#photo-preview img").count() == 2)
    page.fill("#policy-id", "abc")
    page.set_input_files("#image", [image()])
    page.click("#submit-one")
    expect(error).to_contain_text("Mã hợp đồng")
    checks.that("lỗi trên biểu mẫu thì chưa gửi gì", not posts, len(posts))

    page.select_option("#demo-case", "M4")
    checks.that("đổi ca thì bỏ ảnh đã chọn", page.evaluate("document.getElementById('image').files.length") == 0
                and page.locator("#photo-empty").is_visible())
    checks.that("xe cơ giới mới hỏi về vụ tai nạn", page.locator("#incident").is_visible()
                and page.locator("#event-label").inner_text() == "Ngày tai nạn")
    page.screenshot(path=SHOTS / "submit-motor.png", full_page=True)
    page.select_option("#demo-case", "E3")
    checks.that("ca khác thì ẩn", page.locator("#incident").is_hidden())
    low = page.evaluate(CONTRAST)
    checks.that("màn nộp: tương phản", not low, low)
    for width in WIDTHS:
        page.set_viewport_size({"width": width, "height": 860})
        bad = page.evaluate(LAYOUT)
        checks.that(f"màn nộp ở {width}px", not bad, bad)
        if width == 390:
            page.screenshot(path=SHOTS / "submit-390.png", full_page=True)
    page.set_viewport_size({"width": 1360, "height": 860})

    # Kéo thả vào khung ảnh: ô chọn file phủ kín khung nên trình duyệt tự nhận
    box = page.locator(".photo").bounding_box()
    hit = page.evaluate("([x, y]) => document.elementFromPoint(x, y).id", [box["x"] + box["width"] / 2, box["y"] + 200])
    checks.that("thả ảnh ở đâu trong khung cũng trúng ô chọn file", hit == "image", hit)

    page.set_input_files("#image", [image()])
    page.screenshot(path=SHOTS / "submit.png", full_page=True)
    page.route("**/api/policy/v1/claims", lambda route: route.abort())
    page.click("#submit-one")
    expect(error).to_contain_text("Mất kết nối")
    page.unroute("**/api/policy/v1/claims")
    page.click("#submit-one")
    expect(page.locator("#claim-view")).to_be_visible()
    keys = [request.headers.get("idempotency-key") for request in posts]
    checks.that("nộp lại sau khi mất mạng dùng cùng khóa", len(keys) == 2 and keys[0] and keys[0] == keys[1], keys)
    expect(page.locator("#decision")).to_contain_text("Bạn là người nộp", timeout=8000)

    page.click("#nav-submit")
    expect(page.locator("#recent .status")).to_have_text("Chờ người duyệt")
    page.set_input_files("#image", [image("a.png"), image("b.png")])
    posts.clear()
    page.click("#submit-two")
    expect(page.locator("#subject a")).to_be_visible()
    keys = {request.headers.get("idempotency-key") for request in posts}
    names = [name for sent in page.request.get(f"{site.url}/preview/requests").json()[-2:] for name in sent["files"]]
    checks.that("nộp đồng thời gửi hai ảnh với hai khóa", len(posts) == 2 and len(keys) == 2 and sorted(names) == ["a.png", "b.png"], names)
    pair = page.locator("#subject a").inner_text()
    page.click("#subject a")
    expect(page.locator("#subject")).to_contain_text(f"Hồ sơ {pair}")

    page.evaluate("localStorage.setItem('insurbank.recentClaims', '{hỏng')")
    page.goto(f"{site.url}/#CLM-2026-000000000000")
    expect(page.locator("h1")).to_have_text("Không có hồ sơ này")
    page.reload()
    page.goto(f"{site.url}/#nop")
    expect(page.locator("#recent")).to_contain_text("Chưa có hồ sơ nào")
    page.context.close()


def untrusted_text_stays_text(site: Site, views: dict) -> None:
    page = site.open()
    attack = '<img src=x onerror="document.title=1"><b>đậm</b>'

    def poisoned(route) -> None:
        body = json.loads(route.fetch().text())
        extraction = body["result"]["extraction"]
        extraction.update(free_text_notes=attack, seller_name=attack)
        extraction["line_items"][0]["description"] = attack
        route.fulfill(json=body)

    page.route("**/ocr", poisoned)
    page.evaluate("(id) => { location.hash = id; }", views["e3Awaiting"]["id"])
    expect(page.locator("#invoice")).to_contain_text(attack)
    site.checks.that("chữ trên hóa đơn không thành HTML", page.locator("#invoice img, #invoice b").count() == 0)
    page.context.close()


def bad_address_and_bad_data(site: Site, views: dict) -> None:
    page = site.open("%E0%A4%A")
    expect(page.locator("#submit-view")).to_be_visible()
    expect(page.locator("#notice")).to_contain_text("Mã hồ sơ có dạng")
    page.context.close()

    # Dữ liệu lạ tới mức không vẽ được: phải nói là trang hỏng, đừng đổ cho mạng
    page = site.open()
    site.broken.append(page)
    bad = {"fraudScore": 1, "report": {"fraud": {"signals": 7}}}
    page.route(re.compile(r"/v1/claims/[^/]+$"), lambda route: route.fulfill(json={**route.fetch().json(), "assessment": bad}))
    page.evaluate("(id) => { location.hash = id; }", views["e3"]["id"])
    expect(page.locator("#notice")).to_contain_text("Trang không hiện được hồ sơ này")
    page.context.close()


def submit_does_not_steal_the_screen(site: Site, views: dict) -> None:
    page = site.open("nop")
    page.set_input_files("#image", [image()])

    def slow(route) -> None:
        time.sleep(0.8)
        route.continue_()

    page.route("**/api/policy/v1/claims", slow)
    page.click("#submit-one")
    page.evaluate("(id) => { location.hash = id; }", views["m4"]["id"])
    expect(page.locator("h1")).to_have_text(views["m4"]["headline"])
    page.wait_for_timeout(1500)
    site.checks.that("nộp xong muộn không kéo người dùng khỏi hồ sơ đang xem", views["m4"]["id"] in page.url, page.url)
    page.click("#nav-submit")
    expect(page.locator("#recent a")).to_have_count(1)
    page.context.close()


class FakeQueue:
    """Danh sách chờ duyệt mà phép kiểm tự đổi được, lấy từ câu trả lời thật của máy chủ xem thử."""

    def __init__(self, site: Site) -> None:
        cookie = {"Cookie": "preview_user=reviewer"}
        with urllib.request.urlopen(urllib.request.Request(f"{site.url}/api/policy/v1/claims?status=AWAITING_REVIEW", headers=cookie)) as answer:
            self.items = json.load(answer)["items"]
        self.total: int | None = None
        self.down = False
        self.asked = 0

    def answer(self, route) -> None:
        self.asked += 1
        if self.down:
            route.fulfill(status=503)
            return
        mine = sum(item["submittedBy"] == REVIEWER for item in self.items)
        total = self.total or len(self.items)
        route.fulfill(json={"total": total, "decidable": total - mine, "items": self.items})

    def serve(self, page: Page) -> None:
        page.route(QUEUE, self.answer)


def next_poll(page: Page, seconds: int = 11) -> None:
    with page.expect_response(QUEUE):
        page.clock.fast_forward(seconds * 1000)
    page.wait_for_timeout(100)


def queue_screen(site: Site, views: dict) -> None:
    checks = site.checks
    page = site.open()
    rows = page.locator("#queue li")
    expect(rows.first).to_be_visible()
    count = sum(view["mode"] in ("approve", "rejectOnly") for view in views.values())
    said = (page.locator("h1").inner_text(), page.locator("#nav-queue").inner_text(), rows.count())
    checks.that("đăng nhập xong là ở hàng chờ, ba nơi nói cùng một con số",
                said == (f"{count} hồ sơ chờ bạn duyệt", f"Chờ duyệt ({count})", count), said)
    checks.that("thanh điều hướng chỉ đúng màn đang mở", page.evaluate(
        "[...document.querySelectorAll('nav a[aria-current=page]')].map((a) => a.id)") == ["nav-queue"])
    checks.that("không có hồ sơ tự nộp thì không có nhóm đó", page.locator("#own-title").is_hidden())
    page.locator(f'#queue a[href="#{views["e3Awaiting"]["id"]}"]').click()
    expect(page.locator("h1")).to_have_text(views["e3Awaiting"]["headline"])
    checks.that("mở hồ sơ thì hàng chờ ẩn, tiêu điểm về tiêu đề", page.locator("#queue-view").is_hidden()
                and page.evaluate("document.activeElement.id") == "headline")
    page.click(".brand")
    expect(rows.first).to_be_visible()
    page.click("#nav-submit")
    expect(page.locator("#submit-view")).to_be_visible()
    page.click("#nav-queue")
    expect(rows.first).to_be_visible()
    page.context.close()

    page = site.open("nop")
    expect(page.locator("#nav-queue")).to_have_text(f"Chờ duyệt ({count})")
    checks.that("mở trang nộp trước thì vẫn ở trang nộp", page.locator("#submit-view").is_visible())
    page.context.close()

    # Đủ cả hai nhóm và mọi loại dòng
    queue = FakeQueue(site)
    own = next(item for item in queue.items if item["benefit"] == "MOTOR")
    broken = next(item for item in queue.items if item["claimId"] == views["e3NewCodes"]["id"])
    own["submittedBy"], broken["assessment"] = REVIEWER, None
    for index, item in enumerate(queue.items):
        ago = (6 * 24 * 60, 134, 48, 47, 20, 12, 9, 5, 3, 0)[index % 10]
        item["createdAt"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - ago * 60))
    queue.items.sort(key=lambda item: (item is own, item["createdAt"]))
    page = site.open("nop")
    queue.serve(page)
    page.click("#nav-queue")
    expect(page.locator("#own-queue li")).to_have_count(1)
    page.evaluate("document.fonts.ready")
    wanted = page.evaluate("""async ({ items, me }) => {
      const { rows, own } = (await import('/queue-view.js')).queueView({ queue: { total: items.length, decidable: items.length, items }, me, now: Date.now() });
      return [...rows, ...own].map((row) => [`#${row.id}`, row.amount, row.amountNote, row.reason, row.detail].filter(Boolean));
    }""", {"items": queue.items, "me": REVIEWER})
    drawn = page.evaluate("""() => [...document.querySelectorAll('#queue-view li a')].map((link) =>
      [link.hash, link.querySelector('.offer').firstChild.textContent, ...[...link.querySelectorAll('.offer small, b, .why small')].map((node) => node.textContent)])""")
    checks.that("mỗi dòng ghi đúng số tiền, lý do của chính hồ sơ đó", drawn == wanted and len({row[1] for row in drawn}) > 3, (drawn, wanted))
    text = page.locator("body").inner_text()
    checks.that("nhóm hồ sơ tự nộp có tên", "Bạn nộp, chờ người khác duyệt" in text)
    checks.that("dòng có báo cáo hỏng vẫn hiện", "Không đọc được báo cáo thẩm định" in text)
    checks.that("hàng chờ: không lộ giá trị rỗng", not EMPTY_VALUE.search(text), text)
    low = page.evaluate(CONTRAST)
    checks.that("hàng chờ: tương phản", not low, low)
    for width in WIDTHS:
        page.set_viewport_size({"width": width, "height": 860})
        bad = page.evaluate(LAYOUT)
        checks.that(f"hàng chờ ở {width}px", not bad, bad)
        if width in (390, 768, 1360):
            page.screenshot(path=SHOTS / f"queue-{width}.png", full_page=True)
    page.context.close()


def queue_empty_and_full(site: Site, views: dict) -> None:
    queue = FakeQueue(site)
    sample, queue.items = queue.items[0], []
    page = site.open("nop", clock=True)
    queue.serve(page)
    page.click("#nav-queue")
    expect(page.locator("h1")).to_have_text("Không có hồ sơ nào chờ bạn duyệt")
    site.checks.that("hàng chờ rỗng: nói sẽ tự hiện, thanh điều hướng không có số", page.locator("#lead").inner_text() ==
                     "Hồ sơ mới cần người duyệt sẽ tự hiện ở đây." and page.locator("#nav-queue").inner_text() == "Chờ duyệt")
    page.screenshot(path=SHOTS / "queue-empty.png", full_page=True)

    queue.items = [{**sample, "claimId": f"CLM-2026-{index:012X}"} for index in range(50)]
    queue.total = 73
    next_poll(page)
    expect(page.locator("h1")).to_have_text("73 hồ sơ chờ bạn duyệt")
    site.checks.that("quá 50 hồ sơ thì nói đang hiện bao nhiêu", page.locator("#queue li").count() == 50
                     and page.locator("#queue-more").inner_text() == "Đang hiện 50 hồ sơ nộp sớm nhất.")
    page.context.close()


def queue_keeps_the_keyboard(site: Site, views: dict) -> None:
    checks = site.checks
    queue = FakeQueue(site)
    page = site.open("nop", clock=True)
    queue.serve(page)
    page.click("#nav-queue")
    links = page.locator("#queue a")
    expect(links.first).to_be_visible()
    second, third = queue.items[1]["claimId"], queue.items[2]["claimId"]
    active = "location.hash === '#duyet' && [document.activeElement.id, document.activeElement.hash ?? null]"
    links.nth(1).focus()

    page.evaluate("""() => {
      for (const node of document.querySelectorAll('#queue-view a, #queue-view li')) node.kept = true;
      window.spoken = 0;
      new MutationObserver((list) => { window.spoken += list.length; }).observe(document.getElementById('headline'), { childList: true, characterData: true, subtree: true });
    }""")
    before = page.locator("#queue time").all_inner_texts()
    next_poll(page, 25 * 3600)
    after = page.locator("#queue time").all_inner_texts()
    checks.that("chỉ thời gian đổi: chữ đổi, không phần tử nào bị thay, tiêu đề không đọc lại", before != after and page.evaluate(
        "[...document.querySelectorAll('#queue-view a, #queue-view li')].every((node) => node.kept) && window.spoken === 0"), (before[:2], after[:2]))
    checks.that("tiêu điểm còn ở dòng 2", page.evaluate(active) == ["", f"#{second}"], page.evaluate(active))

    queue.items.pop(0)
    next_poll(page)
    checks.that("dòng 1 biến mất: vẫn đứng ở đúng hồ sơ đó", page.evaluate(active) == ["", f"#{second}"], page.evaluate(active))
    queue.items.pop(0)
    next_poll(page)
    checks.that("hồ sơ đang đứng biến mất: về tiêu đề", page.evaluate(active) == ["headline", None], page.evaluate(active))
    page.keyboard.press("Tab")
    checks.that("bấm Tab thì tới dòng đầu", page.evaluate(active) == ["", f"#{third}"], page.evaluate(active))
    page.context.close()


def queue_survives_an_outage(site: Site, views: dict) -> None:
    checks = site.checks
    queue = FakeQueue(site)
    page = site.open("nop", clock=True)
    queue.serve(page)
    page.click("#nav-queue")
    rows = page.locator("#queue li")
    expect(rows).to_have_count(len(queue.items))
    queue.down = True
    next_poll(page)
    said = page.locator("#notice").inner_text()
    checks.that("API lỗi: các dòng còn nguyên, báo danh sách có thể đã cũ", rows.count() == len(queue.items)
                and said.startswith("Danh sách có thể đã cũ, trang đang tự thử lại.") and "(503)" in said, said)
    page.evaluate("""() => { window.spoken = 0; new MutationObserver((list) => { window.spoken += list.length; })
      .observe(document.getElementById('notice'), { childList: true, characterData: true, subtree: true }); }""")
    next_poll(page)
    checks.that("vẫn lỗi: trình đọc màn hình không phải đọc lại cùng một câu", page.evaluate("window.spoken") == 0)
    queue.down = False
    next_poll(page)
    checks.that("API sống lại: thông báo mất", page.locator("#notice").is_hidden() and rows.count() == len(queue.items))
    page.context.close()

    page = site.open("nop")
    site.broken.append(page)
    page.route(QUEUE, lambda route: route.fulfill(json={"total": 1}))
    page.click("#nav-queue")
    expect(page.locator("#notice")).to_contain_text("dữ liệu khác dự kiến")
    page.context.close()


def queue_rests_when_hidden(site: Site, views: dict) -> None:
    queue = FakeQueue(site)
    page = site.open("nop", clock=True)
    queue.serve(page)
    page.click("#nav-queue")
    expect(page.locator("#queue li").first).to_be_visible()
    show = """(hidden) => { Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
      document.dispatchEvent(new Event('visibilitychange')); }"""
    page.evaluate(show, True)
    page.wait_for_timeout(200)
    asked = queue.asked
    page.clock.run_for(120_000)
    page.wait_for_timeout(300)
    site.checks.that("thẻ bị ẩn hai phút thì không hỏi lần nào", queue.asked == asked, queue.asked - asked)
    page.evaluate(show, False)
    page.wait_for_timeout(800)
    site.checks.that("hiện lại thì hỏi ngay", queue.asked == asked + 1, queue.asked - asked)
    page.context.close()


def late_queue_is_dropped(site: Site, views: dict) -> None:
    held: list = []
    page = site.open("nop")
    expect(page.locator("#nav-queue")).to_contain_text("(")
    page.route(QUEUE, lambda route: route.continue_() if held else held.append(route))
    page.click("#nav-queue")
    page.wait_for_timeout(200)
    page.evaluate("(id) => { location.hash = id; }", views["m4"]["id"])
    expect(page.locator("h1")).to_have_text(views["m4"]["headline"])
    with page.expect_response(QUEUE):
        held[0].continue_()
    page.wait_for_timeout(500)
    site.checks.that("danh sách về muộn không vẽ đè lên hồ sơ", page.locator("h1").inner_text() == views["m4"]["headline"]
                     and page.locator("#queue-view").is_hidden() and page.locator("#claim-view").is_visible(), page.locator("h1").inner_text())
    page.context.close()


def late_next_is_dropped(site: Site, views: dict) -> None:
    checks = site.checks
    old = FakeQueue(site)
    held: list = []
    hold = [True]
    page = site.open(views["h4Awaiting"]["id"])
    expect(page.locator("#nav-queue")).to_contain_text("(")  # câu hỏi lúc mở trang đã xong, không lẫn vào câu bị giữ
    page.route(QUEUE, lambda route: held.append(route) if hold[0] else route.continue_())
    page.click("#reject")
    expect(page.locator("h1")).to_have_text("Người duyệt đã từ chối hồ sơ này")
    page.wait_for_timeout(300)
    checks.that("quyết định xong thì hỏi hồ sơ kế tiếp một lần", len(held) == 1, len(held))
    hold[0] = False
    page.click("#nav-queue")
    expect(page.locator("#queue li").first).to_be_visible()
    held[0].fulfill(json={"total": 99, "decidable": 99, "items": old.items})
    page.wait_for_timeout(300)
    checks.that("lời mời về muộn không đổi số của danh sách đang mở", "99" not in page.locator("#nav-queue").inner_text(),
                page.locator("#nav-queue").inner_text())
    page.evaluate("(id) => { location.hash = id; }", views["m4"]["id"])
    expect(page.locator("h1")).to_have_text(views["m4"]["headline"])
    checks.that("lời mời về muộn không hiện ở hồ sơ khác", page.locator("#next").inner_text() == "", page.locator("#next").inner_text())
    page.context.close()

    # Mở hồ sơ thì hỏi số đang chờ; câu đó về sau câu hỏi của hồ sơ kế tiếp thì là số cũ
    held.clear()
    page = site.open("nop")
    expect(page.locator("#nav-queue")).to_contain_text("(")
    page.route(QUEUE, lambda route: route.continue_() if held else held.append(route))
    page.evaluate("(id) => { location.hash = id; }", views["h5Awaiting"]["id"])
    page.click("#reject")
    expect(page.locator("#next a")).to_be_visible()
    count = page.locator("#nav-queue").inner_text()
    held[0].fulfill(json={"total": 99, "decidable": 99, "items": old.items})
    page.wait_for_timeout(300)
    checks.that("số ở thanh điều hướng không lùi về số cũ", page.locator("#nav-queue").inner_text() == count, page.locator("#nav-queue").inner_text())
    page.context.close()


def one_decision_at_a_time(site: Site, views: dict) -> None:
    page = site.open(views["e3Awaiting"]["id"])
    held: list = []
    page.route("**/review", lambda route: held.append(route))
    page.click("#approve")
    page.wait_for_timeout(200)
    page.fill("#review-amount", "900000")
    page.press("#review-amount", "Enter")
    page.wait_for_timeout(200)
    site.checks.that("đang gửi mà sửa số tiền: hai nút vẫn khóa, không gửi lệnh thứ hai", len(held) == 1
                     and page.locator("#approve").is_disabled() and page.locator("#reject").is_disabled(), len(held))
    held[0].abort()
    expect(page.locator("#review-result")).to_contain_text("Mất kết nối")
    site.checks.that("gửi hỏng thì bấm lại được", page.locator("#approve").is_enabled() and page.locator("#reject").is_enabled())
    page.context.close()


def double_click_decides_nothing(site: Site, views: dict) -> None:
    """Cú bấm đầu mở hồ sơ, cú thứ hai rơi đúng nút vừa hiện ra. Chưa ai kịp đọc thì không được gửi quyết định nào."""
    checks = site.checks
    size = {"width": 1920, "height": 1080}
    posts: list = []

    def middle(page: Page, selector: str) -> tuple[float, float]:
        expect(page.locator(selector)).to_be_visible()
        box = page.locator(selector).bounding_box()
        return box["x"] + 40, box["y"] + box["height"] / 2

    def twice(page: Page, x: float, y: float) -> str:
        page.mouse.click(x, y)
        expect(page.locator("#reject")).to_be_visible()
        under = page.evaluate("([x, y]) => document.elementFromPoint(x, y)?.id", [x, y])
        page.mouse.click(x, y)
        page.wait_for_timeout(1500)  # đủ để lệnh lỡ gửi kịp tới máy chủ, và qua lúc nút mở khóa
        return under

    for case, button in (("e3Awaiting", "approve"), ("e3Awaiting", "reject"), ("h4Awaiting", "reject")):
        page = site.open(views[case]["id"], viewport=size)
        page.on("request", lambda request: posts.append(request.url) if request.method == "POST" else None)
        x, y = middle(page, f"#{button}")
        queue = FakeQueue(site)
        queue.items = [next(item for item in queue.items if item["claimId"] == views[case]["id"])] * 14
        queue.serve(page)
        page.click("#nav-queue")
        expect(page.locator("#queue li")).to_have_count(14)
        under = twice(page, x, y)
        checks.that(f"bấm đúp một dòng, trúng nút {button} của {case}: không gửi gì", under == button and not posts, (under, posts))
        checks.that("một giây sau thì nút dùng được", page.locator(f"#{button}").is_enabled())
        page.context.close()

    page = site.open(views["h4Awaiting"]["id"], viewport=size)
    x, y = middle(page, "#reject")
    queue = FakeQueue(site)
    queue.items = [item for item in queue.items if item["claimId"] == views["h4Awaiting"]["id"]]
    queue.serve(page)
    page.evaluate("(id) => { location.hash = id; }", views["e3Awaiting"]["id"])
    page.click("#approve")
    expect(page.locator("#next a")).to_be_visible()
    expect(page.locator(".steps li").nth(4)).to_have_class(re.compile("arrived"), timeout=8000)
    page.wait_for_timeout(800)  # trang cuộn êm về đầu sau khi quyết định
    page.set_viewport_size({"width": 1920, "height": 900})  # thấp hơn thì mới cuộn được link tới chỗ nút
    page.mouse.move(x, y)
    page.mouse.wheel(0, middle(page, "#next a")[1] - y)
    page.wait_for_timeout(300)
    over = page.evaluate("([x, y]) => document.elementFromPoint(x, y)?.hash", [x, y])
    page.on("request", lambda request: posts.append(request.url) if request.method == "POST" else None)
    under = twice(page, x, y)
    checks.that("bấm đúp link hồ sơ kế tiếp, trúng nút Từ chối: không gửi gì",
                over == f"#{views['h4Awaiting']['id']}" and under == "reject" and not posts, (over, under, posts))
    page.context.close()


def submitter_has_no_queue(site: Site, views: dict) -> None:
    asked: list = []
    page = site.open(user="officer")
    page.on("request", lambda request: asked.append(request.url) if QUEUE.search(request.url) else None)
    expect(page.locator("#submit-view")).to_be_visible()
    site.checks.that("người nộp không thấy mục Chờ duyệt", page.locator("#nav-queue").is_hidden())
    page.evaluate("location.hash = 'duyet'")
    expect(page.locator("#notice")).to_have_text("Tài khoản của bạn không có quyền duyệt hồ sơ.")
    page.reload()
    expect(page.locator("#notice")).to_have_text("Tài khoản của bạn không có quyền duyệt hồ sơ.")
    page.wait_for_timeout(300)
    site.checks.that("mở #duyet thì ở trang nộp, không hỏi API danh sách", page.locator("#submit-view").is_visible()
                     and page.locator("#queue-view").is_hidden() and not asked, asked)
    page.context.close()


def tab_to(page: Page, wanted: str) -> bool:
    """Bấm Tab như người chỉ dùng bàn phím, tới khi biểu thức wanted đúng với phần tử đang có tiêu điểm."""
    for _ in range(30):
        page.keyboard.press("Tab")
        if page.evaluate(f"((at) => {wanted})(document.activeElement)"):
            return True
    return False


def decide_two_in_a_row(site: Site, views: dict) -> None:
    checks = site.checks
    page = site.open()
    expect(page.locator("#queue li").first).to_be_visible()
    first, second = (page.locator("#queue a").nth(index).get_attribute("href")[1:] for index in (0, 1))
    count = page.locator("#queue li").count()
    checks.that("Tab tới dòng đầu của hàng chờ", tab_to(page, f"at.hash === '#{first}'"))
    page.keyboard.press("Enter")
    expect(page.locator("#approve")).to_be_visible()
    checks.that("chưa quyết định thì chưa mời sang hồ sơ khác", page.locator("#next").inner_text() == "")
    expect(page.locator("#approve")).to_be_enabled()
    checks.that("Tab tới nút Duyệt", tab_to(page, "at.id === 'approve'"))
    page.keyboard.press("Enter")
    expect(page.locator("#next")).to_have_text(f"Còn {count - 1} hồ sơ chờ bạn. Mở hồ sơ kế tiếp")
    checks.that("Tab tới link hồ sơ kế tiếp", tab_to(page, f"at.hash === '#{second}'"))
    expect(page.locator(".steps li").nth(4)).to_have_class(re.compile("arrived"), timeout=8000)
    page.wait_for_timeout(200)
    checks.that("tiền tới nơi, cột quyết định vẽ lại: vẫn đứng ở link đó", page.evaluate("document.activeElement.hash") == f"#{second}")
    page.screenshot(path=SHOTS / "next-claim.png", full_page=True)
    for width in WIDTHS:
        page.set_viewport_size({"width": width, "height": 860})
        bad = page.evaluate(LAYOUT)
        checks.that(f"hồ sơ kế tiếp ở {width}px", not bad, bad)
    low = page.evaluate(CONTRAST)
    checks.that("hồ sơ kế tiếp: tương phản", not low, low)

    page.keyboard.press("Enter")
    expect(page.locator("#subject")).to_contain_text(second)
    expect(page.locator("#reject")).to_be_visible()
    checks.that("sang hồ sơ mới thì lời mời cũ mất", page.locator("#next").inner_text() == "")
    expect(page.locator("#reject")).to_be_enabled()
    checks.that("Tab tới nút Từ chối", tab_to(page, "at.id === 'reject'"))
    page.keyboard.press("Enter")
    expect(page.locator("#next")).to_contain_text(f"Còn {count - 2} hồ sơ chờ bạn.")
    checks.that("số ở thanh điều hướng giảm 2", page.locator("#nav-queue").inner_text() == f"Chờ duyệt ({count - 2})")
    sent = page.request.get(f"{site.url}/preview/requests").json()
    checks.that("đúng hai lệnh, hai khóa khác nhau, đúng hai hồ sơ", len({one["key"] for one in sent}) == 2
                and [one["path"].split("/")[-2] for one in sent] == [first, second], sent)
    page.evaluate("(id) => { location.hash = id; }", views["m4"]["id"])
    expect(page.locator("h1")).to_have_text(views["m4"]["headline"])
    checks.that("mở hồ sơ đã xong từ trước thì không có lời mời của lần quyết định trước", page.locator("#next").inner_text() == "")
    page.context.close()


def someone_else_was_faster(site: Site, views: dict) -> None:
    def colleague_rejects(claim: str) -> None:
        urllib.request.urlopen(urllib.request.Request(
            f"{site.url}/api/policy/v1/claims/{claim}/review", data=b'{"decision": "REJECT"}',
            headers={"Cookie": "XSRF-TOKEN=t; preview_user=colleague", "X-XSRF-TOKEN": "t", "Idempotency-Key": claim})).close()

    # Thường gặp nhất: đang đọc, đang gõ ghi chú, chưa bấm gì
    page = site.open(views["e3Duplicate"]["id"])
    page.fill("#review-note", "Đang đối chiếu")
    waiting = int(re.search(r"\d+", page.locator("#nav-queue").inner_text()).group())
    colleague_rejects(views["e3Duplicate"]["id"])
    expect(page.locator("#next")).to_have_text(f"Người khác vừa quyết định hồ sơ này. Còn {waiting - 1} hồ sơ chờ bạn. Mở hồ sơ kế tiếp")
    site.checks.that("đang gõ mà ô biến mất: tiêu điểm về tiêu đề, số ở thanh điều hướng giảm 1", page.evaluate("document.activeElement.id") == "headline"
                     and page.locator("#nav-queue").inner_text() == f"Chờ duyệt ({waiting - 1})", page.locator("#nav-queue").inner_text())
    page.context.close()

    # Quyết định của mình đã ghi nhưng câu trả lời bị đứt: vẫn là của mình, và vẫn có đường đi tiếp
    page = site.open(views["e3NewCodes"]["id"])
    page.route("**/review", lambda route: (route.fetch(), route.abort()))
    page.click("#reject")
    expect(page.locator("#next")).to_have_text(re.compile(r"^Còn \d+ hồ sơ chờ bạn\. Mở hồ sơ kế tiếp$"))
    page.context.close()

    target = views["e3Awaiting"]["id"]
    page = site.open(target)
    expect(page.locator("#reject")).to_be_visible()
    held: list = []
    slow = [True]
    page.route(re.compile(target + "$"), lambda route: held.append(route) if slow[0] else route.continue_())
    while not held:
        page.wait_for_timeout(100)
    colleague_rejects(target)
    with page.expect_response(re.compile("/review$")) as answer:
        page.click("#approve")
    site.checks.that("người khác đã quyết định thì Policy trả 409", answer.value.status == 409, answer.value.status)
    slow[0] = False
    held[0].continue_()
    expect(page.locator("h1")).to_have_text("Người duyệt đã từ chối hồ sơ này")
    expect(page.locator("#next a")).to_have_text("Mở hồ sơ kế tiếp")
    expect(page.locator("#next")).to_contain_text("Người khác vừa quyết định hồ sơ này.")
    page.context.close()

    # Không hỏi được danh sách: quyết định đã xong, nên không báo lỗi gì
    queue = FakeQueue(site)
    page = site.open(views["h4Awaiting"]["id"])
    queue.serve(page)
    queue.down = True
    page.click("#reject")
    expect(page.locator("h1")).to_have_text("Người duyệt đã từ chối hồ sơ này")
    page.wait_for_timeout(300)
    site.checks.that("không hỏi được danh sách thì không báo lỗi", queue.asked >= 1 and page.locator("#notice").is_hidden()
                     and page.locator("#next").inner_text() == "")
    page.context.close()

    page = site.open(views["h5Awaiting"]["id"])
    queue.down, queue.items = False, []
    queue.serve(page)
    page.click("#reject")
    expect(page.locator("#next")).to_have_text("Không còn hồ sơ nào chờ bạn duyệt.")
    page.context.close()


ALONE = (waiting_is_cheap,)  # đo CPU nên không chạy cùng phần khác
TOGETHER = (every_state, submit_screen, money_arrives_then_rests, typing_survives_polling, late_answer_is_dropped, reduced_motion,
            focus_is_visible, approve_with_keyboard, amount_rules, submitter_cannot_decide, untrusted_text_stays_text,
            bad_address_and_bad_data, submit_does_not_steal_the_screen, silent_service_does_not_block,
            broken_claim_leaves_nothing_behind, unclear_answer_keeps_the_key, queue_screen, queue_empty_and_full,
            queue_keeps_the_keyboard, queue_survives_an_outage, queue_rests_when_hidden, late_queue_is_dropped, late_next_is_dropped,
            double_click_decides_nothing, one_decision_at_a_time, submitter_has_no_queue, decide_two_in_a_row, someone_else_was_faster)


def run(check, views: dict) -> Checks:
    """Mỗi phần có máy chủ và trình duyệt riêng: duyệt một hồ sơ ở phần này không đổi hồ sơ của phần khác."""
    checks, start = Checks(), time.perf_counter()
    server = subprocess.Popen(["node", "preview.mjs"], cwd=HERE, stdout=subprocess.PIPE, encoding="utf-8",
                              env={**os.environ, "PORT": "0", "PACE": str(PACE_MS)})
    try:
        url = re.search(r"http://127\.0\.0\.1:\d+", server.stdout.readline()).group()
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            try:
                check(Site(browser, url, checks), views)
            except Exception as error:  # một phần hỏng thì vẫn kiểm các phần còn lại
                checks.that(check.__name__, False, str(error).split("\nCall log")[0])
            browser.close()
    finally:
        server.terminate()
    print(f"{'HỎNG' if checks.failed else 'đạt'}  {check.__name__}  {time.perf_counter() - start:.1f}s", flush=True)
    return checks


def main() -> int:
    SHOTS.mkdir(parents=True, exist_ok=True)
    views = json.loads(subprocess.run(["node", "--input-type=module", "-e", VIEWS], cwd=HERE, check=True,
                                      capture_output=True, encoding="utf-8").stdout)
    only = sys.argv[1:]
    alone, together = ([c for c in group if not only or c.__name__ in only] for group in (ALONE, TOGETHER))
    done = [run(check, views) for check in alone]
    with ThreadPoolExecutor(max_workers=3) as pool:
        done += pool.map(lambda check: run(check, views), together)
    total, failed = sum(c.count for c in done), sum(len(c.failed) for c in done)
    print(f"{total - failed}/{total} đạt, ảnh ở {SHOTS}")
    return 1 if failed or not total else 0


if __name__ == "__main__":
    sys.exit(main())
