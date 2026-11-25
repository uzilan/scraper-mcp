import asyncio
import json
import re
from collections import deque
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import urldefrag, urljoin, urlparse

import httpx
from bs4 import BeautifulSoup
from playwright.async_api import Error, Page, Response, TimeoutError as BrowserTimeout, async_playwright


OPENAPI_LABEL = re.compile(r"^(?:download\s+)?openapi(?:\s+(?:spec|specification))?$", re.I)
MAX_SPEC_BYTES = 10 * 1024 * 1024


async def discover_links(url: str, max_depth: int = 2, log=None, *, render: bool = False) -> list[str]:
    async with fetcher(render) as get_page:
        return await _discover_links(url, max_depth, log, render, get_page)


async def _discover_links(url: str, max_depth: int, log, render: bool, get_page) -> list[str]:
    visited: set[str] = set()
    markdown_discovered: set[str] = set()
    queue: deque[tuple[str, int]] = deque([(url, 0)])
    found: list[str] = []

    while queue:
        current_url, depth = queue.popleft()
        if current_url in visited:
            continue
        visited.add(current_url)
        found.append(current_url)
        if log:
            await log(current_url)

        is_leaf = current_url in markdown_discovered
        if not is_leaf and depth < max_depth:
            response, _ = await get_page(current_url)
            if response:
                if is_html(response):
                    enqueue_links(response.text, current_url, depth, visited, queue, render=render)
                elif is_plain_text(response):
                    enqueue_markdown_links(response.text, depth, visited, queue, markdown_discovered)

    return found


def extract_markdown_links(text: str) -> list[str]:
    return re.findall(r'\[[^\]]*\]\((https?://[^)]+)\)', text)


def enqueue_markdown_links(
    text: str, depth: int, visited: set, queue: deque, markdown_discovered: set | None = None
) -> None:
    for link in extract_markdown_links(text):
        if link not in visited:
            if markdown_discovered is not None:
                markdown_discovered.add(link)
            queue.append((link, depth + 1))


def enqueue_links(html: str, base_url: str, depth: int, visited: set, queue: deque, *, render: bool = False) -> None:
    for link in extract_links(html, base_url, render=render):
        if link not in visited:
            queue.append((link, depth + 1))


def extract_links(html: str, base_url: str, *, render: bool = False) -> list[str]:
    soup = BeautifulSoup(html, "lxml")
    for tag in soup(["footer", "header"]):
        tag.decompose()
    base = urlparse(base_url)
    links = []
    for tag in soup.find_all("a", href=True):
        link = urljoin(base_url, tag["href"])
        url = page_url(link) if render else urldefrag(link).url
        parsed = urlparse(url)
        if parsed.netloc == base.netloc and parsed.scheme in ("http", "https"):
            links.append(url)
    return list(dict.fromkeys(links))


async def fetch(url: str) -> httpx.Response | None:
    try:
        async with httpx.AsyncClient(follow_redirects=True, timeout=15) as client:
            response = await client.get(url)
            response.raise_for_status()
            return response
    except Exception:
        return None


def is_html(response: httpx.Response) -> bool:
    ct = response.headers.get("content-type", "")
    return "text/html" in ct or (not ct)


def is_plain_text(response: httpx.Response) -> bool:
    ct = response.headers.get("content-type", "")
    return "text/plain" in ct or "text/markdown" in ct


def page_url(url: str) -> str:
    base, fragment = urldefrag(url)
    return url if fragment.startswith(("/", "!/")) else base


def is_javascript_shell(html: str) -> bool:
    if "<noscript" not in html.lower():
        return False
    soup = BeautifulSoup(html, "lxml")
    notices = soup.find_all("noscript")
    if not any("javascript" in tag.get_text().lower() for tag in notices):
        return False
    for tag in soup(["noscript", "script", "style", "template"]):
        tag.decompose()
    return soup.body is not None and not soup.body.get_text(strip=True)


@asynccontextmanager
async def fetcher(render: bool):
    if render:
        async with browser() as renderer:
            yield renderer.fetch
    else:
        async def get_page(url):
            return await fetch(url), []

        yield get_page


@asynccontextmanager
async def browser():
    async with async_playwright() as playwright:
        try:
            chromium = await playwright.chromium.launch()
        except Error as exc:
            raise RuntimeError("Could not start Chromium. Run uv run playwright install chromium.") from exc
        try:
            page = await chromium.new_page(accept_downloads=True)
            yield BrowserRenderer(page)
        finally:
            await chromium.close()


class BrowserRenderer:
    def __init__(self, page: Page):
        self.page = page

    async def fetch(self, url: str) -> tuple[httpx.Response | None, list[tuple[str, httpx.Response]]]:
        target = page_url(url)
        if urlparse(target).scheme not in ("http", "https"):
            return None, []
        responses: list[Response] = []
        documents: list[Response] = []

        def capture(response: Response) -> None:
            if response.request.resource_type == "document":
                if response.frame == self.page.main_frame:
                    documents.append(response)
            elif response.ok and response.request.resource_type in ("fetch", "xhr"):
                if "json" in response.headers.get("content-type", ""):
                    responses.append(response)

        self.page.on("response", capture)
        try:
            navigation = await self._navigate(target)
            if navigation is None and documents:
                navigation = documents[-1]
            if navigation is not None and not navigation.ok:
                return None, []
            if navigation is not None:
                content_type = navigation.headers.get("content-type", "")
                if content_type and "html" not in content_type:
                    response = httpx.Response(navigation.status, headers={"content-type": content_type},
                                              content=await navigation.body())
                    return response, []
            try:
                await self.page.wait_for_load_state("networkidle", timeout=3000)
            except BrowserTimeout:
                pass
            html = httpx.Response(200, headers={"content-type": "text/html"},
                                  text=await self.page.content())
            specs = []
            for response in responses:
                try:
                    body = await asyncio.wait_for(response.body(), timeout=2)
                except (Error, TimeoutError):
                    continue
                headers = {"content-type": response.headers["content-type"]}
                spec = httpx.Response(response.status, headers=headers, content=body)
                specs.append((response.url, spec))
            specs.extend(await download_openapi(self.page))
            return html, specs
        except Error:
            response = await fetch(url)
            if response is not None and not is_html(response):
                return response, []
            return None, []
        finally:
            self.page.remove_listener("response", capture)

    async def _navigate(self, target: str):
        if self.page.url.startswith(("http:", "https:")) and self.page.url != target:
            links = self.page.locator("a[href]")
            index = await links.evaluate_all(
                "(links, url) => links.findIndex(link => (url.includes('#') ? link.href : link.href.split('#')[0]) === url && "
                "(!link.target || link.target === '_self') && link.getClientRects().length)", target
            )
            if index >= 0:
                try:
                    await links.nth(index).click(timeout=1500)
                    await self.page.wait_for_url(target, wait_until="domcontentloaded", timeout=1500)
                    return None
                except Error:
                    pass
        return await self.page.goto(target, wait_until="domcontentloaded", timeout=15000)


async def download_openapi(page: Page) -> list[tuple[str, httpx.Response]]:
    controls = page.get_by_role("link", name=OPENAPI_LABEL).or_(
        page.get_by_role("button", name=OPENAPI_LABEL)
    )
    specs = []
    for control in await controls.all():
        try:
            href = await control.get_attribute("href", timeout=1500)
            download_attribute = await control.get_attribute("download", timeout=1500)
            if href and not href.startswith(("#", "blob:", "data:")) and download_attribute is None:
                continue
            if not await control.is_visible():
                continue
            async with page.expect_download(timeout=2000) as event:
                await control.click(timeout=1500)
            download = await event.value
            path = Path(await asyncio.wait_for(download.path(), timeout=5))
            if path.stat().st_size > MAX_SPEC_BYTES:
                continue
            spec = json.loads(path.read_bytes())
        except (Error, TimeoutError, ValueError, OSError):
            continue
        response = httpx.Response(200, json=spec)
        source = download.url
        if urlparse(source).scheme not in ("http", "https"):
            suffix = "openapi" if not specs else f"openapi-{len(specs) + 1}"
            source = f"{urldefrag(page.url).url}#{suffix}"
        specs.append((source, response))
    return specs
