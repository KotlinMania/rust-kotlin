package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal fun renderAndroidConstantReexportFixture(): Map<String, String> {
    val root = "/crate/src"
    val namespace = "io.github.kotlinmania.androidconstantprobe"
    val sources =
        mapOf(
            "$root/lib.rs" to
                """
                #[cfg(target_os = "android")]
                pub mod android;
                """.trimIndent(),
            "$root/android/mod.rs" to
                """
                cfg_if! {
                    if #[cfg(target_pointer_width = "64")] {
                        mod b64;
                        pub use self::b64::*;
                    }
                }

                pub const O_TMPFILE: i32 = 0o20000000 | O_DIRECTORY;
                pub fn directory_flag() -> i32 { self::b64::O_DIRECTORY }
                pub fn syscall(number: i64) -> i64 { number }
                """.trimIndent(),
            "$root/android/b64/mod.rs" to
                """
                macro_rules! f { (${'$'}item:item) => { ${'$'}item }; }

                f! { pub fn accept4() -> i64 { super::syscall(SYS_accept4) } }

                cfg_if! {
                    if #[cfg(target_arch = "x86_64")] {
                        mod x86_64;
                        pub use self::x86_64::*;
                    } else if #[cfg(target_arch = "aarch64")] {
                        mod aarch64;
                        pub use self::aarch64::*;
                    }
                }
                """.trimIndent(),
            "$root/android/b64/aarch64/mod.rs" to
                """
                pub const O_DIRECTORY: i32 = 0x4000;
                pub const SYS_accept4: i64 = 242;
                pub const UNUSED: i32 = 1;
                """.trimIndent(),
            "$root/android/b64/x86_64/mod.rs" to
                """
                pub const O_DIRECTORY: i32 = 0x10000;
                pub const SYS_accept4: i64 = 288;
                pub const UNUSED: i32 = 2;
                """.trimIndent(),
        )
    val written = linkedMapOf<String, String>()
    runSingleFileCommand(
        args = arrayOf("translate", "--recursive", "--force", "--output", "/proj", root),
        read = sources::getValue,
        readExistingOrNull = { path -> if (path == "/proj/gradle.properties") "project.namespace=$namespace\n" else sources[path] },
        write = { path, source -> written[path] = source },
        writeForce = { path, source -> written[path] = source },
        exists = written::containsKey,
        isDirectory = { it == "/proj" || it == root },
        collectRustFiles = { sources.keys.toList() },
        report = {},
        resolveRustKotlinProperties = { RustKotlinProperties(projectNamespace = namespace) },
        resolvePackageProperties = { null },
        resolveCrateMacroSources = { emptyList() },
        resolveCrateFlatFileModules = { _, _ -> emptySet() },
        resolveCrateExportSources = { emptyList() },
        resolveCrateRawAbiMetadata = { _, _, raw, split ->
            buildCrateRawAbiMetadataFromSources(sources.map { (file, source) -> file.removePrefix("$root/") to source }, raw, split)
        },
    )
    return written
}

class CfgConstantReexportsTest {
    @Test
    fun emitsOnlyTheSharedConsumersDivergentPublicConstants() {
        val output = renderAndroidConstantReexportFixture()
        val reexports = output.filterKeys { it.endsWith("/B64ConstantReexports.kt") }
        assertEquals(3, reexports.size, output.keys.joinToString("\n"))
        val shared = reexports.entries.single { "/androidNativeMain/" in it.key }.value
        val arm = reexports.entries.single { "/androidNativeArm64Main/" in it.key }.value
        val x64 = reexports.entries.single { "/androidNativeX64Main/" in it.key }.value
        assertContains(shared, "expect val O_DIRECTORY: Int")
        assertContains(shared, "expect val SYS_ACCEPT4: Long")
        for ((arch, actual) in listOf("aarch64" to arm, "x8664" to x64)) {
            assertContains(actual, "get() = io.github.kotlinmania.androidconstantprobe.android.b64.$arch.O_DIRECTORY")
            assertContains(actual, "get() = io.github.kotlinmania.androidconstantprobe.android.b64.$arch.SYS_ACCEPT4")
        }
        assertFalse(reexports.values.any { "UNUSED" in it })
        val initializer = output.entries.single { it.key.endsWith("/AndroidConstants.kt") }.value
        val function = output.entries.single { it.key.endsWith("/B64Functions.kt") }.value
        assertContains(initializer, "import io.github.kotlinmania.androidconstantprobe.android.b64.O_DIRECTORY")
        assertContains(initializer, "4194304 or O_DIRECTORY")
        assertContains(function, "syscall(SYS_ACCEPT4)")
        assertFalse(".aarch64." in initializer || ".x8664." in initializer || ".aarch64." in function || ".x8664." in function)
    }
}
