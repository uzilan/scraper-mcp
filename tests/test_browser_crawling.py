import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

import pytest

from playwright.async_api import async_playwright

import indexing
import namespaces

SPEC = {
    "openapi": "3.0.3",
    "info": {"title": "Fixture API", "version": "1"},
    "paths": {"/items": {"get": {"summary": "List items"}}},
}


class DocumentationHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/":
            self.reply("text/html", """
                <main id="app"></main>
                <script>
                    app.innerHTML = '<a href="/guide">Guide</a>';
                    app.onclick = (event) => {
                        event.preventDefault();
                        history.pushState({}, '', '/guide');
                        app.innerHTML = '<h1>Rendered guide</h1><a id="spec" href="">OpenAPI</a>';
                        fetch('/schema');
                        spec.onclick = (downloadEvent) => {
                            downloadEvent.preventDefault();
                            downloadEvent.stopPropagation();
                            const file = new Blob([JSON.stringify(SPEC)], {type: 'application/json'});
                            const link = document.createElement('a');
                            link.href = URL.createObjectURL(file);
                            link.download = 'openapi.json';
                            link.click();
                        };
                    };
                </script>
            """.replace("JSON.stringify(SPEC)", json.dumps(json.dumps(SPEC))))
        elif self.path == "/schema":
            schema = {**SPEC, "paths": {"/other": {"post": {"summary": "Create another item"}}}}
            self.reply("application/json", json.dumps(schema))
        else:
            self.send_error(404)

    def reply(self, content_type, text):
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.end_headers()
        self.wfile.write(text.encode())


@pytest.fixture
def docs_server():
    with ThreadingHTTPServer(("127.0.0.1", 0), DocumentationHandler) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()


async def test_rendered_crawl_indexes_client_side_links_and_both_api_sources(request):
    async with async_playwright() as playwright:
        if not Path(playwright.chromium.executable_path).exists():
            pytest.skip("Install Chromium with playwright install chromium")

    url = request.getfixturevalue("docs_server")
    namespaces.create_namespace("rendered-test")
    collection = namespaces.current_collection

    result = await indexing.index_tree(collection, f"{url}/", max_depth=1, render=True)

    assert "2 API operations from 2 specifications" in result
    guide = collection.get(where={"source_url": f"{url}/guide"})["documents"]
    downloaded_api = collection.get(where={"source_url": f"{url}/guide#openapi"})["documents"]
    network_api = collection.get(where={"source_url": f"{url}/schema"})["documents"]
    assert "Rendered guide" in guide[0]
    assert downloaded_api[0].startswith("# GET /items")
    assert network_api[0].startswith("# POST /other")
