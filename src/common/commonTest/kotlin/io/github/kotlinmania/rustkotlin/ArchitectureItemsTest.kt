package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * A file that every architecture compiles, with items that differ by `target_arch`. What differs is written once for
 * aarch64, once for x86_64 and once for a target of no known architecture; common code expects it.
 */
class ArchitectureItemsTest {
    private val root = KmPath("build/test-scratch/architecture-items-test")

    private fun deleteTree(path: KmPath) {
        if (!SystemFileSystem.exists(path)) return
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) deleteTree(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }

    private fun writeFile(path: KmPath, content: String) {
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).buffered().use { it.writeString(content) }
    }

    @BeforeTest
    fun startEmpty() {
        deleteTree(root)
        clearCargoDiscoveryCache()
    }

    @AfterTest
    fun leaveNothing() {
        clearCargoDiscoveryCache()
        deleteTree(root)
    }

    /** Translates [sources] into a project and gives the file that a path under its `src/` names. */
    private fun translate(case: String, vararg sources: Pair<String, String>): (String) -> String {
        val repo = KmPath(root, "$case/demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        for ((path, text) in sources) writeFile(KmPath(repo, "tmp/demo/src/$path"), text + "\n")
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        return { path -> readKmFileText(KmPath(repo, "src/${path.substringBefore(':')}/kotlin/io/github/kotlinmania/demo/${path.substringAfter(':')}")) }
    }

    @Test
    fun whatDiffersIsWrittenOncePerArchitectureAndExpectedByCommonCode() {
        val file = translate("items", "lib.rs" to "pub mod cpu;\npub mod aes;", "cpu.rs" to FLAGS, "aes.rs" to AES)
        val common = file("common/commonMain:aes/Aes.kt")
        assertContains(common, "public open class Hw(")
        assertContains(common, "public fun seal(")
        assertContains(common, "public expect sealed class Key {\n    public fun encrypt(a: UInt): UInt")
        assertFalse("avxOnly" in common, common)
        val aarch64 = file("targets/aarch64/aarch64Main:aes/AesAarch64.kt")
        assertContains(aarch64, "public actual sealed class Key {\n    public data class Hw(")
        assertContains(aarch64, "public fun Pair.twice(): UInt = this.a * 2u")
        assertFalse("avxOnly" in aarch64, aarch64)
        assertContains(file("targets/x86_64/x86_64Main:aes/AesX8664.kt"), "avxOnly(a)")
        val portable = file("targets/portable/portableMain:aes/AesPortable.kt")
        assertContains(portable, "public actual sealed class Key {\n    public data class Fallback(")
        assertFalse("Hw" in portable, portable)
    }

    @Test
    fun aModuleChosenByArchitectureIsWrittenForEach() {
        val file = translate("modules", "lib.rs" to "pub mod cpu;", "cpu.rs" to FLAGS)
        val common = file("common/commonMain:cpu/Cpu.kt")
        assertContains(common, "public expect fun getOrInit(): UInt")
        assertContains(common, "public fun features(): UInt = getOrInit()")
        assertContains(common, "public fun same(a: UInt): UInt = a + CAPS")
        for ((path, value) in listOf(
            "targets/aarch64/aarch64Main:cpu/CpuAarch64.kt" to 8,
            "targets/x86_64/x86_64Main:cpu/CpuX8664.kt" to 9,
            "targets/portable/portableMain:cpu/CpuPortable.kt" to 0,
        )) {
            assertContains(file(path), "public actual fun getOrInit(): UInt = ${value}u")
            assertFalse("fun features" in file(path), file(path))
        }
    }

    /** `impl<F> GetFeature<F> for Features`: Kotlin cannot choose a method by its result, so each result has a method of its own. */
    @Test
    fun aMethodChosenByItsResultIsNamedByIt() {
        val file =
            translate(
                "results",
                "lib.rs" to "pub mod cpu;\npub mod aes;",
                "cpu.rs" to CPU,
                "cpu/arm.rs" to ARM,
                "cpu/intel.rs" to INTEL,
                "aes.rs" to AES_FROM_FEATURES,
                "aes/hw.rs" to HW,
                "aes/vp.rs" to VP,
            )
        val common = file("common/commonMain:cpu/Cpu.kt")
        assertFalse("GetFeature" in common.replace("getFeature", ""), common)
        assertContains(common, "public fun Values.getFeatureUnit(): Unit? = Unit")
        assertContains(
            file("targets/aarch64/aarch64Main:cpu/CpuAarch64.kt"),
            "public fun Features.getFeatureAes(): Aes? = this.values().getFeatureAes()",
        )
        assertContains(
            file("targets/x86_64/x86_64Main:cpu/CpuX8664.kt"),
            "val matchVal = Pair(this.getFeatureAes(), this.getFeatureSsse3())",
        )

        val aarch64 = file("targets/aarch64/aarch64Main:aes/AesAarch64.kt")
        assertContains(aarch64, "when (val matchVal = cpuFeatures.getFeatureAes()) {")
        assertContains(aarch64, "hw.Key.new(bytes, hwFeatures, cpuFeatures.getFeatureUnit())")
        assertContains(aarch64, "cpuFeatures.getFeatureNeon()")
        assertContains(aarch64, "val matchVal = Pair(cpu.getFeatureAes(), cpu.getFeatureNeon())")
        assertFalse("import io.github.kotlinmania.demo.cpu.intel" in aarch64, aarch64)

        val x8664 = file("targets/x86_64/x86_64Main:aes/AesX8664.kt")
        assertContains(x8664, "import io.github.kotlinmania.demo.cpu.getFeatureAesSsse3")
        assertContains(x8664, "when (val matchVal = cpuFeatures.getFeatureAesSsse3()) {")
        assertContains(x8664, "hw.Key.new(bytes, hwFeatures, cpuFeatures.getFeatureAvx())")
        assertContains(x8664, "val matchVal = cpu.getFeatureAesAvx()")
        assertFalse("getFeature" in file("targets/portable/portableMain:aes/AesPortable.kt"))
    }

    @Test
    fun aTypeNamedLikeItsModuleIsNotTheModule() {
        val file =
            translate(
                "names",
                "lib.rs" to "pub mod cpu;\npub mod other;",
                "cpu.rs" to
                    """
                    pub(crate) use features::Features;
                    mod features {
                        pub(crate) struct Features(u32);
                        impl Features { pub(crate) fn plain() -> Self { Self(1) } }
                    }
                    """.trimIndent(),
                "other.rs" to "use crate::cpu;\npub fn a() { let _ = cpu::Features::plain(); }",
            )
        assertEquals(1, Regex("""\bFeatures\.plain\(\)""").findAll(file("common/commonMain:other/Other.kt")).count())
    }

    /** The macros of `#[macro_use] mod ffi;` are in scope after the `cfg_if!` that declares the module. */
    @Test
    fun macrosOfAModuleDeclaredWithinCfgIfAreInScope() {
        val file =
            translate(
                "macros",
                "lib.rs" to "pub mod chacha;",
                "chacha.rs" to
                    """
                    use cfg_if::cfg_if;
                    cfg_if! {
                        if #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))] {
                            #[macro_use]
                            mod ffi;
                        } else {
                            mod fallback;
                        }
                    }
                    pub fn rounds(a: u32) -> u32 {
                        #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
                        { twice!(a) }
                        #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
                        { fallback::single(a) }
                    }
                    """.trimIndent(),
                "chacha/ffi.rs" to "macro_rules! twice { ( ${'$'}a:expr ) => { ${'$'}a * 2 }; }",
                "chacha/fallback.rs" to "pub(super) fn single(a: u32) -> u32 { a }",
            )
        assertContains(file("targets/aarch64/aarch64Main:chacha/ChachaAarch64.kt"), "a * 2u")
        assertContains(file("targets/portable/portableMain:chacha/ChachaPortable.kt"), "single(a)")
    }

    /** Beneath an architecture, what differs by `target_os` or `target_feature` is written once for the targets it is alike on. */
    @Test
    fun whatDiffersBySystemIsWrittenBeneathItsArchitecture() {
        val file =
            translate(
                "systems",
                "lib.rs" to "#[cfg(target_arch = \"aarch64\")]\npub mod arm;",
                "arm.rs" to DETECTION,
                "arm/darwin.rs" to "pub const FORCE: u32 = 3;\npub fn detect_features() -> u32 { 5 }",
                "arm/linux.rs" to "pub const FORCE: u32 = 4;\npub fn detect_features() -> u32 { 6 }",
            )
        val arm = file("targets/aarch64/aarch64Main:arm/Arm.kt")
        assertContains(arm, "public expect fun detectFeatures(): UInt")
        assertContains(arm, "public expect val AES: UInt")
        assertContains(arm, "public fun get(): UInt = AES or detectFeatures()")

        val apple = file("apple/appleMain:arm/ArmApple.kt")
        assertContains(apple, "import io.github.kotlinmania.demo.arm.darwin.FORCE")
        assertContains(apple, "public actual fun detectFeatures(): UInt = io.github.kotlinmania.demo.arm.darwin.detectFeatures()")
        assertContains(apple, "if (true) {")

        val linux = file("native/linux/linuxArm64Main:arm/ArmLinux.kt")
        assertContains(linux, "public actual fun detectFeatures(): UInt = io.github.kotlinmania.demo.arm.linux.detectFeatures()")
        assertContains(linux, "if (false) {")

        // One artifact serves every system there, so it holds only what they all have.
        val host = file("targets/aarch64/ffi/aarch64Main/jvmMain:arm/ArmHost.kt")
        assertContains(host, "public actual val FORCE: UInt = 0u")
        assertContains(host, "if (false) {")
    }

    /** An item that every target of the architectures compiles alike stays in common code, whatever its `cfg` names. */
    @Test
    fun anItemForEverySystemIsNotDivided() {
        val file =
            translate(
                "everywhere",
                "lib.rs" to "pub mod rand;",
                "rand.rs" to
                    """
                    #[cfg(any(target_vendor = "apple", target_os = "android", target_os = "linux", target_os = "windows"))]
                    pub fn fill() -> u8 { 1 }
                    """.trimIndent(),
            )
        assertContains(file("common/commonMain:rand/Rand.kt"), "public fun fill(): UByte = 1u.toUByte()")
    }

    /** The JVM names a class for each file: one module's bindings in common code and for an architecture are two. */
    @Test
    fun theBindingsOfAnArchitecturesPartHaveFilesOfTheirOwn() {
        val file = translate("bindings", "lib.rs" to "pub mod limb;", "limb.rs" to LIMB)
        assertContains(file("jvm/jvmMain:limb/LimbJvmActuals.kt"), "actual fun limbsAdd(a: UInt): UInt")
        assertContains(file("targets/aarch64/ffi/aarch64Main/jvmMain:limb/LimbAarch64JvmActuals.kt"), "actual fun limbsMul(a: UInt): UInt")
        assertFails { file("targets/aarch64/ffi/aarch64Main/wasmJsMain:limb/LimbAarch64WasmJsActuals.kt") }
        assertContains(file("targets/x86_64/ffi/x86_64Main/jvmMain:limb/LimbX8664JvmActuals.kt"), "actual fun limbsMul(a: UInt): UInt")
    }

    /**
     * Tests that both take a plain `fn` pointer are in one package, whichever source set each is in: the interface for
     * it is declared once. What a test of one architecture imports within its body is not imported by the others.
     */
    @Test
    fun testsOfAnArchitectureShareWhatTheCommonOnesDeclare() {
        val file = translate("shared-tests", "lib.rs" to "pub mod mont;\npub mod cpu;", "cpu.rs" to "#[cfg(target_arch = \"aarch64\")]\npub mod arm;", "cpu/arm.rs" to "pub struct Neon;", "mont.rs" to MONT)
        val common = file("common/commonTest:mont/MontInlineTests.kt")
        val arm = file("apple/macos/macosArm64Test:mont/MontMacosArm64InlineTests.kt")
        assertContains(common, "fun interface CheckFCallback")
        assertFalse("Neon" in common, common)
        assertFalse("fun interface" in arm, arm)
        assertContains(arm, "fun checkNeon(f: CheckFCallback, a: UInt)")
        assertContains(arm, "import io.github.kotlinmania.demo.cpu.arm.Neon")
    }

    /** Where the crate has no assembly of a function, it exports the same symbol from Rust, and the call is to that. */
    @Test
    fun aSymbolThatTheModuleExportsFromRustIsCalledAsTheKotlinFunction() {
        val file = translate("exported", "lib.rs" to "pub mod mont;", "mont.rs" to EXPORTED)
        val portable = file("targets/portable/portableMain:mont/MontPortable.kt")
        assertContains(portable, "fun mulMont(a1: UInt): UInt = io.github.kotlinmania.demo.mont.mulMont(a1)")
        assertFalse("expect fun" in portable, portable)
        assertContains(file("targets/aarch64/aarch64Main:mont/MontAarch64.kt"), "internal expect fun mulExternMulMont(a1: UInt): UInt")
    }

    /** Parent `expect` declarations retain type imports used in their signatures without pulling child body function imports matching the declared name. */
    @Test
    fun expectDeclarationNamesDoNotPullBodyOnlyImportsFromChildParts() {
        val file =
            translate(
                "expect-imports",
                "lib.rs" to "pub mod cpu;\npub mod caller;",
                "cpu.rs" to
                    CPU.replace(
                        "self.values().get_feature()",
                        """
                        #[cfg(target_os = "windows")]
                        { let _os = 1u32; return self.values().get_feature(); }
                        #[cfg(not(target_os = "windows"))]
                        { let _os = 2u32; return self.values().get_feature(); }
                        """.trimIndent(),
                    ),
                "cpu/arm.rs" to ARM,
                "cpu/intel.rs" to INTEL,
                "caller.rs" to
                    """
                    use crate::cpu::{self, GetFeature as _};
                    #[cfg(target_arch = "x86_64")]
                    pub fn has_avx(cpu: cpu::Features) -> Option<cpu::intel::Avx> {
                        cpu.get_feature()
                    }
                    """.trimIndent(),
            )
        val cpuX8664 = file("targets/x86_64/x86_64Main:cpu/CpuX8664.kt")
        assertContains(cpuX8664, "public expect fun Features.getFeatureAvx(): Avx?")
        assertContains(cpuX8664, "import io.github.kotlinmania.demo.cpu.intel.Avx")
        assertFalse("import io.github.kotlinmania.demo.cpu.intel.getFeatureAvx" in cpuX8664, cpuX8664)
    }

    private companion object {
        val EXPORTED =
            """
            pub fn mul(a: u32) -> u32 {
                extern "C" {
                    #[link_name = concat!("demo_core_", stringify!(mul_mont))]
                    fn mul_mont(a: u32) -> u32;
                }
                unsafe { mul_mont(a) }
            }
            #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
            #[export_name = concat!("demo_core_", stringify!(mul_mont))]
            unsafe extern "C" fn mul_mont(a: u32) -> u32 { a * 2 }
            """.trimIndent()

        val LIMB =
            """
            extern "C" { fn limbs_add(a: u32) -> u32; }
            pub fn add(a: u32) -> u32 { unsafe { limbs_add(a) } }
            cfg_if::cfg_if! {
                if #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))] {
                    extern "C" { fn limbs_mul(a: u32) -> u32; }
                    pub fn mul(a: u32) -> u32 { unsafe { limbs_mul(a) } }
                } else {
                    pub fn mul(a: u32) -> u32 { a * 2 }
                }
            }
            """.trimIndent()

        val MONT =
            """
            pub fn one(a: u32) -> u32 { a + 1 }
            #[cfg(test)]
            mod tests {
                use super::*;
                fn check(f: unsafe fn(u32) -> u32, a: u32) { assert_eq!(unsafe { f(a) }, a + 1); }
                #[test]
                fn everywhere() { check(one, 1); }
                #[cfg(target_arch = "aarch64")]
                fn check_neon(f: unsafe fn(u32) -> u32, a: u32) { assert_eq!(unsafe { f(a) }, a + 1); }
                #[cfg(target_arch = "aarch64")]
                #[test]
                fn on_arm() {
                    use crate::cpu::arm::Neon;
                    fn take_neon(_: Neon) {}
                    take_neon(Neon);
                    check_neon(one, 2);
                }
            }
            """.trimIndent()

        val DETECTION =
            """
            cfg_if::cfg_if! {
                if #[cfg(any(target_os = "ios", target_os = "macos", target_os = "tvos", target_os = "watchos"))] {
                    mod darwin;
                    use darwin as detect;
                } else if #[cfg(any(target_os = "android", target_os = "linux"))] {
                    mod linux;
                    use linux as detect;
                } else {
                    mod detect { pub const FORCE: u32 = 0; pub fn detect_features() -> u32 { 0 } }
                }
            }
            pub mod flags {
                pub const AES: u32 = if cfg!(target_feature = "aes") { 1 } else { 0 };
                pub fn get() -> u32 { AES | super::detect::detect_features() }
                pub fn force() -> u32 { super::detect::FORCE }
            }
            """.trimIndent()

        val FLAGS =
            """
            cfg_if::cfg_if! {
                if #[cfg(target_arch = "aarch64")] {
                    mod flags { pub(super) fn get_or_init() -> u32 { 8 } pub(super) const STATIC: u32 = 1; }
                } else if #[cfg(target_arch = "x86_64")] {
                    mod flags { pub(super) fn get_or_init() -> u32 { 9 } pub(super) const STATIC: u32 = 2; }
                } else {
                    mod flags { pub(super) fn get_or_init() -> u32 { 0 } pub(super) const STATIC: u32 = 0; }
                }
            }
            pub fn features() -> u32 { flags::get_or_init() }
            pub const CAPS: u32 = flags::STATIC & 3;
            pub fn same(a: u32) -> u32 { a + CAPS }
            """.trimIndent()

        val AES =
            """
            use super::cpu;
            pub struct Hw { k: u32 }
            impl Hw { pub fn new(k: u32) -> Self { Hw { k } } pub fn run(&self, a: u32) -> u32 { self.k + a } }
            pub(super) enum Key {
                #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
                Hw(Hw),
                Fallback(u32),
            }
            impl Key {
                pub fn new(bytes: &[u8; 16], features: u32) -> Result<Self, ()> {
                    #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
                    if features != 0 { return Ok(Self::Hw(Hw::new(features))); }
                    Ok(Self::Fallback(features))
                }
                pub fn encrypt(&self, a: u32) -> u32 {
                    match self {
                        #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
                        Key::Hw(k) => k.run(a),
                        Key::Fallback(k) => *k + a,
                    }
                }
            }
            pub struct Pair { pub a: u32 }
            impl Pair { pub fn len(&self) -> u32 { self.a } }
            #[cfg(target_arch = "aarch64")]
            impl Pair { pub fn twice(&self) -> u32 { self.a * 2 } }
            pub fn seal(bytes: &[u8; 16], a: u32) -> u32 {
                let key = Key::new(bytes, cpu::features());
                match key { Ok(k) => k.encrypt(a), Err(()) => 0 }
            }
            #[cfg(target_arch = "x86_64")]
            extern "C" { fn avx_only(a: u32) -> u32; }
            #[cfg(target_arch = "x86_64")]
            pub fn avx(a: u32) -> u32 { unsafe { avx_only(a) } }
            """.trimIndent()

        val CPU =
            """
            pub(crate) use self::features::Features;
            macro_rules! impl_get_feature {
                { features: [ ${'$'}( { ( ${'$'}( ${'$'}arch:expr ),+ ) => ${'$'}Name:ident }, )+ ], } => {
                    ${'$'}(
                        #[cfg(any( ${'$'}( target_arch = ${'$'}arch ),+ ))]
                        #[derive(Clone, Copy)]
                        pub(crate) struct ${'$'}Name(crate::cpu::Features);
                        #[cfg(any( ${'$'}( target_arch = ${'$'}arch ),+ ))]
                        impl ${'$'}Name { const fn mask() -> u32 { 1 << (Shift::${'$'}Name as u32) } }
                        #[cfg(any( ${'$'}( target_arch = ${'$'}arch ),+ ))]
                        impl crate::cpu::GetFeature<${'$'}Name> for super::features::Values {
                            fn get_feature(&self) -> Option<${'$'}Name> {
                                const MASK: u32 = ${'$'}Name::mask();
                                if (self.values() & MASK) == MASK { Some(${'$'}Name(self.cpu())) } else { None }
                            }
                        }
                    )+
                    #[repr(u32)]
                    enum Shift { ${'$'}( #[cfg(any( ${'$'}( target_arch = ${'$'}arch ),+ ))] ${'$'}Name, )+ Initialized }
                }
            }
            #[cfg(target_arch = "aarch64")]
            pub mod arm;
            #[cfg(target_arch = "x86_64")]
            pub mod intel;
            pub(crate) trait GetFeature<T> { fn get_feature(&self) -> Option<T>; }
            impl GetFeature<()> for features::Values { fn get_feature(&self) -> Option<()> { Some(()) } }
            impl<A, B> GetFeature<(A, B)> for features::Values where features::Values: GetFeature<A>, features::Values: GetFeature<B>, {
                fn get_feature(&self) -> Option<(A, B)> {
                    match (self.get_feature(), self.get_feature()) { (Some(a), Some(b)) => Some((a, b)), _ => None }
                }
            }
            impl<F> GetFeature<F> for Features where features::Values: GetFeature<F>, {
                fn get_feature(&self) -> Option<F> { self.values().get_feature() }
            }
            pub(crate) fn features() -> Features { Features::start() }
            mod features {
                #[derive(Copy, Clone)]
                pub(crate) struct Features(u32);
                impl Features {
                    pub fn start() -> Features { Features(3) }
                    pub fn values(self) -> Values { Values { values: self.0, cpu: self } }
                }
                pub struct Values { values: u32, cpu: Features }
                impl Values { pub(super) fn values(&self) -> u32 { self.values } pub(super) fn cpu(&self) -> Features { self.cpu } }
            }
            """.trimIndent()

        val ARM =
            """
            impl_get_feature! { features: [ { ("aarch64") => Neon }, { ("aarch64") => Aes }, ], }
            """.trimIndent()

        val INTEL =
            """
            impl_get_feature! { features: [ { ("x86_64") => Aes }, { ("x86_64") => Ssse3 }, { ("x86_64") => Avx }, ], }
            """.trimIndent()

        val AES_FROM_FEATURES =
            """
            use crate::cpu::{self, GetFeature as _};
            #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
            pub(crate) mod hw;
            #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
            pub(crate) mod vp;
            pub enum Key { #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))] Hw(hw::Key), #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))] Vp(vp::Key), Fallback(u32) }
            impl Key {
                pub(crate) fn new(bytes: &[u8; 16], cpu_features: cpu::Features) -> Result<Self, ()> {
                    #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
                    if let Some(hw_features) = cpu_features.get_feature() {
                        return Ok(Self::Hw(hw::Key::new(bytes, hw_features, cpu_features.get_feature())?));
                    }
                    #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
                    if let Some(vp_features) = cpu_features.get_feature() {
                        return Ok(Self::Vp(vp::Key::new(bytes, vp_features)?));
                    }
                    Ok(Self::Fallback(1))
                }
                #[cfg(target_arch = "x86_64")]
                pub(crate) fn both(cpu: cpu::Features) -> bool {
                    use cpu::intel::{Aes, Avx};
                    matches!(cpu.get_feature(), Some((Aes { .. }, Avx { .. })))
                }
                #[cfg(target_arch = "aarch64")]
                pub(crate) fn both(cpu: cpu::Features) -> bool {
                    if let (Some(aes), Some(neon)) = (cpu.get_feature(), cpu.get_feature()) { return hw::use_both(aes, neon); }
                    false
                }
            }
            """.trimIndent()

        val HW =
            """
            use crate::cpu;
            cfg_if::cfg_if! {
                if #[cfg(target_arch = "aarch64")] {
                    pub(in super::super) type RequiredCpuFeatures = cpu::arm::Aes;
                    pub(in super::super) type OptionalCpuFeatures = ();
                } else if #[cfg(target_arch = "x86_64")] {
                    use cpu::intel::{Aes, Avx, Ssse3};
                    pub(in super::super) type RequiredCpuFeatures = (Aes, Ssse3);
                    pub(in super::super) type OptionalCpuFeatures = Avx;
                }
            }
            pub struct Key { k: u32 }
            impl Key {
                pub(crate) fn new(bytes: &[u8; 16], _required: RequiredCpuFeatures, optional: Option<OptionalCpuFeatures>) -> Result<Self, ()> {
                    Ok(Key { k: if optional.is_some() { 1 } else { 2 } })
                }
            }
            #[cfg(target_arch = "aarch64")]
            pub(crate) fn use_both(_a: cpu::arm::Aes, _b: cpu::arm::Neon) -> bool { true }
            """.trimIndent()

        val VP =
            """
            use crate::cpu;
            #[cfg(target_arch = "aarch64")]
            type RequiredCpuFeatures = cpu::arm::Neon;
            #[cfg(target_arch = "x86_64")]
            pub(in super::super) type RequiredCpuFeatures = cpu::intel::Ssse3;
            pub struct Key { k: u32 }
            impl Key {
                pub(crate) fn new(_bytes: &[u8; 16], _cpu: RequiredCpuFeatures) -> Result<Self, ()> { Ok(Key { k: 3 }) }
            }
            """.trimIndent()
    }
}
