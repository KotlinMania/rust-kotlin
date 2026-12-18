package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import io.github.kotlinmania.io.files.Path as KmPath

/** A number given to a function of a dependency is of the type that the dependency's Kotlin has for it. */
class DependencyNumbersTest {
    private val root = KmPath("build/test-scratch/dependency-numbers-test")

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
    fun startEmpty() = leaveNothing()

    @AfterTest
    fun leaveNothing() {
        clearCargoDiscoveryCache()
        deleteTree(root)
    }

    /** Translates [SOURCE] beside a `libc` written as [libc], in the folder [name]: what is read of a dependency is kept by its path. */
    private fun translated(name: String, libc: String): String {
        val root = KmPath(root, name)
        writeFile(KmPath(root, "libc-kotlin/rustkotlin.properties"), "project.namespace=io.github.kotlinmania.libc\n")
        writeFile(KmPath(root, "libc-kotlin/src/common/commonMain/kotlin/Libc.kt"), "package io.github.kotlinmania.libc\n$libc")
        val repo = KmPath(root, "demo-kotlin")
        writeFile(
            KmPath(repo, "gradle.properties"),
            "project.group=io.github.kotlinmania\nproject.name=demo-kotlin\nproject.namespace=io.github.kotlinmania.demo\nproject.features=\n",
        )
        writeFile(KmPath(repo, "tmp/demo/Cargo.toml"), "[package]\nname = \"demo\"\nversion = \"0.1.0\"\n\n[dependencies]\nlibc = \"0.2\"\n")
        writeFile(KmPath(repo, "tmp/demo/src/lib.rs"), SOURCE)
        runSingleFileCommand(args = arrayOf("-r", "--force", KmPath(repo, "tmp/demo/src").toString(), "-o", repo.toString()), report = {})
        return readKmFileText(KmPath(repo, "src/common/commonMain/kotlin/io/github/kotlinmania/demo/DemoFunctions.kt"))
    }

    @Test
    fun anAliasOfTheDependencyIsFollowed() {
        val text = translated("aliases", "$ALIASES$FUNCTIONS")
        assertContains(text, "sized(0uL, 3)")
    }

    @Test
    fun withoutAnAliasItIsTheTypeOfTheLibrary() {
        assertContains(translated("types", FUNCTIONS), "sized(0u.toUsize(), 3.toCInt())")
    }

    @Test
    fun anAliasThatDiffersByTargetTellsNothing() {
        translated("targets", "${ALIASES}public typealias SizeT = UInt\n$FUNCTIONS")
        val anchor = KmPath(root, "targets/demo-kotlin/tmp/demo/src/lib.rs").toString()
        val found = discoverExternalCrateAbiFromDisk(anchor, mapOf("libc" to "io.github.kotlinmania.libc"), CfgTargetProfile())
        assertEquals(listOf("", "Int"), found.fnParamSimpleTypes["sized"])
    }

    /** The name of `libc` for a number of C's is written as the library's own type, so that its layout is meant as well. */
    @Test
    fun aNumberNamedByLibcIsMeasuredAsCs() {
        assertContains(translated("layouts", FUNCTIONS), "alignOf<CChar>(typeLayoutT = PrimitiveLayouts.C_CHAR)")
    }

    private companion object {
        const val SOURCE = """
use libc::c_char;
pub fn call() { unsafe { libc::sized(0, 3); } }
pub fn aligned() -> usize { core::mem::align_of::<c_char>() }
"""

        /** A port of `libc` names C's `ulong` by the name of Kotlin's type, which that is an alias of in the end. */
        const val ALIASES =
            "public typealias SizeT = UintptrT\npublic typealias UintptrT = ULong\npublic typealias ULong = CUlong\npublic typealias CInt = Int\n"

        const val FUNCTIONS = "public fun sized(size: SizeT, flags: CInt): Unit {\n}\n"
    }
}
