package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression coverage for the Memmap2 libc-backend-selection defect: the generator previously
 * selected the shallowest external-crate subpackage (`minByOrNull { dotCount }`), so the `fuchsia`
 * backend (0 dots) won over `unix.bsd.apple` / `unix.linuxlike.linux.gnu.b64.x8664` even when an
 * explicit macOS/Linux target was pinned. The fix threads the active [CfgTargetProfile] through
 * [matchExternalSymbolPackage] as a synthetic platform affinity consumed by [SubpackageAffinityScorer].
 */
class LibcTargetBackendSelectionTest {
    private val libcNs = "io.github.kotlinmania.libc"

    private fun pkg(vararg rel: String): String =
        if (rel.isEmpty()) libcNs else "$libcNs.${rel.joinToString(".")}"

    // ---------------------------------------------------------------------------
    // cfgTargetPlatformAffinitySubpackage: target profile -> synthetic subpackage
    // ---------------------------------------------------------------------------

    @Test fun macosTargetMapsToAppleBsdAffinity() {
        assertEquals(
            "unix.bsd.apple.b64",
            cfgTargetPlatformAffinitySubpackage(CfgTargetProfile(targetOs = "macos")),
        )
    }

    @Test fun appleIosMapsToAppleBsdAffinity() {
        assertEquals(
            "unix.bsd.apple.b64.aarch64",
            cfgTargetPlatformAffinitySubpackage(CfgTargetProfile(targetOs = "ios", targetArch = "aarch64")),
        )
    }

    @Test fun linuxGnuX86_64MapsToLinuxGnuAffinity() {
        assertEquals(
            "unix.linuxlike.linux.gnu.b64.x8664",
            cfgTargetPlatformAffinitySubpackage(
                CfgTargetProfile(targetOs = "linux", targetEnv = "gnu", targetArch = "x86_64"),
            ),
        )
    }

    @Test fun linuxMuslAarch64MapsToMuslAffinity() {
        assertEquals(
            "unix.linuxlike.linux.musl.b64.aarch64",
            cfgTargetPlatformAffinitySubpackage(
                CfgTargetProfile(targetOs = "linux", targetEnv = "musl", targetArch = "aarch64"),
            ),
        )
    }

    @Test fun windowsMsvcMapsToWindowsMsvcAffinity() {
        assertEquals(
            "windows.msvc.x8664",
            cfgTargetPlatformAffinitySubpackage(
                CfgTargetProfile(targetOs = "windows", targetEnv = "msvc", targetArch = "x86_64"),
            ),
        )
    }

    @Test fun fuchsiaTargetMapsToFuchsiaAffinity() {
        assertEquals("fuchsia", cfgTargetPlatformAffinitySubpackage(CfgTargetProfile(targetOs = "fuchsia")))
    }

    @Test fun noTargetOsYieldsEmptyAffinity() {
        assertEquals("", cfgTargetPlatformAffinitySubpackage(CfgTargetProfile()))
    }

    @Test fun sharedUnixSourceResolvesTheSharedLibcDeclaration() {
        val profile = CfgTargetProfile(targetFamilies = setOf("unix"))
        assertEquals("unix", cfgTargetPlatformAffinitySubpackage(profile))
        val header =
            syntheticLibcHeader(profile).copy(
                externalCrateSymbolPackages =
                    mapOf(
                        "libc" to
                            mapOf(
                                "dup2" to listOf(pkg("fuchsia"), pkg("unix"), pkg("windows")),
                            ),
                    ),
            )
        val source = "use libc::dup2; pub fn duplicate(src: i32, dst: i32) -> i32 { unsafe { dup2(src, dst) } }"
        val output = translateRustSourceToKotlin(recognizeRust(source), header)
        assertTrue(output.contains("import $libcNs.unix.dup2"), output)
    }

    // ---------------------------------------------------------------------------
    // matchExternalSymbolPackage: target-aware backend selection
    // ---------------------------------------------------------------------------

    private val mapConstants: List<String> =
        listOf(
            pkg("fuchsia"),
            pkg("unix", "bsd", "apple"),
            pkg("unix", "bsd", "freebsdlike"),
            pkg("unix", "linuxlike", "android"),
            pkg("unix", "linuxlike", "linux", "gnu", "b64", "x8664"),
            pkg("unix", "linuxlike", "linux", "musl", "b64", "x8664"),
        )

    @Test fun selectsAppleBackendForMacosTarget() {
        assertEquals(
            pkg("unix", "bsd", "apple"),
            matchExternalSymbolPackage("libc", libcNs, "", mapConstants, targetAffinityCur = "unix.bsd.apple.b64"),
        )
    }

    @Test fun selectsLinuxGnuBackendForLinuxGnuTarget() {
        assertEquals(
            pkg("unix", "linuxlike", "linux", "gnu", "b64", "x8664"),
            matchExternalSymbolPackage(
                "libc",
                libcNs,
                "",
                mapConstants,
                targetAffinityCur = "unix.linuxlike.linux.gnu.b64.x8664",
            ),
        )
    }

    @Test fun selectsLinuxMuslBackendForLinuxMuslTarget() {
        assertEquals(
            pkg("unix", "linuxlike", "linux", "musl", "b64", "x8664"),
            matchExternalSymbolPackage(
                "libc",
                libcNs,
                "",
                mapConstants,
                targetAffinityCur = "unix.linuxlike.linux.musl.b64.x8664",
            ),
        )
    }

    @Test fun selectsFuchsiaBackendForFuchsiaTarget() {
        assertEquals(
            pkg("fuchsia"),
            matchExternalSymbolPackage("libc", libcNs, "", mapConstants, targetAffinityCur = "fuchsia"),
        )
    }

    @Test fun preservesShallowestWhenNoTargetPinned() {
        // Legacy behaviour: no target affinity -> shallowest subpackage (fuchsia, 0 dots).
        assertEquals(
            pkg("fuchsia"),
            matchExternalSymbolPackage("libc", libcNs, "", mapConstants, targetAffinityCur = ""),
        )
    }

    @Test fun selectsBsdSharedBackendForMacosWhenSymbolIsBsdShared() {
        // madvise lives in the BSD-shared package (unix.bsd), not the apple-specific subtree.
        val bsdShared =
            listOf(
                pkg("fuchsia"),
                pkg("unix", "bsd"),
                pkg("unix", "linuxlike"),
            )
        assertEquals(
            pkg("unix", "bsd"),
            matchExternalSymbolPackage("libc", libcNs, "", bsdShared, targetAffinityCur = "unix.bsd.apple.b64"),
        )
    }

    @Test fun neverSelectsFuchsiaForAppleOrLinuxTargets() {
        val macosPicked =
            matchExternalSymbolPackage(
                "libc",
                libcNs,
                "",
                mapConstants,
                targetAffinityCur = "unix.bsd.apple.b64",
            )
        assertNotNull(macosPicked)
        assertFalse(macosPicked.contains("fuchsia"))

        val linuxPicked =
            matchExternalSymbolPackage(
                "libc",
                libcNs,
                "",
                mapConstants,
                targetAffinityCur = "unix.linuxlike.linux.gnu.b64.x8664",
            )
        assertNotNull(linuxPicked)
        assertFalse(linuxPicked.contains("fuchsia"))
    }

    // ---------------------------------------------------------------------------
    // Integration: translateRustSourceToKotlin with a synthetic libc catalog
    // exercises the wiring through resolveExternalDepReexportPkg /
    // resolveIndexedExternalSymbol, not just the pure selection function.
    // ---------------------------------------------------------------------------

    private fun syntheticLibcHeader(target: CfgTargetProfile): FileHeaderContext =
        FileHeaderContext(
            portLintSourcePath = "unix/bsd/apple.rs",
            packageName = "io.github.kotlinmania.memmap2",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.memmap2",
            crateNamespaces =
                mapOf(
                    "libc" to libcNs,
                    "core" to "io.github.kotlinmania.rustlang.core",
                ),
            externalCrateSymbolPackages =
                mapOf(
                    "libc" to
                        mapOf(
                            // Provide both the Kotlin-mapped and raw Rust spellings so the lookup hits
                            // regardless of which name form the resolver indexes by.
                            "SizeT" to mapConstants,
                            "size_t" to mapConstants,
                            "CInt" to mapConstants,
                            "c_int" to mapConstants,
                            "MAP_NORESERVE" to
                                listOf(
                                    pkg("fuchsia"),
                                    pkg("unix", "bsd", "apple"),
                                    pkg("unix", "linuxlike", "linux", "gnu", "b64", "x8664"),
                                ),
                        ),
                ),
            cfgTargetProfile = target,
        )

    @Test fun macosTargetEmitsAppleBackendImportNotFuchsia() {
        val source =
            """
            use libc::size_t;

            pub fn page_count(bytes: size_t) -> size_t {
                bytes
            }
            """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), syntheticLibcHeader(CfgTargetProfile(targetOs = "macos")))
        assertTrue(
            output.contains("io.github.kotlinmania.libc.unix.bsd.apple"),
            "expected an apple-backend libc import; output was:\n$output",
        )
        assertFalse(
            output.contains("io.github.kotlinmania.libc.fuchsia"),
            "macOS target must not emit a fuchsia-backend libc import; output was:\n$output",
        )
    }

    @Test fun linuxGnuTargetEmitsLinuxGnuBackendImportNotFuchsia() {
        val source =
            """
            use libc::size_t;

            pub fn page_count(bytes: size_t) -> size_t {
                bytes
            }
            """.trimIndent()
        val output =
            translateRustSourceToKotlin(
                recognizeRust(source),
                syntheticLibcHeader(CfgTargetProfile(targetOs = "linux", targetEnv = "gnu", targetArch = "x86_64")),
            )
        assertTrue(
            output.contains("io.github.kotlinmania.libc.unix.linuxlike.linux.gnu.b64.x8664"),
            "expected a linux/gnu/x86_64-backend libc import; output was:\n$output",
        )
        assertFalse(
            output.contains("io.github.kotlinmania.libc.fuchsia"),
            "Linux/gnu target must not emit a fuchsia-backend libc import; output was:\n$output",
        )
    }
}
