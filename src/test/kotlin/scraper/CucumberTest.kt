package scraper

import io.cucumber.junit.platform.engine.Constants.FILTER_TAGS_PROPERTY_NAME
import io.cucumber.junit.platform.engine.Constants.GLUE_PROPERTY_NAME
import io.cucumber.junit.platform.engine.Constants.PLUGIN_PROPERTY_NAME
import org.junit.platform.suite.api.ConfigurationParameter
import org.junit.platform.suite.api.IncludeEngines
import org.junit.platform.suite.api.SelectClasspathResource
import org.junit.platform.suite.api.Suite

/**
 * Runs the Gherkin features in src/test/resources/features as part of `./gradlew test`.
 * Scenarios tagged @drift document a known mismatch between spec and code that awaits a decision;
 * they are skipped so the build stays green, and show as "not run" in the spec-coverage report.
 */
@Suite
@IncludeEngines("cucumber")
@SelectClasspathResource("features")
@ConfigurationParameter(key = GLUE_PROPERTY_NAME, value = "scraper.steps")
@ConfigurationParameter(key = FILTER_TAGS_PROPERTY_NAME, value = "not @drift")
@ConfigurationParameter(key = PLUGIN_PROPERTY_NAME, value = "pretty, html:build/reports/cucumber/index.html, message:build/reports/cucumber/messages.ndjson")
class CucumberTest
