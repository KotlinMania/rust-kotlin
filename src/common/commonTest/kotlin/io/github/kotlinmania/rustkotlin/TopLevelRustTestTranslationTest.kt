package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class TopLevelRustTestTranslationTest {
    private val nonWindowsTestRoots = mapOf(
        "src/native/posix/posixTest" to "Posix",
        "src/jvm/jvmTest" to "Jvm",
        "src/android/jvm/androidHostTest" to "AndroidHost",
        "src/android/jvm/androidDeviceTest" to "AndroidDevice",
        "src/js/jsTest" to "Js",
        "src/js/wasm/wasmJsTest" to "WasmJs",
        "src/js/wasm/wasmWasiTest" to "WasmWasi",
    )

    private val scopedTestsSource =
            """
            pub fn product_helper() -> i32 { 3 }

            #[cfg(test)]
            mod tests {
                use super::product_helper;

                fn common_helper() -> i32 { product_helper() }

                #[test]
                fn common_case() { assert_eq!(common_helper(), 3); }

                #[cfg(windows)]
                fn windows_helper() -> i32 { 47 }

                #[test]
                fn windows_statement_case() {
                    assert_eq!(common_helper(), 3);
                    #[cfg(windows)]
                    assert_eq!(windows_helper(), 47);
                }

                #[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
                fn architecture_helper() -> i32 { common_helper() }

                #[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
                #[test]
                fn architecture_case() {
                    assert_eq!(architecture_helper(), 3);
                    #[cfg(windows)]
                    assert_eq!(77, 77);
                }

                #[cfg(target_os = "linux")]
                fn linux_helper() -> i32 { 91 }

                #[cfg(target_os = "linux")]
                #[test]
                fn linux_case() { assert_eq!(linux_helper(), 91); }

                #[cfg(unix)]
                #[test]
                fn posix_case() {
                    assert_eq!(common_helper(), 3);
                    #[cfg(target_os = "linux")]
                    assert_eq!(linux_helper(), 91);
                }
            }
            """.trimIndent()

    @Test
    fun cfgTestsFollowConcreteNativeSourceSetsAndKeepTheirHelpers() {
        val header = FileHeaderContext(testClassName = "MapInlineTests")
        val planned = planInlineRustTests(scopedTestsSource, header, CfgSourcePartition.Core, emptySet())
        val byRoot = planned.associateBy { it.partition.testRoot }
        assertEquals(planned.size, byRoot.size)

        fun rendered(root: String): String = renderInlineRustTestPartition(byRoot.getValue(root), header).text

        val common = rendered("src/common/commonTest")
        assertContains(common, "fun commonHelper()")
        assertContains(common, "productHelper()")
        assertContains(common, "fun commonCase()")
        assertFalse(common.contains("fun architectureCase()"), common)
        assertFalse(common.contains("fun linuxCase()"), common)
        assertFalse(common.contains("fun windowsStatementCase()"), common)

        val architectureRoots = mapOf(
            "src/native/linux/linuxX64Test" to "linux",
            "src/native/mingw/mingwX64Test" to "windows",
            "src/android/native/androidNativeX64Test" to "android",
        )
        for ((root, os) in architectureRoots) {
            val profile = byRoot.getValue(root).profile
            assertEquals("x86_64", profile.targetArch)
            assertEquals(os, profile.targetOs)
            val kotlin = rendered(root)
            assertContains(kotlin, "fun architectureHelper()")
            assertContains(kotlin, "fun architectureCase()")
            assertFalse(kotlin.contains("fun commonHelper()"), kotlin)
            assertEquals(os == "windows", "77" in kotlin, kotlin)
        }

        val linux = rendered("src/native/linux/linuxTest")
        assertContains(linux, "fun linuxHelper()")
        assertContains(linux, "fun linuxCase()")
        assertContains(linux, "fun posixCase()")
        assertEquals(2, Regex("""linuxHelper\(\)""").findAll(linux.substringAfter("class MapInlineTests")).count())
        assertFalse(linux.contains("fun architectureCase()"), linux)

        val macos = rendered("src/apple/macos/macosArm64Test")
        assertContains(macos, "fun posixCase()")
        assertFalse(macos.contains("linuxHelper()"), macos)
        assertFalse(macos.contains("fun architectureCase()"), macos)

        val windows = rendered("src/native/mingw/mingwX64Test")
        assertContains(windows, "fun windowsStatementCase()")
        assertContains(windows, "windowsHelper() == 47")
        for (root in nonWindowsTestRoots.keys) {
            val kotlin = rendered(root)
            assertContains(kotlin, "fun windowsStatementCase()")
            assertFalse(kotlin.contains("windowsHelper()"), kotlin)
        }
    }

    @Test
    fun cliWritesRoutedTestSuitesUnderTheirKotlinProjectSourceRoots() {
        val sourcePath = "/crate/src/lib.rs"
        val packageName = "io.github.kotlinmania.inlinecase"
        val packagePath = packageName.replace('.', '/')
        val properties = "project.group=io.github.kotlinmania\nproject.namespace=$packageName\n"
        val writes = linkedMapOf<String, String>()
        val scannedTestProfiles = mutableListOf<CfgTargetProfile>()
        runSingleFileCommand(
            args = arrayOf("translate", "-r", "--force", "-o", "/proj", "/crate/src"),
            read = { path ->
                assertEquals(sourcePath, path)
                scopedTestsSource
            },
            readExistingOrNull = { path -> if (path == "/proj/gradle.properties") properties else null },
            writeForce = { path, kotlin -> writes[path] = kotlin },
            exists = { path -> path in writes || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "/crate/src" },
            collectRustFiles = { listOf(sourcePath) },
            report = {},
            resolveRustKotlinProperties = { RustKotlinProperties(projectGroup = "io.github.kotlinmania", projectNamespace = packageName) },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, _, _, _ ->
                val profile = TranslationSession.cfgTargetProfile
                if ("test" in profile.enabledCfgFlags) scannedTestProfiles += profile
                CrateRawAbiMetadata()
            },
        )

        fun output(root: String, suite: String): String {
            val kotlin = writes.getValue("/proj/$root/kotlin/$packagePath/$suite.kt")
            assertContains(kotlin, "class $suite")
            return kotlin
        }
        val common = output("src/common/commonTest", "InlinecaseInlineTests")
        val linux = output("src/native/linux/linuxTest", "InlinecaseLinuxInlineTests")
        val x64 = output("src/native/linux/linuxX64Test", "InlinecaseLinuxX64InlineTests")
        val windows = output("src/native/mingw/mingwX64Test", "InlinecaseMingwX64InlineTests")
        val android = output("src/android/native/androidNativeX64Test", "InlinecaseAndroidNativeX64InlineTests")
        assertContains(common, "internal fun commonHelper()")
        assertContains(linux, "fun linuxCase()")
        assertContains(x64, "fun architectureCase()")
        assertContains(windows, "77")
        assertContains(android, "fun architectureCase()")
        assertFalse(x64.contains("fun commonHelper()"), x64)
        assertContains(x64, "commonHelper()")
        assertFalse(common.contains("fun windowsStatementCase()"), common)
        assertContains(windows, "windowsHelper() == 47")
        for ((root, suffix) in nonWindowsTestRoots) {
            val kotlin = output(root, "Inlinecase${suffix}InlineTests")
            assertContains(kotlin, "fun windowsStatementCase()")
            assertFalse(kotlin.contains("windowsHelper()"), kotlin)
        }
        assertEquals(nonWindowsTestRoots.size + 1, writes.values.count { "fun windowsStatementCase()" in it })
        val scannedX64Platforms = scannedTestProfiles.filter { it.targetArch == "x86_64" }.mapNotNull { it.targetOs }.toSet()
        assertEquals(setOf("linux", "windows", "android"), scannedX64Platforms)
    }

    @Test
    fun originalThreadDescriptorTestStaysOutOfProductSource() {
        // Original top-level test from thread_local 1.1.9/src/thread_id.rs.
        val source =
            """
            #[test]
            fn test_thread() {
                let thread = Thread::new(0);
                assert_eq!(thread.id, 0);
                assert_eq!(thread.bucket, 0);
                assert_eq!(thread.bucket_size, 1);
                assert_eq!(thread.index, 0);
            
                let thread = Thread::new(1);
                assert_eq!(thread.id, 1);
                assert_eq!(thread.bucket, 1);
                assert_eq!(thread.bucket_size, 2);
                assert_eq!(thread.index, 0);
            
                let thread = Thread::new(2);
                assert_eq!(thread.id, 2);
                assert_eq!(thread.bucket, 1);
                assert_eq!(thread.bucket_size, 2);
                assert_eq!(thread.index, 1);
            
                let thread = Thread::new(3);
                assert_eq!(thread.id, 3);
                assert_eq!(thread.bucket, 2);
                assert_eq!(thread.bucket_size, 4);
                assert_eq!(thread.index, 0);
            
                let thread = Thread::new(19);
                assert_eq!(thread.id, 19);
                assert_eq!(thread.bucket, 4);
                assert_eq!(thread.bucket_size, 16);
                assert_eq!(thread.index, 4);
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                cfgTargetProfile = CfgTargetProfile(disabledCfgFlags = setOf("test")),
            )
        val product = translateRustSourceToKotlin(recognizeRust(source), header)
        assertFalse(product.contains("fun testThread"))
        val tests = assertNotNull(renderInlineRustTests(source, header))
        assertContains(tests.text, "fun testThread")
        assertContains(tests.text, "@kotlin.test.Test")
    }
}
