package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Focused regression for the stale-split-output cleanup (defect 2).
 *
 * Reproduces the memmap2 scenario: a previous in-place run emitted
 * `MmapOptions.kt`; a fresh run emits `Memmap2Structs.kt` for the same source
 * and must NOT leave `MmapOptions.kt` on disk, while an independent/manual/user
 * file in the same output directory is retained.
 */
class StaleOutputCleanupTest {
    private val memmap2Dir = "/proj/src/common/commonMain/kotlin/io/github/kotlinmania/memmap2"

    /** A freshly generated chunk — must be retained. */
    private val structsPath = "$memmap2Dir/Memmap2Structs.kt"
    private val structsContent =
        "// port-lint: source mapping.rs\npackage io.github.kotlinmania.memmap2\n\nclass Memmap2Structs\n"

    /** A previous split output no longer produced — superseded, must be removed. */
    private val staleOptionsPath = "$memmap2Dir/MmapOptions.kt"
    private val staleOptionsContent =
        "// port-lint: source mapping.rs\npackage io.github.kotlinmania.memmap2\n\nclass MmapOptions\n"

    /** An independent user file marked manual — must always be retained. */
    private val manualPath = "$memmap2Dir/ManualExtensions.kt"
    private val manualContent =
        "// rust-kotlin: manual\n// port-lint: source mapping.rs\npackage io.github.kotlinmania.memmap2\n\nfun extra() {}\n"

    private fun reader(paths: Map<String, String>): (String) -> String? = { p -> paths[p] }

    @Test
    fun flagsStaleSplitOutputNotRegeneratedThisRun() {
        val written = setOf(structsPath)
        val candidates = setOf(structsPath, staleOptionsPath, manualPath)
        val paths = mapOf(structsPath to structsContent, staleOptionsPath to staleOptionsContent, manualPath to manualContent)

        val superseded = findSupersededKotlinOutputs(written, candidates, reader(paths))

        assertEquals(1, superseded.size, "only the stale non-manual file should be flagged")
        assertEquals(staleOptionsPath, superseded.single().path)
        assertTrue(superseded.single().reason.contains("superseded"), "reason should explain supersession")
    }

    @Test
    fun retainsManualProtectedUserFiles() {
        val written = setOf(structsPath)
        val candidates = setOf(structsPath, staleOptionsPath, manualPath)
        val paths = mapOf(structsPath to structsContent, staleOptionsPath to staleOptionsContent, manualPath to manualContent)

        val superseded = findSupersededKotlinOutputs(written, candidates, reader(paths))

        assertTrue(superseded.none { it.path == manualPath }, "manual-protected file must be retained")
    }

    @Test
    fun retainsUnmarkedFilesAndDifferentSourceOrTestOutputs() {
        val paths =
            mapOf(
                structsPath to structsContent,
                "$memmap2Dir/MemmapError.kt" to "package io.github.kotlinmania.memmap2\n",
                "$memmap2Dir/Advice.kt" to "// port-lint: source advice.rs\npackage io.github.kotlinmania.memmap2\n",
                "$memmap2Dir/MappingTest.kt" to "// port-lint: tests mapping.rs\npackage io.github.kotlinmania.memmap2\n",
            )

        assertTrue(findSupersededKotlinOutputs(setOf(structsPath), paths.keys, reader(paths)).isEmpty())
    }

    @Test
    fun retainsEverythingWrittenThisRun() {
        // Both old and new files are rewritten this run (no layout change) → nothing stale.
        val written = setOf(structsPath, staleOptionsPath)
        val candidates = setOf(structsPath, staleOptionsPath, manualPath)
        val paths = mapOf(structsPath to structsContent, staleOptionsPath to staleOptionsContent, manualPath to manualContent)

        val superseded = findSupersededKotlinOutputs(written, candidates, reader(paths))

        assertTrue(superseded.isEmpty(), "files rewritten this run are not stale")
    }

    @Test
    fun skipsUnreadableCandidates() {
        val written = setOf(structsPath)
        val candidates = setOf(structsPath, "$memmap2Dir/Gone.kt")
        val paths = mapOf(structsPath to structsContent) // Gone.kt is unreadable

        val superseded = findSupersededKotlinOutputs(written, candidates, reader(paths))

        assertTrue(superseded.isEmpty(), "unreadable candidates are skipped, not flagged")
    }

    @Test
    fun emptyCandidateSetProducesNoSupersededOutputs() {
        val superseded = findSupersededKotlinOutputs(setOf(structsPath), emptySet(), reader(emptyMap()))
        assertTrue(superseded.isEmpty())
    }
}
