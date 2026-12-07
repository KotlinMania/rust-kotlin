package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression coverage for the Memmap2 std-runtime-deficit defect: the generator previously emitted
 * phantom `io.github.kotlinmania.rustlang.std.fs.File` / `rustlang.std.os.unix.io.*` /
 * `rustlang.std.os.windows.io.*` imports for types that do not exist in the KotlinMania runtime.
 *
 * Fix policy:
 *  - `std::os::unix::io::RawFd` is faithfully `c_int` -> the real `rustlang.core.ffi.primitives.CInt`
 *    runtime type (no phantom import).
 *  - `std::fs::{File,OpenOptions,OpenOptionsExt}` and the `std::os::*::io` trait bounds
 *    (`AsRawFd`/`FromRawFd`/`IntoRawFd`/`AsRawHandle`/`FromRawHandle`/`IntoRawHandle`) plus the
 *    Windows `RawHandle` have no runtime equivalent -> a named `// port-deficit:` report is emitted
 *    and the reference is left as an honest (non-resolving) `rustlang.std.*` import rather than a
 *    silent fake.
 */
class StdRuntimeDeficitAndFfiMappingTest {
    private fun memmapHeader(target: String? = "macos"): FileHeaderContext =
        FileHeaderContext(
            portLintDirective = "none",
            packageName = "io.github.kotlinmania.memmap2",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.memmap2",
            crateNamespaces = mapOf(
                "core" to CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE,
                "std" to CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE,
            ),
            cfgTargetProfile = CfgTargetProfile(targetOs = target),
        )

    @Test fun rawFdMapsToCIntFaithfully() {
        val source = """
            use std::os::unix::io::RawFd;

            pub struct Holder {
                pub fd: RawFd,
            }
        """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertTrue(
            output.contains("CInt"),
            "std::os::unix::io::RawFd should map to the real CInt ffi type; output was:\n$output",
        )
        assertFalse(
            output.contains("rustlang.std.os.unix.io"),
            "RawFd must not emit a phantom rustlang.std.os.unix.io import; output was:\n$output",
        )
    }

    @Test fun stdFsFileEmitsNamedPortDeficit() {
        val source = """
            use std::fs::File;

            pub struct Holder {
                pub f: File,
            }
        """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertTrue(
            output.contains("port-deficit"),
            "std::fs::File (no runtime equivalent) should emit a port-deficit report; output was:\n$output",
        )
        assertTrue(
            output.contains("std::fs::File"),
            "the deficit report should name std::fs::File; output was:\n$output",
        )
    }

    @Test fun asRawFdTraitEmitsNamedPortDeficit() {
        val source = """
            use std::os::unix::io::AsRawFd;

            pub fn describe<T>(t: T) where T: AsRawFd {}
        """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertTrue(
            output.contains("port-deficit"),
            "std::os::unix::io::AsRawFd (no runtime trait equivalent) should emit a port-deficit report; output was:\n$output",
        )
        assertTrue(
            output.contains("std::os::unix::io::AsRawFd"),
            "the deficit report should name std::os::unix::io::AsRawFd; output was:\n$output",
        )
    }

    @Test fun ordinaryTranslationHasNoPortDeficitComments() {
        val source = """
            pub struct Holder {
                pub fd: i32,
            }
        """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertFalse(
            output.contains("port-deficit"),
            "a translation with no deficit symbols must not emit port-deficit comments; output was:\n$output",
        )
    }
}
