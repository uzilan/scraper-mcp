package scraper.tui

import scraper.core.index.IndexedPage
import scraper.tui.components.TreeNode
import java.net.URI
import java.util.TreeMap

/** Groups indexed sources into a host / path tree (tui: Indexed Pages pane). */
object PagesModel {
    const val UPLOADED = "Uploaded files"

    private class Dir {
        val dirs = TreeMap<String, Dir>()
        val leaves = mutableListOf<Pair<String, IndexedPage>>()
    }

    fun build(pages: List<IndexedPage>, palette: () -> Palette, filter: String? = null): List<TreeNode<IndexedPage>> {
        val groups = TreeMap<String, Dir>()
        var uploaded: Dir? = null
        for (page in pages) {
            if (!filter.isNullOrEmpty() && !page.url.contains(filter, ignoreCase = true)) continue
            if (page.url.startsWith("file://")) {
                val d = uploaded ?: Dir().also { uploaded = it }
                d.leaves += page.url.substringAfterLast('/') to page
                continue
            }
            val uri = runCatching { URI(page.url) }.getOrNull() ?: continue
            val host = uri.host ?: continue
            val defaultPort = (uri.scheme == "https" && uri.port == 443) || (uri.scheme == "http" && uri.port == 80) || uri.port == -1
            val hostKey = if (defaultPort) host else "$host:${uri.port}"
            val segs = (uri.rawPath ?: "").split('/').filter { it.isNotEmpty() }
            var d = groups.getOrPut(hostKey) { Dir() }
            if (segs.isEmpty()) {
                d.leaves += (hostKey + (uri.rawQuery?.let { "?$it" } ?: "")) to page
                continue
            }
            for (s in segs.dropLast(1)) d = d.dirs.getOrPut(s) { Dir() }
            d.leaves += (segs.last() + (uri.rawQuery?.let { "?$it" } ?: "")) to page
        }
        val roots = groups.map { (name, d) -> node(name, d, palette) }.toMutableList()
        uploaded?.let { roots += node(UPLOADED, it, palette) }
        return roots
    }

    private fun node(label: String, d: Dir, palette: () -> Palette): TreeNode<IndexedPage> = TreeNode(label, childrenProvider = {
        d.dirs.map { (n, sub) -> node("$n/", sub, palette) } +
            d.leaves.sortedBy { it.first }.map { (l, page) -> leaf(l, page, palette()) }
    })

    private fun leaf(label: String, page: IndexedPage, p: Palette) = TreeNode(
        label, page,
        suffix = (if (page.isOpenapi) listOf(Seg("  API", fg = p.discover, bold = true)) else listOf(Seg(" "))) +
            Seg(" · ${page.chunks}", fg = p.dim),
    )
}
