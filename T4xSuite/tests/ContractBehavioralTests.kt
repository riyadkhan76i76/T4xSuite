package dev.t4xsuite.tests

import java.io.File
import java.util.concurrent.Executors

/** One JVM, with the same behavioral suites and real loopback/TLS fixtures. */
fun main() {
    runNativeCoreTests()
    runNativeVpnTests()
    runReactorTests()
    runCoreTests()
    dev.t4xsuite.contracts.browsersource.runTests()
    dev.t4xsuite.contracts.hub.runTests() // HubTestsKt: pure Kotlin, bounded local fixtures.
    val exports = File("build/test-exports").apply { mkdirs() }
    for (name in listOf("export.sh", "export.py", "body.bin")) File(exports, name).delete()
    // Overlap the existing 150ms Intruder pacing waits with the other suites.
    // This HTTP-only fixture does not touch the sequential TLS trust contexts.
    val worker = Executors.newSingleThreadExecutor()
    try {
        val workbench = worker.submit { dev.t4xsuite.contracts.workbench.runTests(arrayOf(exports.path)) }
        runProxyTests()
        runSitemapTests()
        dev.t4xsuite.contracts.matchreplace.runTests() // MatchReplaceTestsKt: ordered edits and live HTTP/TLS.
        runVpnCaptureTests()
        dev.t4xsuite.contracts.historyresponse.runTests()
        dev.t4xsuite.contracts.updaterendering.runTests()
        dev.t4xsuite.contracts.appupdategate.runTests()
        dev.t4xsuite.contracts.proxyhistory.runTests()
        dev.t4xsuite.contracts.sessionclose.runTests()
        dev.t4xsuite.contracts.repeaterpad.runTests()
        dev.t4xsuite.contracts.repeaterbehavior.runTests()
        dev.t4xsuite.contracts.httpvisual.runTests()
        dev.t4xsuite.contracts.aiattachment.runTests()
        dev.t4xsuite.contracts.airendering.runTests()
        dev.t4xsuite.contracts.aitable.runTests()
        dev.t4xsuite.contracts.appscope.runTests()
        workbench.get(90, java.util.concurrent.TimeUnit.SECONDS)
    } finally {
        worker.shutdownNow()
    }
    println("PASS all JVM suites (13 migrated behavioral harnesses, one compilation/JVM)")
}
