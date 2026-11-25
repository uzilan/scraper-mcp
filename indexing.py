from collections import deque

import chromadb
import httpx

import crawling
import openapi
from parsing import chunk, parse


async def index_page(collection: chromadb.Collection, url: str, *, render: bool = False) -> str:
    async with crawling.fetcher(render) as get_page:
        response, specs = await get_page(url)
    if response is None:
        return f"Failed to fetch {url}"
    if crawling.is_html(response) and crawling.is_javascript_shell(response.text):
        return f"No content extracted from {url}: JavaScript-only page. Try render=true."
    api_counts: dict[str, int] = {}
    indexed, is_openapi = await index_response(collection, url, response, api_counts, render=render)
    index_discovered_specs(collection, specs, api_counts)
    if not indexed and not api_counts:
        return f"No content extracted from {url}"
    kind = "operations" if is_openapi else "chunks"
    count = len(collection.get(where={"source_url": url})["ids"])
    msg = f"Indexed {count} {kind} from {url}"
    for spec_url, op_count in api_counts.items():
        if spec_url != url:
            msg += f"\n  + {op_count} operations from {spec_url}"
    return msg


async def index_tree(
    collection: chromadb.Collection,
    url: str,
    max_depth: int = 2,
    force: bool = False,
    log=None,
    *,
    render: bool = False,
) -> str:
    async with crawling.fetcher(render) as get_page:
        return await _index_tree(collection, url, max_depth, force, log, render, get_page)


async def _index_tree(collection, url, max_depth, force, log, render, get_page) -> str:
    visited: set[str] = set()
    # Plain-text link lists are treated as leaves to avoid crawling their navigation.
    markdown_discovered: set[str] = set()
    queue: deque[tuple[str, int]] = deque([(url, 0)])
    api_counts: dict[str, int] = {}
    indexed, skipped, failed, shells = 0, 0, 0, 0

    while queue:
        current_url, depth = queue.popleft()
        if current_url in visited:
            continue
        visited.add(current_url)
        follow_links = current_url not in markdown_discovered and depth < max_depth
        already_indexed = not force and is_indexed(collection, current_url, render=render)
        if already_indexed:
            skipped += 1
            if log:
                await log(f"[skipped] {current_url}")
            if not follow_links:
                continue

        response, specs = await get_page(current_url)
        if response is None:
            if not already_indexed:
                failed += 1
                if log:
                    await log(f"[failed] {current_url}")
            continue

        if crawling.is_html(response) and crawling.is_javascript_shell(response.text):
            shells += 1
            if log:
                await log(f"[JavaScript-only] {current_url}")
            continue

        is_api = False
        try:
            index_discovered_specs(collection, specs, api_counts)
            if not already_indexed:
                ok, is_api = await index_response(collection, current_url, response, api_counts, render=render)
                if ok and (not is_api or not render):
                    indexed += 1
                if ok and log:
                    await log(f"[indexed] {current_url}")
        except Exception:
            failed += 1
            if log:
                await log(f"[failed] {current_url}")
            continue

        if follow_links and not is_api:
            if crawling.is_html(response):
                crawling.enqueue_links(response.text, current_url, depth, visited, queue, render=render)
            elif crawling.is_plain_text(response):
                crawling.enqueue_markdown_links(response.text, depth, visited, queue, markdown_discovered)

    summary = f"Indexed {indexed} pages ({skipped} skipped, {failed} failed) starting from {url}"
    if api_counts or render:
        count = sum(api_counts.values())
        summary += f"\nIndexed {count} API operations from {len(api_counts)} specifications"
    if shells:
        summary += f"\nFound {shells} JavaScript-only page(s)."
        if not render:
            summary += " Try render=true."
    return summary


def list_indexed_pages(collection: chromadb.Collection) -> list[dict]:
    if collection.count() == 0:
        return []
    counts: dict[str, int] = {}
    openapi_urls: set[str] = set()
    batch_size = 500
    offset = 0
    while True:
        result = collection.get(limit=batch_size, offset=offset, include=["metadatas"])
        metadatas = result["metadatas"]
        if not metadatas:
            break
        for meta in metadatas:
            url = meta.get("source_url", "unknown")
            counts[url] = counts.get(url, 0) + 1
            if meta.get("is_openapi"):
                openapi_urls.add(url)
        if len(metadatas) < batch_size:
            break
        offset += batch_size
    return [
        {"url": url, "chunks": n, "is_openapi": url in openapi_urls}
        for url, n in sorted(counts.items())
    ]


def clear_index(collection: chromadb.Collection) -> str:
    count = collection.count()
    if count == 0:
        return "Index already empty."
    batch_size = 500
    while True:
        batch = collection.get(limit=batch_size, include=[])
        if not batch["ids"]:
            break
        collection.delete(ids=batch["ids"])
    return f"Deleted {count} documents from index."


def is_indexed(collection: chromadb.Collection, url: str, *, render: bool = False) -> bool:
    where = {"source_url": url}
    if render:
        where = {"$and": [where, {"rendered": True}]}
    return bool(collection.get(where=where)["ids"])


def upsert(
    collection: chromadb.Collection,
    documents: list[str],
    ids: list[str],
    metadatas: list[dict],
    url: str,
) -> bool:
    if not documents:
        return False
    existing = collection.get(where={"source_url": url})
    if existing["ids"]:
        stale = set(existing["ids"]) - set(ids)
        if stale:
            collection.delete(ids=list(stale))
    collection.upsert(documents=documents, ids=ids, metadatas=metadatas)
    return True


def index_spec(collection, url, response, api_counts) -> bool:
    if url in api_counts:
        return True
    if not openapi.is_openapi(response):
        return False
    try:
        docs, ids, metas = openapi.openapi_documents(response.json(), url)
    except (AttributeError, TypeError):
        return False
    if not upsert(collection, docs, ids, metas, url):
        return False
    api_counts[url] = len(docs)
    return True


def index_discovered_specs(collection, specs, api_counts):
    for spec_url, response in specs:
        index_spec(collection, spec_url, response, api_counts)


async def index_response(collection, url, response, api_counts, *, render: bool = False) -> tuple[bool, bool]:
    if openapi.is_openapi(response):
        return index_spec(collection, url, response, api_counts), True

    if crawling.is_plain_text(response):
        chunks = chunk(response.text)
    elif crawling.is_html(response):
        html = response.text
        spec_urls = openapi.extract_openapi_links(html, url) if render else []
        for swagger_ui_url in openapi.extract_swagger_ui_links(html, url):
            spec_urls.extend(await openapi.resolve_swagger_spec_urls(swagger_ui_url))
        for spec_url in dict.fromkeys(spec_urls):
            if spec_url not in api_counts:
                spec_response = await crawling.fetch(spec_url)
                if spec_response is not None:
                    index_spec(collection, spec_url, spec_response, api_counts)
        chunks = chunk(parse(html))
    else:
        return False, False

    ids = [f"{url}::{i}" for i in range(len(chunks))]
    metas = [{"source_url": url, "rendered": render} for _ in chunks]
    return upsert(collection, chunks, ids, metas, url), False
