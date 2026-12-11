package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

class CargoDependencyDiscoveryAndCatalogSyncTest {
    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        val meta = SystemFileSystem.metadataOrNull(path)
        if (meta?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) {
                deleteTree(child)
            }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it, mustCreate = false) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @Test
    fun parsesAllCargoDependencySectionsPackageAliasesTargetTablesAndWorkspaceMembers() {
        val cargoToml =
            """
            [package]
            name = "demo-crate"
            version = "0.1.0"

            [workspace]
            members = [
                "sub_a",
                "sub_b",
            ]

            [workspace.dependencies]
            zeroize = "1.7"

            [dependencies]
            libm = { version = "0.2", optional = true }
            ttfp = { package = "owned_ttf_parser", version = "0.25" }
            local-helper = { path = "../local_helper" }

            [dependencies.constant_time_eq]
            version = "0.3"

            [dependencies.local-split]
            path = "../split"
            package = "split"

            [dev-dependencies]
            blake3 = "1.5"
            rand-core = { package = "rand", version = "0.8" }

            [build-dependencies]
            cc = "1.0"

            [target.'cfg(unix)'.dependencies]
            libc = "0.2"
            platform-helper = { path = "../platform" }

            [[bench]]
            name = "layout"
            harness = false
            """.trimIndent()

        val manifest = parseCargoTomlManifest(cargoToml)
        assertEquals("demo-crate", manifest.packageName)
        assertEquals(listOf("sub_a", "sub_b"), manifest.workspaceMemberPaths)
        val byAlias = manifest.dependencies.associateBy { it.rustAlias }
        assertFalse("name" in byAlias, "[[bench]] name must not be parsed as a dependency: $byAlias")
        assertFalse("harness" in byAlias, "[[bench]] harness must not be parsed as a dependency: $byAlias")
        assertEquals("libm", byAlias.getValue("libm").packageName)
        assertEquals(CargoDepSection.MAIN, byAlias.getValue("libm").section)
        assertEquals("owned_ttf_parser", byAlias.getValue("ttfp").packageName)
        assertEquals(CargoDepSection.MAIN, byAlias.getValue("ttfp").section)
        assertTrue(byAlias.getValue("local_helper").isLocalPathDep)
        assertEquals(setOf("../local_helper"), byAlias.getValue("local_helper").localPaths)
        assertEquals(setOf("../split"), byAlias.getValue("local_split").localPaths)
        assertEquals("split", byAlias.getValue("local_split").packageName)
        assertEquals(setOf("../platform"), byAlias.getValue("platform_helper").localPaths)
        assertEquals(setOf("local_helper", "local_split"), manifest.directMainPathAliases)
        assertEquals("constant_time_eq", byAlias.getValue("constant_time_eq").packageName)
        assertEquals("blake3", byAlias.getValue("blake3").packageName)
        assertEquals(CargoDepSection.DEV, byAlias.getValue("blake3").section)
        assertEquals("rand", byAlias.getValue("rand_core").packageName)
        assertEquals("cc", byAlias.getValue("cc").packageName)
        assertEquals(CargoDepSection.BUILD, byAlias.getValue("cc").section)
        assertEquals("libc", byAlias.getValue("libc").packageName)
        assertEquals(CargoDepSection.MAIN, byAlias.getValue("libc").section)
        assertEquals("zeroize", byAlias.getValue("zeroize").packageName)
        assertEquals(CargoDepSection.WORKSPACE, byAlias.getValue("zeroize").section)
    }

    @Test
    fun projectsAliasesFromTheDeclaredRustPathProviderWithoutTranslatingItsFiles() {
        val root = KmPath("build/test-scratch/cargo-projected-alias")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val providerNamespace = "io.github.kotlinmania.projection.provider"
            val consumerNamespace = "io.github.kotlinmania.projection.consumer"
            val provider = KmPath(root, "upstream/provider")
            val consumer = KmPath(root, "upstream/consumer")
            writeFile(
                KmPath(root, "rustkotlin.properties"),
                """
                project.group=io.github.kotlinmania
                project.namespace=io.github.kotlinmania.projection
                crate.descriptor_core=$providerNamespace
                """.trimIndent(),
            )
            writeFile(KmPath(provider, "Cargo.toml"), "[package]\nname = \"descriptor-provider\"\n")
            writeFile(KmPath(provider, "src/lib.rs"), "pub mod num;\n")
            writeFile(KmPath(provider, "src/num/mod.rs"), "pub mod niche_types;\n")
            val nicheSource =
                """
                macro_rules! descriptor {
                    (${ '$' }name:ident, ${ '$' }scalar:ty, ${ '$' }(${ '$' }range:tt)*) => {
                        #[repr(transparent)]
                        pub struct ${ '$' }name(pattern_type!(${ '$' }scalar is ${ '$' }(${ '$' }range)*));
                    };
                }

                descriptor!(SignedDescriptor, i32, ..-1 | 0..);

                #[repr(transparent)]
                pub struct UnsignedDescriptor(u64);
                pub trait Niche { type Type; }
                pub type Checked<T> = <T as Niche>::Type;
                impl Niche for i32 { type Type = SignedDescriptor; }
                impl Niche for u64 { type Type = UnsignedDescriptor; }

                impl SignedDescriptor {
                    pub fn new(fd: i32) -> Option<Self> {
                        if fd == -1 { None } else { Some(Self(fd)) }
                    }

                    pub fn as_inner(self) -> i32 {
                        unsafe { core::mem::transmute(self) }
                    }
                }
                """.trimIndent()
            writeFile(KmPath(provider, "src/num/niche_types.rs"), nicheSource)
            writeFile(
                KmPath(consumer, "Cargo.toml"),
                """
                [package]
                name = "projection-consumer"

                [dependencies.descriptor_core]
                package = "descriptor-provider"
                path = "../provider"
                """.trimIndent(),
            )
            writeFile(KmPath(consumer, "src/lib.rs"), "pub mod raw;\npub mod owned;\n")
            val raw = KmPath(consumer, "src/raw.rs")
            writeFile(raw, "pub type CInt = i32;\npub type RawFd = CInt;\npub type RawSocket = u64;\n")
            val owned = KmPath(consumer, "src/owned.rs")
            writeFile(
                owned,
                """
                use crate::raw::{RawFd, RawSocket};
                use descriptor_core::num::niche_types::{Checked as ImportedChecked, SignedDescriptor as DirectDescriptor};

                pub type CheckedFd = descriptor_core::num::niche_types::Checked<RawFd>;
                pub type CheckedSocket = ImportedChecked<RawSocket>;

                #[repr(transparent)]
                pub struct OwnedFd { pub fd: CheckedFd }

                #[repr(transparent)]
                pub struct BorrowedFd {
                    pub fd: CheckedFd,
                    pub phantom: core::marker::PhantomData<OwnedFd>,
                }

                #[repr(C)]
                pub struct DirectFd { pub fd: DirectDescriptor }

                impl OwnedFd {
                    pub fn from_raw_fd(fd: RawFd) -> Self {
                        Self { fd: CheckedFd::new(fd).expect("fd != -1") }
                    }
                }

                pub fn borrow(fd: RawFd) -> CheckedFd {
                    CheckedFd::new(fd).expect("fd != -1")
                }

                pub fn borrowed_size() -> usize {
                    core::mem::size_of::<BorrowedFd>()
                }
                """.trimIndent(),
            )

            val discovered = discoverCargoDependenciesFromDisk(owned.toString()).rustPathDependencies.single()
            val providerEntry = SystemFileSystem.resolve(KmPath(provider, "src/lib.rs"))
            assertEquals("descriptor_core", discovered.rustAlias)
            assertEquals("descriptor-provider", discovered.packageName)
            assertEquals(providerEntry.toString(), discovered.libInputPath)
            assertEquals(providerEntry.parent.toString(), discovered.sourceRoot)

            val providerKotlin =
                renderSingleKotlinFile(
                    nicheSource,
                    FileHeaderContext(projectNamespace = providerNamespace, packageName = "$providerNamespace.num.nichetypes"),
                ).text
            assertContains(providerKotlin, "fun typeLayout(fieldLayout: TypeLayout<Int> = PrimitiveLayouts.I32): TypeLayout<SignedDescriptor>")

            val output = KmPath(root, "out")
            SystemFileSystem.createDirectories(output, mustCreate = false)
            val writes = linkedMapOf<String, String>()
            runSingleFileCommand(
                args = arrayOf("-r", "--force", "-p", consumerNamespace, "-o", output.toString(), raw.toString(), owned.toString()),
                writeForce = { path, kotlin -> writes[path] = kotlin },
                report = {},
            )

            assertFalse(writes.keys.any { it.endsWith("NicheTypes.kt") }, writes.keys.toString())
            val translated = writes.entries.single { it.key.endsWith("Owned.kt") }.value
            assertContains(translated, "import $providerNamespace.num.nichetypes.SignedDescriptor")
            assertContains(translated, "import $providerNamespace.num.nichetypes.UnsignedDescriptor")
            assertContains(translated, "typealias CheckedFd = SignedDescriptor")
            assertContains(translated, "typealias CheckedSocket = UnsignedDescriptor")
            assertContains(translated, "fieldLayout: TypeLayout<CheckedFd> = SignedDescriptor.typeLayout()")
            assertContains(translated, "(SignedDescriptor.typeLayout()).readNative(addr")
            assertContains(translated, "(PhantomData.typeLayout<OwnedFd>()).readNative(addr")
            assertContains(translated, "(DirectDescriptor.typeLayout()).readNative(addr")
            assertContains(translated, "BorrowedFd.typeLayout()")
            assertFalse(translated.contains("$providerNamespace.num.nichetypes.Checked"), translated)
            assertTrue(Regex("""(?:SignedDescriptor|CheckedFd)\.new\(fd\)""").containsMatchIn(translated), translated)
            assertContains(translated, "fd != -1")
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun usesTheDeclaredDependencyCompanionFromForItsExactTypes() {
        val root = KmPath("build/test-scratch/cargo-nominal-into")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val providerNamespace = "io.github.kotlinmania.convertprobe.provider"
            val consumerNamespace = "io.github.kotlinmania.convertprobe.consumer"
            val provider = KmPath(root, "upstream/provider")
            val consumer = KmPath(root, "upstream/consumer")
            writeFile(
                KmPath(root, "rustkotlin.properties"),
                "project.namespace=io.github.kotlinmania.convertprobe\ncrate.declared_provider=$providerNamespace\n",
            )
            writeFile(KmPath(provider, "Cargo.toml"), "[package]\nname = \"error-provider\"\n")
            writeFile(KmPath(provider, "src/lib.rs"), "pub mod io; pub mod fmt;\n")
            writeFile(KmPath(provider, "src/io/mod.rs"), "pub mod error;\n")
            writeFile(KmPath(provider, "src/fmt/mod.rs"), "pub mod error;\n")
            writeFile(
                KmPath(provider, "src/io/error.rs"),
                """
                pub enum ErrorKind { OutOfMemory }
                pub struct Error(pub ErrorKind);
                impl From<ErrorKind> for Error {
                    fn from(kind: ErrorKind) -> Self { Self(kind) }
                }
                """.trimIndent(),
            )
            writeFile(
                KmPath(provider, "src/fmt/error.rs"),
                """
                pub enum ErrorKind { OutOfMemory }
                pub struct Error(pub ErrorKind);
                impl Into<Error> for ErrorKind {
                    fn into(self) -> Error { Error(self) }
                }
                """.trimIndent(),
            )
            writeFile(
                KmPath(consumer, "Cargo.toml"),
                """
                [package]
                name = "error-consumer"
                [dependencies.declared_provider]
                package = "error-provider"
                path = "../provider"
                """.trimIndent(),
            )
            writeFile(KmPath(consumer, "src/lib.rs"), "pub mod allocation; pub mod formatting;\n")
            val allocation = KmPath(consumer, "src/allocation.rs")
            val formatting = KmPath(consumer, "src/formatting.rs")
            writeFile(
                allocation,
                """
                use declared_provider::io::error::{Error, ErrorKind};
                pub fn allocation_error() -> Error { ErrorKind::OutOfMemory.into() }
                pub fn from_input(kind: ErrorKind) -> Error { kind.into() }
                """.trimIndent(),
            )
            writeFile(
                formatting,
                """
                use declared_provider::fmt::error::{Error, ErrorKind};
                pub fn format_error() -> Error { ErrorKind::OutOfMemory.into() }
                """.trimIndent(),
            )
            val output = KmPath(root, "out")
            SystemFileSystem.createDirectories(output, mustCreate = false)
            val writes = linkedMapOf<String, String>()
            runSingleFileCommand(
                args = arrayOf("-r", "--force", "-p", consumerNamespace, "-o", output.toString(), allocation.toString(), formatting.toString()),
                writeForce = { path, kotlin -> writes[path] = kotlin },
                report = {},
            )

            val translatedAllocation = writes.entries.single { it.key.endsWith("Allocation.kt") }.value
            val translatedFormatting = writes.entries.single { it.key.endsWith("Formatting.kt") }.value
            assertContains(translatedAllocation, "import $providerNamespace.io.error.Error")
            assertContains(translatedAllocation, "import $providerNamespace.io.error.ErrorKind")
            assertContains(translatedAllocation, "Error.from(ErrorKind.OutOfMemory)")
            assertContains(translatedAllocation, "Error.from(kind)")
            assertContains(translatedFormatting, "import $providerNamespace.fmt.error.Error")
            assertContains(translatedFormatting, "ErrorKind.OutOfMemory.into()")
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun convertsQuestionMarkErrorsUsingTheirDeclaringCargoDependencies() {
        val root = KmPath("build/test-scratch/cargo-standalone-from-residual")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val namespace = "io.github.kotlinmania.reserveprobe"
            val core = KmPath(root, "upstream/core")
            val alloc = KmPath(root, "upstream/alloc")
            val consumer = KmPath(root, "upstream/std")
            writeFile(
                KmPath(root, "rustkotlin.properties"),
                "project.namespace=$namespace\ncrate.core=$namespace.core\ncrate.alloc=$namespace.alloc\n",
            )
            writeFile(KmPath(core, "Cargo.toml"), "[package]\nname = \"core\"\n")
            writeFile(KmPath(core, "src/lib.rs"), "pub mod io; pub mod fmt; pub mod result;")
            writeFile(KmPath(core, "src/result.rs"), "pub enum Result<T, E> { Ok(T), Err(E) }")
            writeFile(KmPath(core, "src/io/mod.rs"), "mod error; pub use self::error::{Error, Result};")
            writeFile(
                KmPath(core, "src/io/error.rs"),
                "pub struct Error; pub type Result<T> = crate::result::Result<T, Error>;",
            )
            writeFile(KmPath(core, "src/fmt.rs"), "pub struct Error;")

            writeFile(KmPath(alloc, "Cargo.toml"), "[package]\nname = \"alloc\"\n[dependencies]\ncore = { path = \"../core\" }\n")
            writeFile(KmPath(alloc, "src/lib.rs"), "pub mod collections; pub mod ffi; pub mod io; pub mod prelude; pub mod vec;")
            writeFile(KmPath(alloc, "src/collections.rs"), "pub struct TryReserveError;")
            writeFile(KmPath(alloc, "src/ffi.rs"), "pub struct NulError;")
            writeFile(KmPath(alloc, "src/io/mod.rs"), "mod error; pub use core::io::Error;")
            writeFile(KmPath(alloc, "src/prelude.rs"), "pub use crate::vec::Vec;")
            val conversion = KmPath(alloc, "src/io/error.rs")
            writeFile(
                conversion,
                """
                use crate::io::Error;
                impl From<crate::ffi::NulError> for Error {
                    fn from(_: crate::ffi::NulError) -> Error { Error }
                }
                impl From<crate::collections::TryReserveError> for Error {
                    fn from(_: crate::collections::TryReserveError) -> Error { Error }
                }
                """.trimIndent(),
            )
            writeFile(
                KmPath(alloc, "src/vec.rs"),
                """
                use crate::collections::TryReserveError;
                pub struct Vec<T> { value: T }
                impl<T> Vec<T> {
                    pub fn try_reserve(&mut self, additional: usize) -> Result<(), TryReserveError> {
                        Err(TryReserveError)
                    }
                }
                """.trimIndent(),
            )
            writeFile(
                KmPath(consumer, "Cargo.toml"),
                """
                [package]
                name = "test-std"
                [dependencies]
                core = { path = "../core" }
                alloc = { path = "../alloc" }
                """.trimIndent(),
            )
            writeFile(
                KmPath(consumer, "src/lib.rs"),
                "#![feature(prelude_import)]\n#[prelude_import]\nuse alloc::prelude::*;\npub mod fs;\npub mod formatting;",
            )
            val fs = KmPath(consumer, "src/fs.rs")
            writeFile(
                fs,
                """
                use core::io;
                pub fn read_to_end(buf: &mut Vec<u8>, capacity: usize) -> io::Result<()> {
                    buf.try_reserve(capacity)?;
                    Ok(())
                }
                pub fn explicit(value: Result<(), alloc::collections::TryReserveError>) -> io::Result<()> {
                    value?;
                    Ok(())
                }
                """.trimIndent(),
            )
            val formatting = KmPath(consumer, "src/formatting.rs")
            writeFile(
                formatting,
                """
                use core::fmt::Error;
                pub struct TryReserveError;
                pub fn formatting(value: Result<(), Error>) -> Result<(), Error> {
                    value?;
                    Ok(())
                }
                """.trimIndent(),
            )

            val output = KmPath(root, "out")
            SystemFileSystem.createDirectories(output, mustCreate = false)
            val writes = linkedMapOf<String, String>()
            for ((pkg, inputs) in listOf("$namespace.std" to listOf(fs, formatting), "$namespace.alloc" to listOf(conversion))) {
                runSingleFileCommand(
                    args = (listOf("-r", "--force", "-p", pkg, "-o", output.toString()) + inputs.map { it.toString() }).toTypedArray(),
                    writeForce = { path, kotlin -> writes[path] = kotlin },
                    report = {},
                )
            }

            val allocation = writes.entries.single { it.key.endsWith("Fs.kt") }.value
            assertContains(allocation, "import $namespace.alloc.io.error.fromError")
            assertEquals(2, Regex("fromError\\(tryResult\\.errValue\\(\\)\\)").findAll(allocation).count(), allocation)
            val allocConversion = writes.entries.single { it.key.endsWith("Error.kt") }.value
            assertContains(allocConversion, "fun fromError(arg0: NulError)")
            assertContains(allocConversion, "fun fromError(arg0: TryReserveError)")
            val format = writes.entries.single { it.key.endsWith("Formatting.kt") }.value
            assertContains(format, "import $namespace.core.fmt.Error")
            assertFalse("fromError(" in format, format)
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun followsCrateVisibleTypeReexportsToTheDefiningCargoDependency() {
        val root = KmPath("build/test-scratch/cargo-type-reexports")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val namespace = "io.github.kotlinmania.reexporttest"
            val origin = KmPath(root, "upstream/origin")
            val facade = KmPath(root, "upstream/facade")
            val consumer = KmPath(root, "upstream/consumer")
            writeFile(
                KmPath(root, "rustkotlin.properties"),
                """
                project.group=io.github.kotlinmania
                project.namespace=$namespace
                crate.origin=$namespace.origin
                crate.facade=$namespace.facade
                """.trimIndent(),
            )
            writeFile(KmPath(origin, "Cargo.toml"), "[package]\nname = \"origin\"\n")
            writeFile(KmPath(origin, "src/lib.rs"), "pub mod io;\n")
            writeFile(KmPath(origin, "src/io/mod.rs"), "pub trait DeclaredTrait {}\npub trait SeparateTrait {}\n")
            writeFile(
                KmPath(facade, "Cargo.toml"),
                """
                [package]
                name = "facade"
                [dependencies]
                origin = { path = "../origin" }
                """.trimIndent(),
            )
            writeFile(KmPath(facade, "src/lib.rs"), "extern crate origin as origin_crate;\npub mod io;\n")
            writeFile(
                KmPath(facade, "src/io/mod.rs"),
                """
                pub use origin_crate::io::DeclaredTrait as ForwardedTrait;
                pub(crate) use origin_crate::io::SeparateTrait as RestrictedTrait;
                """.trimIndent(),
            )
            writeFile(
                KmPath(consumer, "Cargo.toml"),
                """
                [package]
                name = "consumer"
                [dependencies]
                origin = { path = "../origin" }
                facade = { path = "../facade" }
                """.trimIndent(),
            )
            writeFile(KmPath(consumer, "src/lib.rs"), "extern crate facade as facade_crate;\nmod adapter;\npub mod fs;\npub mod io;\n")
            writeFile(KmPath(consumer, "src/adapter.rs"), "pub(crate) use facade_crate::io::ForwardedTrait as AdapterTrait;\n")
            writeFile(KmPath(consumer, "src/io/mod.rs"), "pub(crate) use crate::adapter::AdapterTrait as LocalTrait;\n")
            val filesystem = KmPath(consumer, "src/fs.rs")
            writeFile(
                filesystem,
                """
                use crate::io as bound_io;

                pub struct ViaExplicit;
                impl crate::io::LocalTrait for ViaExplicit {}

                pub struct ViaBound;
                impl bound_io::LocalTrait for ViaBound {}
                """.trimIndent(),
            )

            val facadeMetadata = discoverCrateRawAbiMetadataFromDisk(KmPath(facade, "src/lib.rs").toString())
            assertTrue("io.RestrictedTrait" in facadeMetadata.pubUseReexports)
            val dependencyReexports = facadeMetadata.rustPathDependencyAbi().publicUseReexports
            assertEquals(setOf("io.ForwardedTrait"), dependencyReexports.keys)

            val output = KmPath(root, "out")
            SystemFileSystem.createDirectories(output, mustCreate = false)
            val writes = linkedMapOf<String, String>()
            runSingleFileCommand(
                args = arrayOf("-r", "--force", "-p", "$namespace.consumer", "-o", output.toString(), filesystem.toString()),
                writeForce = { path, kotlin -> writes[path] = kotlin },
                report = {},
            )

            val translated = writes.entries.single { it.key.endsWith("Fs.kt") }.value
            assertContains(translated, "import $namespace.origin.io.DeclaredTrait")
            assertTrue(Regex("""\bclass ViaExplicit(?:\(\))?\s*:\s*DeclaredTrait""").containsMatchIn(translated), translated)
            assertTrue(Regex("""\bclass ViaBound(?:\(\))?\s*:\s*DeclaredTrait""").containsMatchIn(translated), translated)
            assertFalse(translated.contains("LocalTrait"), translated)
            assertFalse(translated.contains("ForwardedTrait"), translated)
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun discoversSiblingWorkspaceAndMavenLocalArtifactsDynamicallyWithoutHardcodedLists() {
        val root = KmPath("build/test-scratch/cargo-discovery-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val wsRoot = KmPath(root, "workspace")
            val m2Root = KmPath(root, "m2/io/github/kotlinmania")

            writeFile(
                KmPath(wsRoot, "libm-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=libm-kotlin
                project.version=0.2.16
                project.namespace=io.github.kotlinmania.libm
                """.trimIndent(),
            )
            writeFile(
                KmPath(wsRoot, "hmac-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=hmac-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.hmac
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "blake3-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=blake3-kotlin
                project.version=0.1.2
                project.namespace=io.github.kotlinmania.blake3
                """.trimIndent(),
            )
            writeFile(
                KmPath(m2Root, "image-kotlin/maven-metadata-local.xml"),
                """
                <metadata>
                  <groupId>io.github.kotlinmania</groupId>
                  <artifactId>image-kotlin</artifactId>
                  <versioning>
                    <release>0.2.5</release>
                  </versioning>
                </metadata>
                """.trimIndent(),
            )

            val targetRepo = KmPath(wsRoot, "demo-kotlin")
            writeFile(
                KmPath(targetRepo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.demo
                """.trimIndent(),
            )
            writeFile(
                KmPath(targetRepo, "tmp/demo/Cargo.toml"),
                """
                [package]
                name = "demo"
                version = "0.1.0"

                [dependencies]
                libm = "0.2"
                img = { package = "image", version = "0.25" }
                ttfp = { package = "owned_ttf_parser", version = "0.25" }
                demo_internal = { path = "../internal" }

                [dev-dependencies]
                blake3 = "1.5"
                """.trimIndent(),
            )
            val srcFile = KmPath(targetRepo, "tmp/demo/src/math.rs")
            writeFile(srcFile, "pub fn f(x: f32) -> f32 { libm::floorf(x) }\n")

            val result =
                discoverCargoDependenciesFromDisk(
                    anchorPath = srcFile.toString(),
                    extraWorkspaceRoot = wsRoot.toString(),
                    mavenLocalRepoDir = m2Root.toString(),
                )

            assertEquals("io.github.kotlinmania.libm", result.crateNamespaces["libm"])
            assertEquals("io.github.kotlinmania.blake3", result.crateNamespaces["blake3"])
            assertEquals("io.github.kotlinmania.image", result.crateNamespaces["img"])
            assertEquals("0.2.16", result.resolvedCrates.getValue("libm").version)
            assertEquals("0.1.2", result.resolvedCrates.getValue("blake3").version)
            assertEquals("0.2.5", result.resolvedCrates.getValue("img").version)
            assertEquals(listOf("owned_ttf_parser"), result.missingCargoDeps.map { it.packageName })
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun synchronizesExternalLibrariesIntoLibsVersionsTomlPerSourceSetAndHonorsManualMarker() {
        val initialToml =
            """
            [versions]
            kotlin = "2.4.21"
            rustLang = "0.3.0"

            [libraries]
            rust-lang-kotlin = { module = "io.github.kotlinmania:rust-lang-kotlin", version.ref = "rustLang" }

            [bundles]
            demo-commonMain = [
              "rust-lang-kotlin",
            ]
            demo-commonTest = [
            ]
            """.trimIndent() + "\n"
        val initialProps =
            """
            project.group=io.github.kotlinmania
            project.name=demo-kotlin
            project.namespace=io.github.kotlinmania.demo
            project.dependencies.commonMainBundle=demo-commonMain
            project.dependencies.commonTestBundle=demo-commonTest
            """.trimIndent() + "\n"

        val mainArts =
            listOf(
                DiscoveredKotlinCrateArtifact("rust_lang", "io.github.kotlinmania", "rust-lang-kotlin", "0.3.4", "io.github.kotlinmania.rustlang"),
                DiscoveredKotlinCrateArtifact("libm", "io.github.kotlinmania", "libm-kotlin", "0.2.16", "io.github.kotlinmania.libm"),
            )
        val testArts =
            listOf(
                DiscoveredKotlinCrateArtifact("blake3", "io.github.kotlinmania", "blake3-kotlin", "0.1.2", "io.github.kotlinmania.blake3"),
                DiscoveredKotlinCrateArtifact("libm", "io.github.kotlinmania", "libm-kotlin", "0.2.16", "io.github.kotlinmania.libm"),
            )

        var writtenToml: String? = null
        val changed =
            synchronizeProjectExternalCatalog(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = initialToml,
                existingProps = initialProps,
                mainArtifacts = mainArts,
                testArtifacts = testArts,
                writeProps = {},
                writeToml = { writtenToml = it },
            )
        assertTrue(changed)
        val out = writtenToml!!
        assertContains(out, """rustLang = "0.3.4"""")
        assertContains(out, """libm = "0.2.16"""")
        assertContains(out, """blake3 = "0.1.2"""")
        assertContains(out, """libm-kotlin = { module = "io.github.kotlinmania:libm-kotlin", version.ref = "libm" }""")
        assertContains(out, """blake3-kotlin = { module = "io.github.kotlinmania:blake3-kotlin", version.ref = "blake3" }""")
        val mainBundleBlock = out.substringAfter("demo-commonMain = [").substringBefore("]")
        val testBundleBlock = out.substringAfter("demo-commonTest = [").substringBefore("]")
        assertContains(mainBundleBlock, "\"libm-kotlin\"")
        assertFalse(mainBundleBlock.contains("\"blake3-kotlin\""))
        assertContains(testBundleBlock, "\"blake3-kotlin\"")
        assertFalse(testBundleBlock.contains("\"libm-kotlin\""))

        val manualToml = "# rust-kotlin: manual\n$initialToml"
        var manualWritten = false
        val manualChanged =
            synchronizeProjectExternalCatalog(
                projectNamespace = "io.github.kotlinmania.demo",
                existingToml = manualToml,
                existingProps = initialProps,
                mainArtifacts = mainArts,
                testArtifacts = testArts,
                writeProps = {},
                writeToml = { manualWritten = true },
            )
        assertFalse(manualChanged)
        assertFalse(manualWritten)
    }

    @Test
    fun endToEndBatchCliAutoDiscoversCargoDepsIndexesSiblingsAndSyncsLibsVersionsToml() {
        val root = KmPath("build/test-scratch/cargo-e2e-test")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            val wsRoot = KmPath(root, "ws")
            writeFile(
                KmPath(wsRoot, "feature-helper-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=feature-helper-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.featurehelper
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "libm-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=libm-kotlin
                project.version=0.2.16
                project.namespace=io.github.kotlinmania.libm
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "libm-kotlin/src/common/commonMain/kotlin/io/github/kotlinmania/libm/math/Floorf.kt"),
                """
                package io.github.kotlinmania.libm.math

                public fun floorf(x: Float): Float = x
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "hmac-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=hmac-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.hmac
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "blake3-kotlin/gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=blake3-kotlin
                project.version=0.1.2
                project.namespace=io.github.kotlinmania.blake3
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(wsRoot, "blake3-kotlin/src/common/commonMain/kotlin/io/github/kotlinmania/blake3/Hasher.kt"),
                """
                package io.github.kotlinmania.blake3

                public open class Hasher {
                    public companion object {
                        public fun default(): Hasher = Hasher()
                    }
                }
                """.trimIndent() + "\n",
            )

            val demoRepo = KmPath(wsRoot, "demo-kotlin")
            writeFile(
                KmPath(demoRepo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.demo
                project.dependencies.commonMainBundle=demo-commonMain
                project.dependencies.commonTestBundle=demo-commonTest
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "gradle/libs.versions.toml"),
                """
                [versions]
                kotlin = "2.4.21"

                [libraries]

                [bundles]
                demo-commonMain = [
                ]
                demo-commonTest = [
                ]
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/Cargo.toml"),
                """
                [package]
                name = "demo"
                version = "0.1.0"

                [dependencies]
                libm = "0.2"
                ttfp = { package = "owned_ttf_parser", version = "0.25" }
                feature_helper = { version = "0.1", optional = true }

                [dev-dependencies]
                blake3 = "1.5"
                hmac = "0.12"

                [features]
                traits-preview = ["dep:feature_helper"]
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/lib.rs"),
                """
                pub mod calc;
                #[cfg(feature = "traits-preview")]
                pub mod traits;
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/calc.rs"),
                """
                use ttfp::Face;

                pub fn floor_and_collect(x: f32, _f: &Face) -> Vec<f32> {
                    vec![libm::floorf(x)]
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/src/traits.rs"),
                """
                use feature_helper::Engine;

                pub fn new_engine() -> Engine { Engine::new() }

                #[cfg(all(test, feature = "traits-preview"))]
                mod test {
                    use hmac::SimpleHmac;

                    #[test]
                    fn test_hmac_feature_suite() {
                        let _ = SimpleHmac::new();
                    }
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(demoRepo, "tmp/demo/tests/hash_test.rs"),
                """
                #[test]
                fn check_hash() {
                    let _h = blake3::Hasher::default();
                }
                """.trimIndent() + "\n",
            )

            val reports = mutableListOf<String>()
            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        KmPath(demoRepo, "tmp/demo").toString(),
                        "-o",
                        demoRepo.toString(),
                    ),
                report = { reports += it },
            )

            val calcKt = readKmFileText(KmPath(demoRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/calc/Calc.kt"))
            val testKt =
                readKmFileText(KmPath(demoRepo, "src/common/commonTest/kotlin/io/github/kotlinmania/demo/tests/hashtest/HashTestTests.kt"))
            val featureRoot = "src/features/traits-preview"
            val featureKt = readKmFileText(KmPath(demoRepo, "$featureRoot/traitsPreviewMain/kotlin/io/github/kotlinmania/demo/traits/Traits.kt"))
            val updatedProps = readKmFileText(KmPath(demoRepo, "gradle.properties"))
            val updatedToml = readKmFileText(KmPath(demoRepo, "gradle/libs.versions.toml"))

            assertContains(calcKt, "import io.github.kotlinmania.libm.math.floorf")
            assertContains(calcKt, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
            assertContains(calcKt, "import io.github.kotlinmania.ownedttfparser.Face")
            assertContains(testKt, "import io.github.kotlinmania.blake3.Hasher")
            assertContains(featureKt, "import io.github.kotlinmania.featurehelper.Engine")

            assertContains(updatedToml, """libm = "0.2.16"""")
            assertContains(updatedToml, """blake3 = "0.1.2"""")
            assertContains(updatedToml, """rustLang = """")
            assertContains(updatedToml, """libm-kotlin = { module = "io.github.kotlinmania:libm-kotlin", version.ref = "libm" }""")
            assertContains(updatedToml, """blake3-kotlin = { module = "io.github.kotlinmania:blake3-kotlin", version.ref = "blake3" }""")
            val mainBundle = updatedToml.substringAfter("demo-commonMain = [").substringBefore("]")
            val testBundle = updatedToml.substringAfter("demo-commonTest = [").substringBefore("]")
            assertContains(mainBundle, "\"libm-kotlin\"")
            assertContains(mainBundle, "\"rust-lang-kotlin\"")
            assertFalse(mainBundle.contains("\"hmac-kotlin\""), "Feature test-only dep must not pollute commonMain:\n$updatedToml")
            assertContains(testBundle, "\"blake3-kotlin\"")
            assertFalse(testBundle.contains("\"hmac-kotlin\""))
            assertFalse(mainBundle.contains("\"feature-helper-kotlin\""))
            assertContains(updatedProps, "project.feature.traits-preview.bundle=demo-kotlin-traits-preview-featureMain")
            assertContains(updatedProps, "project.feature.traits-preview.testBundle=demo-kotlin-traits-preview-featureTest")
            val featureMainBundle = updatedToml.substringAfter("demo-kotlin-traits-preview-featureMain = [").substringBefore("]")
            val featureTestBundle = updatedToml.substringAfter("demo-kotlin-traits-preview-featureTest = [").substringBefore("]")
            assertContains(featureMainBundle, "\"feature-helper-kotlin\"")
            assertFalse(featureMainBundle.contains("\"hmac-kotlin\""))
            assertContains(featureTestBundle, "\"hmac-kotlin\"")
            val depsReport = reports.firstOrNull { it.startsWith("deps [") }.orEmpty()
            assertFalse(
                depsReport.substringBefore(" -> ").contains("demo-kotlin"),
                "Self-artifact must not appear in deps summary: $depsReport",
            )
            assertTrue(
                reports.any { "unseeded Cargo dependency 'owned_ttf_parser'" in it },
                "Expected explicit diagnostic for unseeded owned_ttf_parser in:\n${reports.joinToString("\n")}",
            )
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun fixesCommit2HandCheckImportRegressionsCrateIoGlyphIdCollisionLocalUseAndFmtWidth() {
        val ttfpSource =
            """
            use crate::glyph::GlyphId;
            use owned_ttf_parser::{self as ttfp, AsFaceRef};

            pub fn from_glyph_id(id: GlyphId) -> ttfp::GlyphId {
                ttfp::GlyphId(id.0)
            }
            """.trimIndent()
        val ttfpHeader =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.abglyph.glyph.ttfp",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.abglyph",
                crateSymbolSubpackages = mapOf("GlyphId" to listOf("glyph")),
                isBatchCrateOutput = true,
                portLintDirective = "none",
            )
        val ttfpKt = renderSingleKotlinFile(ttfpSource, ttfpHeader).text
        assertContains(ttfpKt, "import io.github.kotlinmania.abglyph.glyph.GlyphId")
        assertFalse(
            ttfpKt.contains("import io.github.kotlinmania.ownedttfparser.GlyphId"),
            "External GlyphId must be qualified instead of colliding with crate GlyphId:\n$ttfpKt",
        )
        assertContains(ttfpKt, "io.github.kotlinmania.ownedttfparser.GlyphId")

        val localUseAndWidthSource =
            """
            pub struct Rect {
                pub w: f32,
            }

            impl Rect {
                pub fn width(&self) -> f32 {
                    self.w
                }
            }

            pub fn measure_and_zero(r: &Rect, data: &mut [u8]) -> f32 {
                use zeroize::Zeroize;
                data.zeroize();
                r.width()
            }
            """.trimIndent()
        val localUseKt =
            renderSingleKotlinFile(
                localUseAndWidthSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.sample",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.sample",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(localUseKt, "import io.github.kotlinmania.zeroize.Zeroize")
        assertFalse(
            localUseKt.contains("core.fmt.width"),
            "Rect.width() must not inject bogus core.fmt.width:\n$localUseKt",
        )

        val crateIoSource =
            """
            pub fn call_local_io(x: usize) -> usize {
                io::copy_wide(x)
            }
            """.trimIndent()
        val crateIoKt =
            renderSingleKotlinFile(
                crateIoSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.blake3",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.blake3",
                    crateFlatFileModules = listOf("io"),
                    crateSubpackageRawLeafNames = mapOf("io" to "io"),
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            ).text
        assertContains(crateIoKt, "import io.github.kotlinmania.blake3.io.copyWide")
        assertFalse(
            crateIoKt.contains("import io.github.kotlinmania.io.copyWide"),
            "Same-crate io::copy_wide must not resolve as external io.github.kotlinmania.io:\n$crateIoKt",
        )

        val inlineCfgTestTraitUseSource =
            """
            pub struct DemoHasher;

            #[cfg(test)]
            mod test {
                use digest::array::AsArrayMut;

                #[test]
                fn test_trait_ext() {
                    let mut out = [0u8; 4];
                    let _r = out.as_array_mut();
                }
            }
            """.trimIndent()
        val inlineTestKt =
            renderInlineRustTests(
                inlineCfgTestTraitUseSource,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.blake3.traits",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.blake3",
                    isBatchCrateOutput = true,
                    testClassName = "TraitsInlineTests",
                    portLintDirective = "none",
                ),
            )?.text
        assertTrue(inlineTestKt != null, "Expected inline test translation")
        assertContains(inlineTestKt, "import io.github.kotlinmania.digest.array.AsArrayMut")
    }

    @Test
    fun multiCrateWorkspaceMembersResolveAsSelfCrateAndFeaturePartitionedIoVisibleToLibRs() {
        val root = KmPath("build/test-scratch/cargo-c3c-regressions")
        deleteTree(root)
        clearCargoDiscoveryCache()
        try {
            // 1. Multi-crate Cargo workspace (ab_glyph shape): member path deps become selfCrateAliases
            val abRepo = KmPath(root, "ws/ab-glyph-kotlin")
            writeFile(KmPath(abRepo, "settings.gradle.kts"), "rootProject.name = \"ab-glyph-kotlin\"\n")
            writeFile(
                KmPath(abRepo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=ab-glyph-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.abglyph
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/Cargo.toml"),
                """
                [workspace]
                members = ["rasterizer", "glyph", "dev"]
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/Cargo.toml"),
                """
                [package]
                name = "ab_glyph_rasterizer"
                version = "0.1.0"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/src/lib.rs"),
                """
                mod raster;

                pub use raster::Rasterizer;
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/src/raster.rs"),
                """
                pub struct Rasterizer;
                impl Rasterizer {
                    pub fn new() -> Self {
                        Self
                    }
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/rasterizer/tests/issues.rs"),
                """
                use ab_glyph_rasterizer::*;

                #[test]
                fn smoke_rasterizer() {
                    let _r = Rasterizer::new();
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/glyph/Cargo.toml"),
                """
                [package]
                name = "ab_glyph"
                version = "0.1.0"

                [dependencies]
                ab_glyph_rasterizer = { path = "../rasterizer" }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/glyph/src/font.rs"),
                "pub trait Font {}\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/glyph/src/outlined.rs"),
                """
                use ab_glyph_rasterizer::Rasterizer;

                pub fn make_rasterizer() -> Rasterizer {
                    Rasterizer
                }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/dev/Cargo.toml"),
                """
                [package]
                name = "ab_glyph_dev"
                version = "0.1.0"

                [dependencies]
                ab_glyph = { path = "../glyph" }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(abRepo, "tmp/ab_glyph/dev/src/layout.rs"),
                """
                use ab_glyph::Font;

                pub fn use_font<F: Font>(_f: &F) {}
                """.trimIndent() + "\n",
            )

            val abReports = mutableListOf<String>()
            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "--package",
                        "io.github.kotlinmania.abglyph",
                        KmPath(abRepo, "tmp/ab_glyph").toString(),
                        "-o",
                        abRepo.toString(),
                    ),
                report = { abReports += it },
            )
            val outlinedKt =
                readKmFileText(
                    KmPath(abRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/abglyph/glyph/outlined/Outlined.kt"),
                )
            val layoutKt =
                readKmFileText(
                    KmPath(abRepo, "src/common/commonMain/kotlin/io/github/kotlinmania/abglyph/dev/layout/Layout.kt"),
                )
            val issuesKt =
                readKmFileText(
                    KmPath(abRepo, "src/common/commonTest/kotlin/io/github/kotlinmania/abglyph/rasterizer/tests/issues/IssuesTests.kt"),
                )
            assertContains(outlinedKt, "import io.github.kotlinmania.abglyph.rasterizer.raster.Rasterizer")
            assertFalse(outlinedKt.contains("abglyphrasterizer"), "Workspace member must not emit external abglyphrasterizer:\n$outlinedKt")
            assertContains(layoutKt, "import io.github.kotlinmania.abglyph.glyph.font.Font")
            assertFalse(layoutKt.contains("import io.github.kotlinmania.abglyph.Font\n"), "Must resolve subpackage Font:\n$layoutKt")
            assertContains(issuesKt, "import io.github.kotlinmania.abglyph.rasterizer.raster.Rasterizer")
            assertFalse(issuesKt.contains("abglyphrasterizer"), "Workspace member test must not emit external abglyphrasterizer:\n$issuesKt")
            assertFalse(abReports.any { "unavailable external Rust crate 'ab_glyph" in it }, abReports.joinToString("\n"))

            // 2. Feature-partitioned sibling module `src/io.rs` visible to `lib.rs` under `-o <projectRoot>`
            val b3Repo = KmPath(root, "ws/blake3-demo-kotlin")
            writeFile(KmPath(b3Repo, "settings.gradle.kts"), "rootProject.name = \"blake3-demo-kotlin\"\n")
            writeFile(
                KmPath(b3Repo, "gradle.properties"),
                """
                project.group=io.github.kotlinmania
                project.name=blake3-demo-kotlin
                project.version=0.1.0
                project.namespace=io.github.kotlinmania.blake3demo
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(b3Repo, "tmp/blake3_demo/Cargo.toml"),
                """
                [package]
                name = "blake3_demo"
                version = "0.1.0"
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(b3Repo, "tmp/blake3_demo/src/io.rs"),
                """
                pub fn copy_wide(x: usize) -> usize { x + 1 }
                """.trimIndent() + "\n",
            )
            writeFile(
                KmPath(b3Repo, "tmp/blake3_demo/src/lib.rs"),
                """
                #[cfg(feature = "std")]
                mod io;

                pub struct Hasher;

                impl Hasher {
                    pub fn update_reader(&mut self, x: usize) -> usize {
                        io::copy_wide(x)
                    }
                }
                """.trimIndent() + "\n",
            )

            runSingleFileCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        KmPath(b3Repo, "tmp/blake3_demo/src").toString(),
                        "-o",
                        b3Repo.toString(),
                    ),
                report = {},
            )
            val structsKt =
                readKmFileText(
                    KmPath(b3Repo, "src/common/commonMain/kotlin/io/github/kotlinmania/blake3demo/Blake3demoStructs.kt"),
                )
            assertContains(structsKt, "import io.github.kotlinmania.blake3demo.io.copyWide")
            assertFalse(structsKt.contains("Io.copyWide"), "Must not emit unresolved Io.copyWide:\n$structsKt")
            assertFalse(structsKt.contains("import io.github.kotlinmania.io.copyWide"), "Must not resolve external io:\n$structsKt")
        } finally {
            clearCargoDiscoveryCache()
            deleteTree(root)
        }
    }

    @Test
    fun tomlManifestEditorInsertsMissingCommaWhenAppendingToMultilineBundle() {
        val raw =
            """
            [bundles]
            demo-commonMain = [
              "kotlinx-collections-immutable"
            ]
            """.trimIndent() + "\n"
        val editor = TomlManifestEditor(raw)
        assertTrue(editor.addLibToExistingBundle("demo-commonMain", "rust-lang-kotlin"))
        val rendered = editor.render()
        assertContains(rendered, "  \"kotlinx-collections-immutable\",\n  \"rust-lang-kotlin\",\n]")
    }

    @Test
    fun uppercaseLocalTypeUsePathDoesNotEmitBogusExternalCrateImport() {
        val src =
            """
            pub fn run() -> usize {
                enum State {
                    Start,
                    Done,
                }
                use State::*;
                match Start {
                    Start => 1,
                    Done => 2,
                }
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        assertFalse(
            result.text.contains("import io.github.kotlinmania.State"),
            "Uppercase local enum must not resolve as external crate:\n${result.text}",
        )
        assertFalse(
            result.diagnostics.any { "unavailable external Rust crate 'State'" in it },
            "Uppercase local enum must not be flagged as unavailable external crate: ${result.diagnostics}",
        )
    }

    @Test
    fun groupedCoreIterUseAndStdConvertInfallibleLowerCleanly() {
        val src =
            """
            use {core::iter, std::convert::Infallible};
            pub fn ok_unit() -> Result<(), Infallible> {
                let _ = iter::empty::<u8>();
                Ok::<_, std::convert::Infallible>(())
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        assertFalse(
            result.diagnostics.any { "unavailable external Rust crate 'iter'" in it },
            "core::iter module import must not be flagged as unavailable external crate: ${result.diagnostics}",
        )
        assertFalse(
            result.text.contains("core.convert.Nothing"),
            "std::convert::Infallible must not lower to invalid core.convert.Nothing:\n${result.text}",
        )
        assertTrue(
            result.text.contains("Infallible"),
            "Expected Infallible type to be preserved:\n${result.text}",
        )
    }

    @Test
    fun hoistedLocalEnumGlobUseQualifiesVariantsAndOrPatternBindings() {
        val src =
            """
            pub fn step(input: &[u8]) -> usize {
                enum State {
                    Start,
                    Next,
                    NumericOnly { len: usize },
                    Hyphen { len: usize },
                }
                use State::*;
                let mut state = Start;
                for &ch in input {
                    state = match (state, ch) {
                        (Start | Next, b'0'..=b'9') => NumericOnly { len: 1 },
                        (NumericOnly { len } | Hyphen { len }, b'-') => Hyphen { len: len + 1 },
                        _ => Next,
                    };
                }
                match state {
                    NumericOnly { len } | Hyphen { len } => len,
                    Start | Next => 0,
                }
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        assertTrue(
            result.text.contains("State.Start"),
            "Expected hoisted local enum unit variant to be qualified with State.Start:\n${result.text}",
        )
        assertTrue(
            result.text.contains("State.NumericOnly("),
            "Expected hoisted local enum struct variant to be qualified with State.NumericOnly:\n${result.text}",
        )
        assertTrue(
            result.text.contains("State.Hyphen("),
            "Expected hoisted local enum struct variant to be qualified with State.Hyphen:\n${result.text}",
        )
        assertTrue(
            result.text.contains("as? State.NumericOnly)?.len ?:"),
            "Expected multi-variant Pat.Or arm binding to use safe cast chain:\n${result.text}",
        )
    }

    @Test
    fun rangePatternMatchAddsElseAndCharsImportsCoreStrRustChars() {
        val src =
            """
            pub fn to_hex(digit: u8) -> u8 {
                match digit {
                    0..=9 => b'0' + digit,
                    10..=255 => b'A' - 10 + digit,
                }
            }
            pub fn count_chars(s: &str) -> usize {
                s.chars().count()
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        assertTrue(
            result.text.contains("else -> error(\"unreachable\")"),
            "Expected exhaustive range match to emit else -> error(\"unreachable\"):\n${result.text}",
        )
        assertFalse(
            result.text.contains("core.char.rustChars"),
            "rustChars must not be imported from core.char:\n${result.text}",
        )
        assertTrue(
            result.text.contains("import io.github.kotlinmania.rustlang.core.str.rustChars"),
            "Expected rustChars to be imported from core.str:\n${result.text}",
        )
    }

    @Test
    fun inlineModGenericClosureMethodInfersTupleStructFieldValue() {
        val src =
            """
            pub struct Ipv4Addr([u8; 4]);
            mod parser {
                use super::Ipv4Addr;
                pub(super) struct Parser<'a> { state: &'a [u8] }
                impl<'a> Parser<'a> {
                    fn read_separator<T, F>(&mut self, sep: char, index: usize, inner: F) -> Option<T>
                    where
                        F: FnOnce(&mut Parser<'_>) -> Option<T>,
                    {
                        inner(self)
                    }
                    pub(super) fn read_ipv4_addr(&mut self) -> Option<Ipv4Addr> {
                        Some(Ipv4Addr([1, 2, 3, 4]))
                    }
                    pub(super) fn read_ipv6_addr(&mut self) -> Option<u8> {
                        fn read_groups(p: &mut Parser<'_>) -> u8 {
                            let ipv4 = p.read_separator(':', 0, |p| p.read_ipv4_addr());
                            if let Some(v4_addr) = ipv4 {
                                let [one, _two, _three, _four] = v4_addr.0;
                                return one;
                            }
                            0
                        }
                        Some(read_groups(self))
                    }
                }
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        assertTrue(
            result.text.contains("v4Addr.value"),
            "Expected v4Addr.value instead of v4Addr.first:\n${result.text}",
        )
    }

    @Test
    fun sliceFirstOrNullDefaultIntShiftAndIrrefutableUnitStructErrMatch() {
        val src =
            """
            pub struct InvalidDnsNameError;
            pub fn peek_first(state: &[u8]) -> Option<char> {
                state.first().map(|&b| char::from(b))
            }
            pub fn shift_by_untyped_local(pad: i32) -> i32 {
                let mut used = 0;
                let mut mask = 0;
                mask |= pad << used;
                used += 1;
                mask + used
            }
            pub fn match_unit_struct_err(r: Result<i32, InvalidDnsNameError>) -> i32 {
                match r {
                    Ok(v) => v,
                    Err(InvalidDnsNameError) => -1,
                }
            }
            """.trimIndent()
        val result =
            renderSingleKotlinFile(
                src,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.demo",
                    projectGroup = "io.github.kotlinmania",
                    projectNamespace = "io.github.kotlinmania.demo",
                    isBatchCrateOutput = true,
                    portLintDirective = "none",
                ),
            )
        assertTrue(
            result.text.contains("state.firstOrNull()?.let"),
            "Expected slice.first() to lower to firstOrNull():\n${result.text}",
        )
        assertFalse(
            result.text.contains("used.toInt()"),
            "Expected default Int local shift RHS to omit redundant .toInt():\n${result.text}",
        )
        assertFalse(
            result.text.contains("is InvalidDnsNameError"),
            "Expected irrefutable unit struct Err pattern to avoid redundant 'is InvalidDnsNameError':\n${result.text}",
        )
    }
}
