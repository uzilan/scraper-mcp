package scraper.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.BasicWindow
import com.googlecode.lanterna.gui2.BorderLayout
import com.googlecode.lanterna.gui2.CheckBox
import com.googlecode.lanterna.gui2.ComboBox
import com.googlecode.lanterna.gui2.Direction
import com.googlecode.lanterna.gui2.Label
import com.googlecode.lanterna.gui2.LinearLayout
import com.googlecode.lanterna.gui2.MultiWindowTextGUI
import com.googlecode.lanterna.gui2.Panel
import com.googlecode.lanterna.gui2.Separator
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.gui2.WindowListenerAdapter
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.input.KeyType
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import scraper.core.Messages
import scraper.core.Result
import scraper.core.Session
import scraper.core.embed.EmbedderStatus
import scraper.core.files.DocumentInfo
import scraper.core.index.IndexedPage
import scraper.core.render.RenderMode
import scraper.core.render.RendererStatus
import scraper.tui.components.EntryKind
import scraper.tui.components.EntryState
import scraper.tui.components.HistoryEntry
import scraper.tui.components.HistoryList
import scraper.tui.components.InputBox
import scraper.tui.components.LinesView
import scraper.tui.components.ListPane
import scraper.tui.components.TabBar
import scraper.tui.components.TreeView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

enum class Tool(
    val label: String,
    val key: String,
    val hint: String,
    val placeholder: String,
    val needsNamespace: Boolean,
    val isUrl: Boolean,
) {
    SEARCH("Search", "search", "Search passages in the indexed content", "Search…", true, false),
    INDEX_PAGE("Index Page", "index-page", "Index a single documentation page", "https://docs.example.com/page", true, true),
    INDEX_TREE("Index Tree", "index-tree", "Recursively index a full documentation site", "https://docs.example.com/", true, true),
    DISCOVER("Discover", "discover", "Discover all reachable links on a domain", "https://docs.example.com/", false, true),
}

/** The main full-screen window and all its behavior (tui spec). */
class MainScreen(
    private val session: Session,
    private val gui: MultiWindowTextGUI,
    private val scope: CoroutineScope,
    private val guiDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    private val state: TuiStateStore,
    private val emoji: Boolean,
) {
    var palette: Palette = when {
        System.getenv("NO_COLOR") != null -> Palette.MONO
        state.state.theme == "light" -> Palette.LIGHT
        else -> Palette.DARK
    }
        private set
    private val pal: () -> Palette = { palette }

    val window = BasicWindow()
    private var sidebarWidth = state.state.sidebarWidth.coerceIn(24, 60)
    private var sidebarVisible = true

    // ---------- data ----------
    private var namespaces: List<String> = emptyList()
    private var incompatible: Set<String> = emptySet()
    private var documents: List<DocumentInfo> = emptyList()
    private var pages: List<IndexedPage> = emptyList()
    private var chunkCount = 0
    private var pagesFilter: String? = null
    private var busyNamespace: String? = null
    private var flash: Pair<String, Boolean>? = null
    private var flashJob: Job? = null
    private var currentOperation: Job? = null
    private var operationName: String? = null
    private val refreshJobs = mutableMapOf<String, Job>()
    private val redrawPending = AtomicBoolean(false)

    // ---------- components ----------
    private val header = LinesView(pal)
    val nsPane = ListPane<String>(pal, { "Namespaces" }, 10) { n, _ -> renderNamespace(n) }
    val docPane = ListPane<DocumentInfo>(pal, { docTitle() }, 10) { d, w -> renderDoc(d, w) }
    val pagesTree = TreeView<IndexedPage>(pal) { "Indexed Pages (${pages.size})" + (pagesFilter?.let { " · filter: $it" } ?: "") }
    val tabBar = TabBar(pal, Tool.entries.map { it.label }) { p, i ->
        when (Tool.entries[i]) {
            Tool.SEARCH -> p.search; Tool.INDEX_PAGE -> p.indexPage; Tool.INDEX_TREE -> p.indexTree; Tool.DISCOVER -> p.discover
        }
    }
    private val hint = LinesView(pal)
    val input = InputBox(pal, 40)
    private val resultsField = InputBox(pal, 4).apply { digitsOnly = true; text = "5" }
    private val depthField = InputBox(pal, 4).apply { digitsOnly = true; text = "2" }
    private val forceBox = CheckBox("Force")
    /** JavaScript rendering mode shared by Index Page, Index Tree and Discover (tui: Tool inputs). */
    val jsBox = ComboBox(RenderMode.entries.map { it.id }).apply {
        selectedIndex = RenderMode.entries.indexOf(session.defaultRender)
    }
    private val renderMode: RenderMode get() = RenderMode.entries[jsBox.selectedIndex.coerceAtLeast(0)]
    private val fieldsPanel = Panel(LinearLayout(Direction.HORIZONTAL))
    private val inputRow = Panel(LinearLayout(Direction.HORIZONTAL))
    private val message = LinesView(pal, fixedRows = 1)
    val history = HistoryList(pal)
    private val status = LinesView(pal, fixedRows = 1)
    private val sidebar = Panel(LinearLayout(Direction.VERTICAL).setSpacing(SIDEBAR_GAP))
    private val sidebarOuter = Panel(LinearLayout(Direction.HORIZONTAL))
    private val sidebarSeparator = Separator(Direction.VERTICAL)

    /** What a mouse drag in progress is resizing. */
    private enum class Drag { SIDEBAR, NAMESPACES, DOCUMENTS }
    private var drag: Drag? = null
    private val root = Panel(BorderLayout())
    private val tooSmall = Panel(BorderLayout()).apply {
        addComponent(Label("Terminal too small (need 80×24)").setLayoutData(BorderLayout.Location.CENTER))
    }

    val tool: Tool get() = Tool.entries[tabBar.selected]

    init {
        buildLayout()
        wireKeys()
        applyTheme()
        session.store.busyListener = { ns, busy ->
            scope.launch(guiDispatcher) { busyNamespace = if (busy) ns else null; header.invalidate() }
        }
        scope.launch {
            session.embedder.status.collect { scope.launch(guiDispatcher) { status.invalidate() } }
        }
        scope.launch {
            session.renderer.status.collect { scope.launch(guiDispatcher) { status.invalidate() } }
        }
    }

    // ---------- layout ----------

    private fun buildLayout() {
        window.setHints(listOf(Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS))
        header.provider = { w -> headerLines(w) }
        status.provider = { w -> listOf(statusLine(w)) }

        nsPane.emptyText = "No namespaces yet"
        nsPane.footer = listOf(Seg(" n new  d delete", fg = palette.dim))
        docPane.footer = listOf(Seg(" u upload  d delete  r/R reindex", fg = palette.dim))
        pagesTree.footer = listOf(Seg(" f filter  C clear  v view", fg = palette.dim))
        listOf(nsPane, docPane).forEach { it.layoutData = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill) }
        pagesTree.layoutData = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow)
        sidebar.addComponent(nsPane)
        sidebar.addComponent(docPane)
        sidebar.addComponent(pagesTree)
        sidebar.layoutData = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)
        sidebarOuter.addComponent(sidebar)
        sidebarOuter.addComponent(sidebarSeparator.setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)))
        setSidebarWidth(sidebarWidth)
        nsPane.pinnedRows = state.state.namespacesRows
        docPane.pinnedRows = state.state.documentsRows

        val main = Panel(LinearLayout(Direction.VERTICAL))
        main.addComponent(tabBar.setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)))
        main.addComponent(hint.setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)))
        input.layoutData = LinearLayout.createLayoutData(LinearLayout.Alignment.Center, LinearLayout.GrowPolicy.CanGrow)
        inputRow.addComponent(input)
        inputRow.addComponent(fieldsPanel)
        main.addComponent(inputRow.setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)))
        main.addComponent(message.setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)))
        main.addComponent(Separator(Direction.HORIZONTAL).setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)))
        main.addComponent(history.setLayoutData(LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow)))

        root.addComponent(header, BorderLayout.Location.TOP)
        root.addComponent(sidebarOuter, BorderLayout.Location.LEFT)
        root.addComponent(main, BorderLayout.Location.CENTER)
        root.addComponent(status, BorderLayout.Location.BOTTOM)
        window.component = root

        tabBar.onChange = { onToolChanged() }
        input.onSubmit = { submit(it) }
        input.history = { state.state.inputHistory[tool.key].orEmpty() }
        resultsField.onSubmit = { submit(input.text) }
        depthField.onSubmit = { submit(input.text) }
        depthField.setTextChangeListener { _, _ -> updateMessage() }
        onToolChanged()

        history.onOpen = { open(it) }
        history.onCopy = { copy(it) }
        history.onView = { url -> if (pages.any { it.url == url }) openViewer(url) else flash("Not indexed: $url", true) }
    }

    private fun setSidebarWidth(w: Int) {
        sidebarWidth = w.coerceIn(24, 60)
        nsPane.preferredWidth = sidebarWidth
        docPane.preferredWidth = sidebarWidth
        pagesTree.preferredWidth = sidebarWidth
        listOf(nsPane, docPane, pagesTree).forEach { it.invalidate() }
        sidebar.invalidate()
        root.invalidate()
    }

    private fun toggleSidebar() {
        sidebarVisible = !sidebarVisible
        if (sidebarVisible) root.addComponent(sidebarOuter, BorderLayout.Location.LEFT) else root.removeComponent(sidebarOuter)
    }

    private fun applyTheme() {
        gui.theme = palette.theme
        window.theme = palette.theme
        root.invalidate()
    }

    fun toggleTheme() {
        if (palette.mono) return
        palette = if (palette == Palette.DARK) Palette.LIGHT else Palette.DARK
        state.update { it.copy(theme = palette.name) }
        applyTheme()
        refreshPagesTree()
    }

    /** Swaps the main layout for a notice when the terminal is smaller than 80×24. */
    fun checkSize(size: TerminalSize) {
        val small = size.columns < 80 || size.rows < 24
        val want = if (small) tooSmall else root
        if (window.component !== want) window.component = want
    }

    private fun onToolChanged() {
        val t = tool
        hint.lines = listOf(listOf(Seg(" ${t.hint}", fg = palette.dim)))
        input.placeholder = t.placeholder
        fieldsPanel.removeAllComponents()
        when (t) {
            Tool.SEARCH -> { fieldsPanel.addComponent(Label(" Results ")); fieldsPanel.addComponent(resultsField) }
            Tool.INDEX_TREE -> {
                fieldsPanel.addComponent(Label(" Depth ")); fieldsPanel.addComponent(depthField)
                fieldsPanel.addComponent(Label(" ")); fieldsPanel.addComponent(forceBox)
                addJsField()
            }
            Tool.DISCOVER -> { fieldsPanel.addComponent(Label(" Depth ")); fieldsPanel.addComponent(depthField); addJsField() }
            Tool.INDEX_PAGE -> addJsField()
        }
        updateMessage()
        input.invalidate()
    }

    private fun addJsField() {
        fieldsPanel.addComponent(Label(" JS "))
        fieldsPanel.addComponent(jsBox)
    }

    private fun updateMessage(error: String? = null) {
        val t = tool
        message.lines = when {
            error != null -> listOf(listOf(Seg(" $error", fg = palette.error)))
            t.needsNamespace && session.namespace == null -> listOf(listOf(Seg(" ${Messages.SELECT_NAMESPACE} (sidebar, enter) to use ${t.label}.", fg = palette.warn)))
            (t == Tool.INDEX_TREE || t == Tool.DISCOVER) && (depthField.text.toIntOrNull() ?: 2) > 3 ->
                listOf(listOf(Seg(" Large depths can crawl many pages.", fg = palette.dim)))
            else -> listOf(emptyList())
        }
    }

    // ---------- rendering ----------

    private fun headerLines(w: Int): List<Line> {
        val p = palette
        val ns = session.namespace
        val left = listOf(Seg(" Scraper ", bold = true, fg = p.accent), Seg("─ "), Seg("ns: "),
            if (ns != null) Seg(ns, bold = true) else Seg("no namespace", fg = p.dim))
        val right = Seg("? help ", fg = p.dim)
        val pad = maxOf(1, w - left.sumOf { Draw.width(it.text) } - Draw.width(right.text))
        val out = mutableListOf(left + Seg(" ".repeat(pad)) + right)
        busyNamespace?.let { out += listOf(Seg(" Namespace '$it' is busy: another scraper process is writing to it — waiting…", fg = p.warn, bold = true)) }
        return out
    }

    private fun statusLine(w: Int): Line {
        val p = palette
        val f = flash
        val activity: List<Seg> = when {
            f != null -> listOf(Seg(" ${f.first}", fg = if (f.second) p.error else p.ok))
            session.renderer.status.value is RendererStatus.Downloading -> {
                val d = session.renderer.status.value as RendererStatus.Downloading
                listOf(Seg(" ${Spinner.frame()} Downloading browser (first run)… ${d.bytes / 1_000_000}/${maxOf(0, d.total) / 1_000_000} MB", fg = p.warn))
            }
            session.renderer.status.value is RendererStatus.Starting -> listOf(Seg(" ${Spinner.frame()} Starting browser…", fg = p.warn))
            operationName != null -> listOf(Seg(" ${Spinner.frame()} ", fg = p.accent), Seg("$operationName (esc cancels)"))
            else -> when (val s = session.embedder.status.value) {
                is EmbedderStatus.Downloading -> listOf(Seg(" Downloading search model (first run)… ${s.bytes / 1_000_000}/${s.total / 1_000_000} MB", fg = p.warn))
                is EmbedderStatus.Loading -> listOf(Seg(" Loading search model…", fg = p.warn))
                else -> listOf(Seg(" ● ", fg = p.ok), Seg("idle"))
            }
        }
        val counts = Seg(" │ ${documents.size} docs · ${pages.size} pages · ${"%,d".format(chunkCount)} chunks │ ", fg = p.dim)
        val keys = Seg("tab focus · ctrl+p palette", fg = p.dim)
        return activity + counts + keys
    }

    private fun renderNamespace(n: String): Line {
        val p = palette
        val active = n == session.namespace
        return when {
            n in incompatible -> listOf(Seg("! ", fg = p.warn), Seg(n, fg = p.dim))
            active -> listOf(Seg("● ", fg = p.ok), Seg(n, bold = true, fg = p.accent))
            else -> listOf(Seg("  $n"))
        }
    }

    private fun docTitle(): String {
        if (session.namespace == null) return "Documents"
        val notIndexed = documents.count { !it.indexed }
        return "Documents (${documents.size})" + if (notIndexed > 0) " · $notIndexed not indexed" else ""
    }

    private fun renderDoc(d: DocumentInfo, w: Int): Line {
        val p = palette
        val icon = Icons.forFile(d.name, emoji, isApi = false)
        val size = humanSize(d.size)
        val tag = if (!d.indexed) " not indexed" else ""
        val nameW = maxOf(4, w - Draw.width(icon) - 1 - size.length - 1 - tag.length)
        val name = Draw.fit(d.name, nameW).padEnd(nameW)
        return listOf(Seg("$icon ", dim = !d.indexed), Seg(name, fg = if (d.indexed) null else p.dim), Seg(tag, fg = p.warn), Seg(" $size", fg = p.dim))
    }

    private fun requestRedraw() {
        if (!redrawPending.compareAndSet(false, true)) return
        scope.launch {
            delay(50)
            redrawPending.set(false)
            withContext(guiDispatcher) { history.invalidate(); status.invalidate() }
        }
    }

    fun flash(msg: String, error: Boolean = false) {
        flash = msg to error
        status.invalidate()
        flashJob?.cancel()
        flashJob = scope.launch { delay(5000); withContext(guiDispatcher) { flash = null; status.invalidate() } }
    }

    // ---------- refresh ----------

    private fun launchRefresh(key: String, block: suspend () -> Unit) {
        refreshJobs[key]?.cancel()
        refreshJobs[key] = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn(e) { "refresh $key failed" }
            }
        }
    }

    fun refreshAll() { refreshNamespaces(); refreshDocuments(); refreshPages() }

    fun refreshNamespaces() = launchRefresh("ns") {
        val list = session.namespaces.list()
        val bad = list.filterNot { session.namespaces.isCompatible(it) }.toSet()
        withContext(guiDispatcher) {
            namespaces = list; incompatible = bad
            nsPane.items = list
            session.namespace?.let { a -> nsPane.selectWhere { it == a } }
            header.invalidate()
            updateMessage()
        }
    }

    fun refreshDocuments() = launchRefresh("docs") {
        val docs = session.documents.list()
        withContext(guiDispatcher) {
            documents = docs
            docPane.items = docs
            docPane.emptyText = if (session.namespace == null) Messages.SELECT_NAMESPACE else "No documents yet"
            status.invalidate()
        }
    }

    fun refreshPages() = launchRefresh("pages") {
        val list = session.indexer.listIndexedPages()
        val chunks = session.namespace?.takeIf { session.store.exists(it) }?.let { session.store.count(it) } ?: 0
        withContext(guiDispatcher) {
            pages = list; chunkCount = chunks
            refreshPagesTree()
            status.invalidate()
        }
    }

    private fun refreshPagesTree() {
        pagesTree.roots = PagesModel.build(pages, pal, pagesFilter)
        if (!pagesFilter.isNullOrEmpty()) pagesTree.expandAll()
        pagesTree.emptyText = when {
            session.namespace == null -> Messages.SELECT_NAMESPACE
            pagesFilter != null -> "No pages match"
            else -> "Nothing indexed yet"
        }
    }

    // ---------- keys ----------

    private fun focusIsText() = window.focusedInteractable is TextBox

    private fun wireKeys() {
        nsPane.onEnter = { useNamespace(it) }
        nsPane.keys['n'] = { newNamespace() }
        nsPane.keys['d'] = { it?.let(::deleteNamespace) }

        docPane.keys['u'] = { openUpload() }
        docPane.keys['d'] = { d -> d?.let { deleteDocument(it.name) } }
        docPane.keys['v'] = { d -> d?.let { viewDocument(it) } }
        docPane.onEnter = { viewDocument(it) }
        docPane.keys['o'] = { d -> d?.let { session.documents.storedFile(it.name)?.let { f -> open(f.toString()) } } }
        docPane.keys['r'] = { d -> d?.let { reindex(it.name) } }
        docPane.keys['R'] = { reindexAll() }

        pagesTree.onActivate = { n -> n.value?.let { openViewer(it.url) } }
        pagesTree.keys['v'] = { n -> n?.value?.let { openViewer(it.url) } }
        pagesTree.keys['o'] = { n -> n?.value?.let { openPageExternally(it.url) } }
        pagesTree.keys['y'] = { n -> n?.value?.let { copy(it.url) } }
        pagesTree.keys['f'] = { filterPages() }
        pagesTree.keys['C'] = { clearIndex() }

        window.addWindowListener(object : WindowListenerAdapter() {
            override fun onInput(basePane: Window, k: KeyStroke, deliverEvent: AtomicBoolean) {
                if (k is MouseAction && handleDrag(k)) { deliverEvent.set(false); return }
                if (handleGlobal(k)) deliverEvent.set(false)
            }

            override fun onResized(window: Window, oldSize: TerminalSize?, newSize: TerminalSize) {
                checkSize(newSize)
            }
        })
    }

    /**
     * Mouse drag on a divider resizes panels: the vertical separator sets the sidebar width,
     * the Documents title row sets the Namespaces height, the Indexed Pages title row sets the
     * Documents height. Returns true if the event was consumed.
     */
    fun handleDrag(m: MouseAction): Boolean {
        val pos = m.position
        when (m.actionType) {
            MouseActionType.CLICK_DOWN -> {
                if (!sidebarVisible || window.component !== root) return false
                drag = when {
                    sidebarSeparator.globalPosition?.let { sep -> pos.row >= sep.row && kotlin.math.abs(pos.column - sep.column) <= 1 } == true ->
                        Drag.SIDEBAR
                    pos.column < sidebarWidth && pos.row == docPane.globalPosition?.row -> Drag.NAMESPACES
                    pos.column < sidebarWidth && pos.row == pagesTree.globalPosition?.row -> Drag.DOCUMENTS
                    else -> null
                }
                return drag != null
            }
            MouseActionType.DRAG -> {
                when (drag ?: return false) {
                    // The separator sits one gap column right of the sidebar's last column.
                    Drag.SIDEBAR -> setSidebarWidth(pos.column - 1)
                    Drag.NAMESPACES -> resizePane(nsPane, pos.row)
                    Drag.DOCUMENTS -> resizePane(docPane, pos.row)
                }
                return true
            }
            MouseActionType.CLICK_RELEASE -> {
                if (drag == null) return false
                drag = null
                state.update { it.copy(sidebarWidth = sidebarWidth, namespacesRows = nsPane.pinnedRows, documentsRows = docPane.pinnedRows) }
                return true
            }
            else -> return false
        }
    }

    /** Sets [pane]'s body rows so its bottom edge lands just above [row], keeping room for the Pages tree. */
    private fun resizePane(pane: ListPane<*>, row: Int) {
        val top = pane.globalPosition?.row ?: return
        val wanted = row - top - 1 - pane.footerHeight - SIDEBAR_GAP
        val current = pane.pinnedRows ?: (pane.size.rows - 1 - pane.footerHeight)
        val pagesRoom = pagesTree.size.rows - MIN_PAGES_ROWS
        val max = current + maxOf(0, pagesRoom)
        val rows = wanted.coerceIn(1, maxOf(1, max))
        if (rows != pane.pinnedRows) {
            pane.pinnedRows = rows
            sidebar.invalidate()
        }
    }

    /** Global keys (tui: Global keys). Returns true if consumed. */
    fun handleGlobal(k: KeyStroke): Boolean {
        val text = focusIsText()
        val ch = if (k.keyType == KeyType.Character) k.character else null
        when {
            ch != null && k.isAltDown && ch in '1'..'4' -> selectTool(ch - '1')
            ch != null && !k.isAltDown && !k.isCtrlDown && !text && ch in '1'..'4' -> selectTool(ch - '1')
            ch == '/' && !text && !k.isCtrlDown -> window.focusedInteractable = input
            ch == 'p' && k.isCtrlDown -> openPalette()
            ch == 'b' && k.isCtrlDown -> toggleSidebar()
            ch == '[' && !text -> { setSidebarWidth(sidebarWidth - 2); state.update { it.copy(sidebarWidth = sidebarWidth) } }
            ch == ']' && !text -> { setSidebarWidth(sidebarWidth + 2); state.update { it.copy(sidebarWidth = sidebarWidth) } }
            ch == 'r' && k.isCtrlDown -> refreshAll()
            ch == 't' && k.isCtrlDown -> toggleTheme()
            ch == 'l' && k.isCtrlDown -> history.clear()
            (ch == 'q' || ch == 'c') && k.isCtrlDown -> quit()
            k.keyType == KeyType.F1 || (ch == '?' && !text) -> showHelp()
            k.keyType == KeyType.Escape -> {
                val f = window.focusedInteractable
                if (currentOperation?.isActive == true && (f === input || f === history || f === resultsField || f === depthField)) {
                    currentOperation?.cancel()
                } else {
                    window.focusedInteractable = history
                }
            }
            else -> return false
        }
        return true
    }

    fun selectTool(i: Int) {
        tabBar.select(i)
        window.focusedInteractable = input
    }

    fun quit() {
        if (currentOperation?.isActive == true &&
            !Dialogs.confirm(gui, "Quit", "An operation is running. Quit anyway?")
        ) return
        currentOperation?.cancel()
        state.flush()
        window.close()
    }

    private fun showHelp() = Dialogs.message(gui, "Help", HELP)

    private fun openPalette() {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        Tool.entries.forEachIndexed { i, t -> actions += "Tool: ${t.label}" to { selectTool(i) } }
        actions += "New namespace" to { newNamespace() }
        session.namespace?.let { ns -> actions += "Delete namespace: $ns" to { deleteNamespace(ns) } }
        actions += "Upload documents" to { openUpload() }
        actions += "Re-index all documents" to { reindexAll() }
        actions += "Clear index" to { clearIndex() }
        actions += "Filter pages" to { filterPages() }
        actions += "Refresh" to { refreshAll() }
        actions += "Toggle theme" to { toggleTheme() }
        actions += "Toggle sidebar" to { toggleSidebar() }
        actions += "Clear history" to { history.clear() }
        actions += "Help" to { showHelp() }
        actions += "Quit" to { quit() }
        namespaces.forEach { n -> actions += "Switch namespace: $n" to { useNamespace(n) } }
        gui.addWindow(CommandPalette(actions))
    }

    // ---------- namespaces ----------

    fun useNamespace(name: String) {
        when (val r = session.namespaces.use(name)) {
            is Result.Ok -> {
                state.update { it.copy(lastNamespace = session.namespace) }
                pagesFilter = null
                refreshAll()
                header.invalidate()
                updateMessage()
            }
            is Result.Err -> flash(r.message, true)
        }
    }

    private fun newNamespace() {
        val name = Dialogs.input(gui, "New namespace", "Name (3-63 chars, letters, digits, - and _):") { session.namespaces.validate(it) }
            ?: return
        when (val r = session.namespaces.create(name)) {
            is Result.Ok -> {
                state.update { it.copy(lastNamespace = session.namespace) }
                flash(r.value)
                refreshAll()
                updateMessage()
            }
            is Result.Err -> flash(r.message, true)
        }
    }

    private fun deleteNamespace(name: String) {
        if (!Dialogs.confirm(gui, "Delete namespace", "Delete namespace \"$name\"? This removes all indexed data and uploaded files.")) return
        scope.launch {
            val r = session.namespaces.delete(name)
            withContext(guiDispatcher) {
                when (r) { is Result.Ok -> flash(r.value); is Result.Err -> flash(r.message, true) }
                if (session.namespace == null) state.update { it.copy(lastNamespace = null) }
                refreshAll()
            }
        }
    }

    // ---------- documents ----------

    private fun requireNs(): Boolean {
        if (session.namespace != null) return true
        flash(Messages.SELECT_NAMESPACE, true)
        return false
    }

    private fun openUpload() {
        if (!requireNs()) return
        lateinit var dialog: UploadDialog
        dialog = UploadDialog(pal) { files, setStatus ->
            scope.launch {
                files.forEachIndexed { i, f ->
                    withContext(guiDispatcher) { setStatus(i, "indexing ${f.fileName}", null) }
                    val r = try {
                        session.documents.uploadPath(f)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.error(e) { "upload failed" }
                        Result.Err(e.message ?: e.javaClass.simpleName)
                    }
                    withContext(guiDispatcher) {
                        when (r) { is Result.Ok -> setStatus(i, r.value, true); is Result.Err -> setStatus(i, r.message, false) }
                    }
                }
                withContext(guiDispatcher) { refreshDocuments(); refreshPages() }
            }
        }
        gui.addWindow(dialog)
    }

    private fun deleteDocument(name: String) {
        if (!Dialogs.confirm(gui, "Delete document", "Delete \"$name\"? Its search entries will be removed.")) return
        scope.launch {
            val r = session.documents.delete(name)
            withContext(guiDispatcher) {
                when (r) { is Result.Ok -> flash(r.value); is Result.Err -> flash(r.message, true) }
                refreshDocuments(); refreshPages()
            }
        }
    }

    private fun viewDocument(d: DocumentInfo) {
        val ns = session.namespace ?: return
        openViewer("file://$ns/${d.name}", binary = d.name.substringAfterLast('.').lowercase() in setOf("pdf", "docx", "xlsx"))
    }

    private fun reindex(name: String) {
        val entry = HistoryEntry(EntryKind.REINDEX, name)
        runOperation("Re-index $name", entry) {
            val r = session.documents.reindex(name) { entry.reindexLines += it; requestRedraw() }
            finishReindex(entry, r)
        }
    }

    private fun reindexAll() {
        if (!requireNs()) return
        val ns = session.namespace!!
        if (!Dialogs.confirm(gui, "Re-index", "Re-index all ${documents.size} documents in \"$ns\"?")) return
        val entry = HistoryEntry(EntryKind.REINDEX, "all documents in $ns")
        runOperation("Re-index all", entry) {
            val r = session.documents.reindex(null) { entry.reindexLines += it; requestRedraw() }
            finishReindex(entry, r)
        }
    }

    private fun finishReindex(entry: HistoryEntry, r: Result<scraper.core.files.ReindexReport>) {
        when (r) {
            is Result.Ok -> {
                entry.reindexOk = r.value.ok; entry.reindexTotal = r.value.total
                if (r.value.total != 1 || r.value.lines.isEmpty()) entry.resultText = r.value.text.lines().last()
                entry.state = EntryState.DONE
            }
            is Result.Err -> { entry.error = r.message; entry.state = EntryState.ERROR }
        }
    }

    // ---------- pages ----------

    private fun filterPages() {
        val q = Dialogs.input(gui, "Filter pages", "Substring of URL (empty clears):", pagesFilter ?: "") ?: return
        pagesFilter = q.trim().ifEmpty { null }
        refreshPagesTree()
    }

    private fun clearIndex() {
        if (!requireNs()) return
        val ns = session.namespace!!
        if (!Dialogs.confirm(gui, "Clear index",
                "Clear all indexed content in \"$ns\"? Uploaded files stay on disk; press R in Documents to re-index them.")
        ) return
        scope.launch {
            val r = session.indexer.clearIndex()
            withContext(guiDispatcher) {
                when (r) { is Result.Ok -> flash(r.value); is Result.Err -> flash(r.message, true) }
                refreshDocuments(); refreshPages()
            }
        }
    }

    private fun openPageExternally(url: String) {
        if (url.startsWith("file://")) {
            session.documents.storedFile(url.substringAfterLast('/'))?.let { open(it.toString()) }
        } else open(url)
    }

    private fun open(target: String) { SystemOps.open(target)?.let { flash(it, true) } }

    private fun copy(text: String) {
        val msg = SystemOps.copy(text)
        flash(msg, msg.startsWith("No clipboard"))
    }

    fun openViewer(url: String, binary: Boolean = false) {
        scope.launch {
            val recs = session.indexer.recordsFor(url)
            withContext(guiDispatcher) {
                if (recs.isEmpty()) { flash("Not indexed: $url", true); return@withContext }
                val isBinary = binary || url.startsWith("file://") && url.substringAfterLast('.').lowercase() in setOf("pdf", "docx", "xlsx")
                gui.addWindow(Viewer(pal, url, recs, isBinary, { openPageExternally(url) }, { copy(url) }))
            }
        }
    }

    // ---------- tools ----------

    private fun addInputHistory(t: Tool, value: String) {
        state.update { s ->
            val list = (s.inputHistory[t.key].orEmpty().filter { it != value } + value).takeLast(50)
            s.copy(inputHistory = s.inputHistory + (t.key to list))
        }
    }

    fun submit(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        if (currentOperation?.isActive == true) return
        val t = tool
        if (t.needsNamespace && session.namespace == null) { updateMessage(); flash(Messages.SELECT_NAMESPACE, true); return }
        if (t.isUrl && !(q.startsWith("http://") || q.startsWith("https://"))) {
            updateMessage("Enter a URL starting with http:// or https://")
            return
        }
        updateMessage()
        addInputHistory(t, q)
        input.text = ""
        val depth = (depthField.text.toIntOrNull() ?: 2).coerceIn(1, 10).also { depthField.text = it.toString() }
        val mode = renderMode
        when (t) {
            Tool.SEARCH -> {
                val n = (resultsField.text.toIntOrNull() ?: 5).coerceIn(1, 50).also { resultsField.text = it.toString() }
                val e = HistoryEntry(EntryKind.SEARCH, q)
                runOperation("Search", e) {
                    when (val r = session.search.searchDocs(q, n)) {
                        is Result.Ok -> { e.search = r.value; e.state = EntryState.DONE }
                        is Result.Err -> { e.error = r.message; e.state = EntryState.ERROR }
                    }
                }
            }
            Tool.INDEX_PAGE -> {
                val e = HistoryEntry(EntryKind.INDEX_PAGE, q)
                runOperation("Index Page", e, refreshAfter = true) {
                    val r = session.indexer.indexPage(q, mode)
                    when (r) {
                        is Result.Ok -> { e.resultText = r.value }
                        is Result.Err -> { e.resultText = r.message; e.resultIsError = true }
                    }
                    e.state = EntryState.DONE
                }
            }
            Tool.INDEX_TREE -> {
                val force = forceBox.isChecked
                val e = HistoryEntry(EntryKind.INDEX_TREE, q, depth)
                runOperation("Index Tree", e, refreshAfter = true) {
                    val r = session.indexer.indexTree(q, depth, force, mode) { line -> e.progress(line); requestRedraw() }
                    when (r) {
                        is Result.Ok -> e.resultText = r.value
                        is Result.Err -> { e.resultText = r.message; e.resultIsError = true }
                    }
                    e.state = EntryState.DONE
                }
            }
            Tool.DISCOVER -> {
                val e = HistoryEntry(EntryKind.DISCOVER, q, depth)
                runOperation("Discover", e) {
                    session.indexer.discoverLinks(q, depth, mode) { e.links += it; requestRedraw() }
                    e.state = EntryState.DONE
                }
            }
        }
    }

    /** Runs one user operation as [currentOperation] (tui: Single running operation). */
    private fun runOperation(name: String, entry: HistoryEntry, refreshAfter: Boolean = false, block: suspend () -> Unit) {
        if (currentOperation?.isActive == true) { flash("Another operation is running", true); return }
        history.add(entry)
        operationName = name
        input.isReadOnly = true
        val ticker = scope.launch {
            while (isActive) { delay(100); withContext(guiDispatcher) { status.invalidate(); history.invalidate() } }
        }
        currentOperation = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                entry.state = EntryState.CANCELLED
            } catch (e: Exception) {
                log.error(e) { "$name failed" }
                entry.error = e.message ?: e.javaClass.simpleName
                entry.state = EntryState.ERROR
            } finally {
                ticker.cancel()
                scope.launch(guiDispatcher) {
                    operationName = null
                    input.isReadOnly = false
                    history.invalidate(); status.invalidate()
                    if (refreshAfter || entry.kind == EntryKind.REINDEX) { refreshDocuments(); refreshPages() }
                    if (entry.state == EntryState.ERROR && entry.error != null) flash(entry.error!!, true)
                }
            }
        }
    }

    val isOperationRunning: Boolean get() = currentOperation?.isActive == true

    companion object {
        private const val MIN_PAGES_ROWS = 4
        /** Blank rows between the sidebar panes. */
        private const val SIDEBAR_GAP = 1
        val HELP = """
            Global
              tab / shift+tab   cycle focus      alt+1..4 / 1..4   select tool
              /                 focus input      ctrl+p            command palette
              ctrl+b            toggle sidebar   [ / ]             shrink / grow sidebar
              mouse drag        sidebar edge or pane titles (Documents, Indexed Pages) to resize
              ctrl+r            refresh          ctrl+t            toggle theme
              escape            cancel / focus history
              ? / F1            help             ctrl+q / ctrl+c   quit
            Namespaces          enter use · n new · d delete
            Documents           u upload · d delete · enter/v view · o open · r re-index · R re-index all
            Indexed Pages       →/l expand · ←/h collapse · enter/v view · o open · y copy · f filter · C clear
            History             ↑/↓ move · space/enter toggle · tab URLs · o open · y copy · v view · x remove · ctrl+l clear
            Viewer              esc close · o open · y copy · / find · n/N next/prev · PgUp/PgDn/g/G scroll
        """.trimIndent()
    }
}
