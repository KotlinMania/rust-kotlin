package io.github.kotlinmania.rustkotlin

/**
 * Ownership-aware stale-output detection for in-place batch regeneration.
 *
 * When a Rust source is retranslated and its split layout changes (for example a
 * `lib.rs` module root whose declarations used to be emitted as `MmapOptions.kt`
 * are now emitted as `Memmap2Structs.kt`), the previous split Kotlin sources are
 * left on disk next to the new ones. Both files then declare the same symbols and
 * the port fails to compile with duplicate-declaration errors.
 *
 * This module computes the set of `.kt` outputs that are superseded by a fresh
 * generation run. A stale file must identify the same Rust source or test
 * as a file written to that directory in this run. The decision is pure and side
 * effect free so it can be unit-tested in isolation; the actual deletion is
 * performed by the CLI integration layer ([CliArtifactWriter]).
 *
 * Paths are compared verbatim after normalization by the caller; no filesystem
 * access happens inside [findSupersededKotlinOutputs].
 */
internal data class SupersededKotlinOutput(
    val path: String,
    val reason: String,
)

/**
 * Identify superseded Kotlin outputs among [candidateKtPaths].
 *
 * A candidate is superseded when ALL of the following hold:
 *  - it was not (re)written during this run ([writtenThisRun]),
 *  - its content is readable via [readKt] (it still exists on disk), and
 *  - it is not manual-protected ([isManualProtectedContent]), and
 *  - it has a `port-lint` source or test marker matching a regenerated sibling.
 *
 * Files that are written this run, unreadable, or marked manual are retained
 * (omitted from the result). The returned list preserves the iteration order of
 * [candidateKtPaths] for deterministic, reproducible cleanup reporting.
 */
internal fun findSupersededKotlinOutputs(
    writtenThisRun: Set<String>,
    candidateKtPaths: Set<String>,
    readKt: (String) -> String?,
): List<SupersededKotlinOutput> {
    if (candidateKtPaths.isEmpty()) return emptyList()
    val regeneratedOrigins =
        writtenThisRun
            .mapNotNull { path ->
                readKt(path)?.let(::outputOrigin)?.let { path.substringBeforeLast('/') to it }
            }.toSet()
    val superseded = mutableListOf<SupersededKotlinOutput>()
    for (path in candidateKtPaths) {
        if (path in writtenThisRun) continue
        val content = readKt(path) ?: continue
        if (isManualProtectedContent(content)) continue
        val origin = outputOrigin(content) ?: continue
        if ((path.substringBeforeLast('/') to origin) !in regeneratedOrigins) continue
        superseded +=
            SupersededKotlinOutput(
                path = path,
                reason = "superseded split output: a sibling with the same Rust origin was regenerated",
            )
    }
    return superseded
}

private fun outputOrigin(content: String): String? =
    content
        .lineSequence()
        .map(String::trim)
        .takeWhile { !it.startsWith("package ") }
        .firstOrNull {
            it.endsWith(".rs") &&
                (it.startsWith("// port-lint: source ") || it.startsWith("// port-lint: tests "))
        }
