package scraper.steps

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Steps shared by several features. Step text is global in Cucumber, so each phrase lives in one place. */
class CommonSteps(private val w: World) {
    /** Gherkin {string} arguments keep backslashes; expected results may use \\n and \\t. */
    private fun unescape(s: String) = s.replace("\\n", "\n").replace("\\t", "\t")

    @After fun tearDown() = w.close()

    @Given("namespace {string} is active")
    fun namespaceIsActive(name: String) {
        w.t.session.namespaces.create(name)
    }

    @Given("namespace {string} exists")
    fun namespaceExists(name: String) {
        val before = w.t.session.namespace
        w.t.session.namespaces.create(name)
        w.t.session.namespace = before
    }

    @Given("no namespace has been selected")
    fun noNamespaceSelected() {
        w.t.session.namespace = null
    }

    @Then("the result is {string}")
    fun resultIs(expected: String) {
        assertEquals(unescape(expected), w.result ?: error("no action was run"))
    }

    @Then("the result is:")
    fun resultIsBlock(expected: String) {
        assertEquals(expected, w.result ?: error("no action was run"))
    }

    @Then("the result starts with {string}")
    fun resultStartsWith(prefix: String) {
        val r = w.result ?: error("no action was run")
        assertTrue(r.startsWith(unescape(prefix)), "expected to start with <$prefix> but was <$r>")
    }

    @Then("the result ends with {string}")
    fun resultEndsWith(suffix: String) {
        val r = w.result ?: error("no action was run")
        assertTrue(r.endsWith(unescape(suffix)), "expected to end with <$suffix> but was <$r>")
    }

    @Then("the result contains {string}")
    fun resultContains(part: String) {
        val r = w.result ?: error("no action was run")
        assertTrue(unescape(part) in r, "expected <$r> to contain <$part>")
    }

    @Then("the result does not contain {string}")
    fun resultLacks(part: String) {
        val r = w.result ?: error("no action was run")
        assertTrue(unescape(part) !in r, "expected <$r> not to contain <$part>")
    }
}
