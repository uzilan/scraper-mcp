plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

group = "scraper"
version = "0.1.0"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.mcp.sdk)
    implementation(libs.jsoup)
    implementation(libs.flexmark)
    implementation(libs.flexmark.html2md)
    implementation(libs.flexmark.tables)
    implementation(libs.jtokkit)
    implementation(libs.lucene.core)
    implementation(libs.onnxruntime)
    implementation(libs.djl.tokenizers)
    implementation(libs.pdfbox)
    implementation(libs.poi.ooxml)
    implementation(libs.snakeyaml.engine)
    implementation(libs.lanterna)
    implementation(libs.clikt)
    implementation(libs.kotlin.logging)
    implementation(libs.logback)
    implementation(libs.jul.to.slf4j)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.cucumber.java)
    testImplementation(libs.cucumber.junit)
    testImplementation(libs.cucumber.picocontainer)
    testImplementation(libs.junit.suite)
    testRuntimeOnly(libs.jackson.databind) // Cucumber HTML report
    testRuntimeOnly(libs.junit.launcher)
}

val jvmFlags = listOf(
    "-Xmx1g",
    "--add-modules", "jdk.incubator.vector",
    "--enable-native-access=ALL-UNNAMED",
)

application {
    mainClass = "scraper.MainKt"
    applicationName = "scraper"
    applicationDefaultJvmArgs = jvmFlags
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

// `./gradlew specCoverage` builds the report even when tests fail, then fails if they did.
val specCoverageRequested = gradle.startParameter.taskNames.any { it == "specCoverage" || it.endsWith(":specCoverage") }

tasks.test {
    useJUnitPlatform()
    jvmArgs(jvmFlags)
    if (specCoverageRequested) ignoreFailures = true
    // The cli feature runs the generated launcher and checks the launcher's JVM flags.
    dependsOn("startScripts")
    systemProperty("scraper.startScript", layout.buildDirectory.file("scripts/scraper").get().asFile.absolutePath)
    systemProperty("scraper.jvmFlags", jvmFlags.joinToString(" "))
    // Opt-in integration tests; a provider so a changed value is not hidden by the configuration cache.
    val it = providers.environmentVariable("SCRAPER_IT").orElse("")
    inputs.property("scraperIt", it)
    doFirst { environment("SCRAPER_IT", it.get()) }
}

tasks.register<Exec>("specCoverage") {
    group = "verification"
    description = "Runs the tests, then writes the spec coverage report to build/reports/spec-coverage/index.html " +
        "(needs python3 and the openspec CLI)."
    dependsOn(tasks.test)
    workingDir = layout.projectDirectory.asFile
    commandLine("python3", ".claude/skills/spec-coverage/scripts/spec_coverage.py")
    val results = layout.buildDirectory.dir("test-results/test")
    doLast {
        val failed = results.get().asFileTree.matching { include("*.xml") }.files
            .filter { Regex("<(failure|error)[ >]").containsMatchIn(it.readText()) }
        if (failed.isNotEmpty()) throw GradleException(
            "Tests failed in ${failed.size} result file(s): " + failed.joinToString { it.name.removePrefix("TEST-").removeSuffix(".xml") } +
                ". See build/reports/tests/test/index.html (JUnit) and the spec coverage report (Cucumber).",
        )
    }
}

val generateVersion = tasks.register("generateVersion") {
    val out = layout.buildDirectory.dir("generated/version")
    val v = project.version.toString()
    inputs.property("version", v)
    outputs.dir(out)
    doLast {
        val f = out.get().file("scraper/BuildInfo.kt").asFile
        f.parentFile.mkdirs()
        f.writeText("package scraper\n\nobject BuildInfo {\n    const val VERSION = \"$v\"\n}\n")
    }
}
kotlin.sourceSets.main { kotlin.srcDir(generateVersion) }

tasks.named<CreateStartScripts>("startScripts") {
    (unixStartScriptGenerator as org.gradle.jvm.application.scripts.TemplateBasedScriptGenerator).template =
        resources.text.fromFile("src/dist-templates/unixStart.txt")
}
