package scraper.steps

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.coroutines.runBlocking
import scraper.TestSession
import scraper.core.DataDirs
import scraper.core.Result
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Steps for features/namespaces.feature. */
class NamespaceSteps(private val w: World) {
    private var other: TestSession? = null
    private val env = mutableMapOf<String, String>()
    private var resolved: DataDirs? = null

    private val namespaces get() = w.t.session.namespaces

    // ---------- Given ----------

    @Given("namespaces {string} and {string} exist")
    fun namespacesExist(a: String, b: String) {
        CommonSteps(w).namespaceExists(a)
        CommonSteps(w).namespaceExists(b)
    }

    @Given("namespace {string} has an uploaded file {string}")
    fun uploadedFile(ns: String, file: String) {
        w.t.dirs.uploads(ns).createDirectories().resolve(file).writeText("x")
    }

    @Given("the index directory has a folder {string} without namespace.json")
    fun strayFolder(name: String) {
        w.t.dirs.index.resolve(name).createDirectories()
    }

    @Given("a second process sharing the data directory has {string} active")
    fun secondProcess(name: String) {
        val second = w.otherProcess()
        assertEquals(Result.Ok("Using namespace '$name'."), second.session.namespaces.use(name))
        other = second
    }

    @Given("environment variable {word} is {string}")
    fun envVar(key: String, value: String) {
        env[key] = value
    }

    // ---------- When ----------

    @When("I create namespace {string}")
    fun create(name: String) = w.record(namespaces.create(name))

    @When("I use namespace {string}")
    fun use(name: String) = w.record(namespaces.use(name))

    @When("I delete namespace {string}")
    fun delete(name: String) = w.record(namespaces.delete(name))

    @When("I index page {string}")
    fun indexPage(url: String) = w.record(runBlocking { w.t.session.indexer.indexPage(url) })

    @When("the data directory is resolved without --data-dir")
    fun resolveDataDir() {
        resolved = DataDirs.resolve(null) { env[it] }
    }

    // ---------- Then ----------

    @Then("the active namespace is {string}")
    fun activeIs(name: String) = assertEquals(name, w.t.session.namespace)

    @Then("no namespace is active")
    fun noneActive() = assertNull(w.t.session.namespace)

    @Then("the current namespace is {string}")
    fun currentIs(text: String) = assertEquals(text, namespaces.current())

    @Then("the namespaces are {string}")
    fun namespacesAre(csv: String) = assertEquals(csv.split(", "), namespaces.list())

    @Then("no namespaces exist")
    fun noNamespaces() = assertEquals(emptyList(), namespaces.list())

    @Then("namespace {string} has a namespace.json")
    fun hasMeta(name: String) = assertTrue(w.t.dirs.index.resolve(name).resolve("namespace.json").exists())

    @Then("the index directory of {string} is gone")
    fun indexGone(name: String) = assertFalse(w.t.dirs.index.resolve(name).exists())

    @Then("the uploads directory of {string} is gone")
    fun uploadsGone(name: String) = assertFalse(w.t.dirs.uploads(name).exists())

    @Then("the second process's active namespace is still {string}")
    fun secondStill(name: String) = assertEquals(name, other!!.session.namespace)

    @Then("no HTTP request was made")
    fun noRequests() = assertEquals(emptyList(), w.routes.requests.toList())

    @Then("the data directory is {string}")
    fun dataDirIs(path: String) = assertEquals(Path.of(path), resolved!!.root)

    @Then("the index directory is {string}")
    fun indexDirIs(path: String) = assertEquals(Path.of(path), resolved!!.index)

    @Then("the uploads directory is {string}")
    fun uploadsDirIs(path: String) = assertEquals(Path.of(path), resolved!!.uploads)
}
