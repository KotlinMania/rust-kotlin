package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StdRuntimeDeficitAndFfiMappingTest {
    private val std = CoreIntrinsicLowering.DEFAULT_STD_NAMESPACE

    private fun memmapHeader(target: String? = "macos"): FileHeaderContext =
        FileHeaderContext(
            portLintDirective = "none",
            packageName = "io.github.kotlinmania.memmap2",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.memmap2",
            crateNamespaces =
                mapOf(
                    "core" to CoreIntrinsicLowering.DEFAULT_CORE_NAMESPACE,
                    "std" to std,
                ),
            cfgTargetProfile = CfgTargetProfile(targetOs = target),
        )

    @Test fun unixIoImportsFdReexportsFromTheirDefiningPackage() {
        val source =
            """
            use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, IntoRawFd, OwnedFd, RawFd, StdioExt};

            pub struct Holder<'fd> {
                pub fd: RawFd,
                pub owned: OwnedFd,
                pub borrowed: BorrowedFd<'fd>,
            }
            pub fn describe<T: AsFd + AsRawFd + FromRawFd + IntoRawFd + StdioExt>(_: T) {}
            """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        for (name in listOf("AsFd", "AsRawFd", "BorrowedFd", "FromRawFd", "IntoRawFd", "OwnedFd", "RawFd")) {
            assertContains(output, "import $std.os.fd.$name\n")
        }
        assertContains(output, "import $std.os.unix.io.StdioExt\n")
        assertContains(output, "fd: RawFd")
        assertFalse("CInt" in output || "port-deficit" in output, output)
    }

    @Test fun unixIoGlobImportsBothFdReexportsAndUnixDeclarations() {
        val source = "use std::os::unix::io::*; pub fn raw(fd: RawFd) -> RawFd { fd }"
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertContains(output, "import $std.os.fd.*\n")
        assertContains(output, "import $std.os.unix.io.*\n")
        assertContains(output, "fd: RawFd")
    }

    @Test fun windowsIoUsesTheSharedHandleRawAndSocketPackage() {
        val source =
            """
            use std::os::windows::io::{AsHandle, AsRawHandle, AsRawSocket, AsSocket, BorrowedHandle, BorrowedSocket,
                FromRawHandle, FromRawSocket, IntoRawHandle, IntoRawSocket, OwnedHandle, OwnedSocket, RawHandle, RawSocket};

            pub struct Holder<'a> {
                pub handle: RawHandle,
                pub socket: RawSocket,
                pub owned_handle: OwnedHandle,
                pub owned_socket: OwnedSocket,
                pub borrowed_handle: BorrowedHandle<'a>,
                pub borrowed_socket: BorrowedSocket<'a>,
            }
            pub fn handle<T: AsHandle + AsRawHandle + FromRawHandle + IntoRawHandle>(_: T) {}
            pub fn socket<T: AsSocket + AsRawSocket + FromRawSocket + IntoRawSocket>(_: T) {}
            """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader("windows"))
        for (name in listOf(
            "AsHandle",
            "AsRawHandle",
            "AsRawSocket",
            "AsSocket",
            "BorrowedHandle",
            "BorrowedSocket",
            "FromRawHandle",
            "FromRawSocket",
            "IntoRawHandle",
            "IntoRawSocket",
            "OwnedHandle",
            "OwnedSocket",
            "RawHandle",
            "RawSocket",
        )) {
            assertContains(output, "import $std.os.windows.io.$name\n")
        }
        assertFalse("port-deficit" in output, output)
    }

    @Test fun filesystemImportsKeepThePublicTypesAndPlatformExtension() {
        val source =
            """
            use std::fs::{File, OpenOptions};
            use std::os::unix::fs::OpenOptionsExt;

            pub struct Holder { pub file: File, pub options: OpenOptions }
            pub fn customize<T: OpenOptionsExt>(_: T) {}
            """.trimIndent()
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertContains(output, "import $std.fs.File\n")
        assertContains(output, "import $std.fs.OpenOptions\n")
        assertContains(output, "import $std.os.unix.fs.OpenOptionsExt\n")
        assertFalse("port-deficit" in output, output)
    }

    @Test fun onlyTheUnqualifiedFilesystemExtensionReportsADeficit() {
        val source = "use std::fs::OpenOptionsExt; pub fn customize<T: OpenOptionsExt>(_: T) {}"
        val output = translateRustSourceToKotlin(recognizeRust(source), memmapHeader())
        assertContains(output, "// port-deficit: std::fs::OpenOptionsExt")
    }

    @Test fun superFollowsTheRustParentWhenDescriptorFilesShareTheirKotlinPackage() {
        val fdSource = "use super::raw::{AsRawFd, RawFd}; pub struct Owned { pub fd: RawFd } pub fn check<T: AsRawFd>(_: T) {}"
        val handleSource = "use super::raw::RawHandle; pub struct Handle { pub handle: RawHandle }"
        val sources =
            listOf(
                "lib.rs" to "pub mod os;",
                "os/mod.rs" to "pub mod fd; pub mod windows;",
                "os/fd/mod.rs" to "mod raw; mod owned; pub use raw::*; pub use owned::*;",
                "os/fd/raw.rs" to "pub type RawFd = i32; pub trait AsRawFd { fn as_raw_fd(&self) -> RawFd; }",
                "os/fd/owned.rs" to fdSource,
                "os/windows/mod.rs" to "pub mod io;",
                "os/windows/io/mod.rs" to "mod raw; mod handle; pub use raw::*; pub use handle::*;",
                "os/windows/io/raw.rs" to "pub type RawHandle = *mut core::ffi::c_void;",
                "os/windows/io/handle.rs" to handleSource,
            )
        val metadata = buildCrateRawAbiMetadataFromSources(sources, splitModuleRoots = true)
        val cases =
            listOf(
                Triple("os/fd/owned.rs", fdSource, "fd: RawFd"),
                Triple("os/windows/io/handle.rs", handleSource, "handle: RawHandle"),
            )
        for ((path, source, field) in cases) {
            assertTrue(path in metadata.sharedInlineModuleRelFiles, path)
            val parent = path.substringBeforeLast('/').replace('/', '.')
            val header =
                memmapHeader()
                    .copy(
                        sourceFilePath = path,
                        packageName = "$std.$parent",
                        projectNamespace = std,
                    ).withCrateMetadata(metadata)
            val output = translateRustSourceToKotlin(recognizeRust(source), header)
            assertContains(output, "package $std.$parent\n")
            assertContains(output, field)
            assertFalse(output.lineSequence().any { it.startsWith("import $std.") }, output)
        }
    }

    @Test fun callsDescriptorTraitStaticsThroughTheirDeclaringProvider() {
        val fdRaw =
            """
            use crate::fs;
            pub type RawFd = i32;
            pub trait FromRawFd { unsafe fn from_raw_fd(fd: RawFd) -> Self; }
            pub trait Alternate { unsafe fn from_raw_fd(fd: RawFd) -> Self; }
            impl FromRawFd for fs::File {
                unsafe fn from_raw_fd(fd: RawFd) -> fs::File { fs::File { value: fd } }
            }
            impl Alternate for fs::File {
                unsafe fn from_raw_fd(fd: RawFd) -> fs::File { fs::File { value: fd } }
            }
            impl FromRawFd for fs::Wrapper {
                unsafe fn from_raw_fd(fd: RawFd) -> fs::Wrapper { fs::Wrapper { value: fd } }
            }
            """.trimIndent()
        val handleRaw =
            """
            use crate::fs;
            pub type RawHandle = i32;
            pub trait FromRawHandle { unsafe fn from_raw_handle(handle: RawHandle) -> Self; }
            impl FromRawHandle for fs::File {
                unsafe fn from_raw_handle(handle: RawHandle) -> fs::File { fs::File { value: handle } }
            }
            """.trimIndent()
        val sources =
            listOf(
                "lib.rs" to "pub mod fs; pub mod os;",
                "fs/mod.rs" to
                    """
                    pub struct File { pub value: i32 }
                    pub struct Wrapper { pub value: i32 }
                    impl Wrapper { pub fn from_raw_fd(fd: i32) -> Self { Self { value: fd } } }
                    """.trimIndent(),
                "os/mod.rs" to "pub mod fd; pub mod unix; pub mod windows;",
                "os/fd/mod.rs" to "mod raw; pub use raw::*;",
                "os/fd/raw.rs" to fdRaw,
                "os/unix/mod.rs" to "pub mod io;",
                "os/unix/io/mod.rs" to "pub use crate::os::fd::*;",
                "os/windows/mod.rs" to "pub mod io;",
                "os/windows/io/mod.rs" to "mod raw; pub use raw::*;",
                "os/windows/io/raw.rs" to handleRaw,
            )
        val metadata = buildCrateRawAbiMetadataFromSources(sources, splitModuleRoots = true)
        val provider = metadata.rustPathDependencyAbi()
        val unix =
            """
            use std::fs::{File, Wrapper};
            use std::os::unix::io::{FromRawFd as UnixDescriptor, RawFd};
            pub fn open(fd: RawFd) -> File { unsafe { File::from_raw_fd(fd) } }
            pub fn open_explicit(fd: RawFd) -> File {
                unsafe { <std::fs::File as std::os::unix::io::FromRawFd>::from_raw_fd(fd) }
            }
            pub fn alternate(fd: RawFd) -> File {
                unsafe { <File as std::os::fd::Alternate>::from_raw_fd(fd) }
            }
            pub fn inherent(fd: RawFd) -> Wrapper { Wrapper::from_raw_fd(fd) }
            pub fn trait_method(fd: RawFd) -> Wrapper {
                unsafe { <Wrapper as UnixDescriptor>::from_raw_fd(fd) }
            }
            """.trimIndent()
        val windows =
            """
            use std::fs::File;
            use std::os::windows::io::*;
            pub fn open(handle: RawHandle) -> File { unsafe { File::from_raw_handle(handle) } }
            pub fn open_explicit(handle: RawHandle) -> File {
                unsafe { <File as std::os::windows::io::FromRawHandle>::from_raw_handle(handle) }
            }
            """.trimIndent()

        val unixKt = translateRustSourceToKotlin(recognizeRust(unix), memmapHeader().copy(rustStdStaticTraitAbi = { provider }))
        assertContains(unixKt, "import $std.os.fd.fromRawFdFile\n")
        assertEquals(2, Regex("\\bfromRawFdFile\\(fd\\)").findAll(unixKt).count(), unixKt)
        assertContains(unixKt, "alternateFromRawFdFile(fd)")
        assertContains(unixKt, "Wrapper.fromRawFd(fd)")
        assertContains(unixKt, "fromRawFdWrapper(fd)")

        val winKt = translateRustSourceToKotlin(recognizeRust(windows), memmapHeader("windows").copy(rustStdStaticTraitAbi = { provider }))
        assertContains(winKt, "import $std.os.windows.io.fromRawHandleFile\n")
        assertEquals(2, Regex("\\bfromRawHandleFile\\(handle\\)").findAll(winKt).count(), winKt)

        for ((source, subpkg, function) in listOf(
            Triple(fdRaw, "os.fd", "fromRawFdFile(fd: RawFd): File"),
            Triple(handleRaw, "os.windows.io", "fromRawHandleFile(handle: RawHandle): File"),
        )) {
            val header = memmapHeader().copy(packageName = "$std.$subpkg", projectNamespace = std).withCrateMetadata(metadata)
            assertContains(translateRustSourceToKotlin(recognizeRust(source), header), "fun $function")
        }
    }

    @Test fun ordinaryTranslationHasNoPortDeficitComments() {
        val source =
            """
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
