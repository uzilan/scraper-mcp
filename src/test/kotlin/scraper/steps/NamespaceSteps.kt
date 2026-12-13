package scraper.steps

import io.cucumber.java.After
import io.cucumber.java.Before
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.coroutines.runBlocking
import scraper.TestSession
import scraper.core.DataDirs
import scraper.core.Result
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Step definitions for features/namespaces.feature. Cucumber creates a new instance per scenario. */
class NamespaceSteps {
    private lateinit var dataDir: Path
    private lateinit var t: TestSession
    private var other: TestSession? = null
    private var result: Result<String>? = null
    private val env = mutableMapOf<String, String>()
    private var resolved: DataDirs? = null

    private val namespaces get() = t.session.namespaces

    @Before fun setUp() {
        dataDir = Files.createTempDirectory("scraper-cucumber")
        t = TestSession(dataDir, inMemory = false)
    }

    @After fun tearDown() {
        other?.session?.close()
        t.session.close()
        dataDir.toFile().deleteRecursively()
    }

    // ---------- Given ----------

    @Given("namespace {string} exists")
    fun namespaceExists(name: String) {
        val before = t.session.namespace
        namespaces.create(name)
        t.session.namespace = before
    }

    @Given("namespaces {string} and {string} exist")
    fun namespacesExist(a: String, b: String) {
        namespaceExists(a)
        namespaceExists(b)
    }

    @Given("namespace {string} is active")
    fun namespaceIsActive(name: String) {
        namespaces.create(name)
    }

    @Given("no namespace has been selected")
    fun noNamespaceSelected() {
        t.session.namespace = null
    }

    @Given("namespace {string} has an uploaded file {string}")
    fun uploadedFile(ns: String, file: String) {
        t.dirs.uploads(ns).createDirectories().resolve(file).writeText("x")
    }

    @Given("the index directory has a folder {string} without namespace.json")
    fun strayFolder(name: String) {
        t.dirs.index.resolve(name).createDirectories()
    }

    @Given("a second process sharing the data directory has {string} active")
    fun secondProcess(name: String) {
        val second = TestSession(dataDir, inMemory = false)
        assertEquals(Result.Ok("Using namespace '$name'."), second.session.namespaces.use(name))
        other = second
    }

    @Given("environment variable {word} is {string}")
    fun envVar(key: String, value: String) {
        env[key] = value
    }

    // ---------- When ----------

    @When("I create namespace {string}")
    fun create(name: String) {
        result = namespaces.create(name)
    }

    @When("I use namespace {string}")
    fun use(name: String) {
        result = namespaces.use(name)
    }

    @When("I delete namespace {string}")
    fun delete(name: String) {
        result = namespaces.delete(name)
    }

    @When("I index page {string}")
    fun indexPage(url: String) {
        result = runBlocking { t.session.indexer.indexPage(url) }
    }

    @When("the data directory is resolved without --data-dir")
    fun resolveDataDir() {
        resolved = DataDirs.resolve(null) { env[it] }
    }

    // ---------- Then ----------

    @Then("the result is {string}")
    fun resultIs(message: String) {
        val text = when (val r = result) {
            is Result.Ok -> r.value
            is Result.Err -> r.message
            null -> error("no action was run")
        }
        assertEquals(message, text)
    }

    @Then("the active namespace is {string}")
    fun activeIs(name: String) {
        assertEquals(name, t.session.namespace)
    }

    @Then("no namespace is active")
    fun noneActive() {
        assertNull(t.session.namespace)
    }

    @Then("the current namespace is {string}")
    fun currentIs(text: String) {
        assertEquals(text, namespaces.current())
    }

    @Then("the namespaces are {string}")
    fun namespacesAre(csv: String) {
        assertEquals(csv.split(", "), namespaces.list())
    }

    @Then("no namespaces exist")
    fun noNamespaces() {
        assertEquals(emptyList(), namespaces.list())
    }

    @Then("namespace {string} has a namespace.json")
    fun hasMeta(name: String) {
        assertTrue(t.dirs.index.resolve(name).resolve("namespace.json").exists())
    }

    @Then("the index directory of {string} is gone")
    fun indexGone(name: String) {
        assertFalse(t.dirs.index.resolve(name).exists())
    }

    @Then("the uploads directory of {string} is gone")
    fun uploadsGone(name: String) {
        assertFalse(t.dirs.uploads(name).exists())
    }

    @Then("the second process's active namespace is still {string}")
    fun secondStill(name: String) {
        assertEquals(name, other!!.session.namespace)
    }

    @Then("no HTTP request was made")
    fun noRequests() {
        assertEquals(emptyList(), t.routes.requests.toList())
    }

    @Then("the data directory is {string}")
    fun dataDirIs(path: String) {
        assertEquals(Path.of(path), resolved!!.root)
    }

    @Then("the index directory is {string}")
    fun indexDirIs(path: String) {
        assertEquals(Path.of(path), resolved!!.index)
    }

    @Then("the uploads directory is {string}")
    fun uploadsDirIs(path: String) {
        assertEquals(Path.of(path), resolved!!.uploads)
    }
}
