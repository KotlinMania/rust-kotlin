package io.github.kotlinmania.rustkotlin

import io.github.kotlinmania.io.buffered
import io.github.kotlinmania.io.files.SystemFileSystem
import io.github.kotlinmania.io.writeString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertTrue
import io.github.kotlinmania.io.files.Path as KmPath

/**
 * Constants of files that need each other while they start up are computed when they are first read.
 */
class StartUpOrderTest {
    private val root = KmPath("build/test-scratch/start-up-order-test")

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

    private val constants by lazy {
        translate(
            "constants",
            "lib.rs" to CONSTANTS_LIB,
            "alone.rs" to CONSTANTS_ALONE,
            "table.rs" to CONSTANTS_TABLE,
            "width.rs" to CONSTANTS_WIDTH,
        )
    }

    @Test
    fun filesThatNeedEachOtherComputeTheirConstantsWhenTheyAreRead() {
        val table = constants("common/commonMain:table/Table.kt")
        assertContains(table, "public val WORDS: Usize by lazy {")
        assertContains(table, "public val FIRST: RustArray<ULong> by lazy {")
        assertContains(table, "public val LEN: Usize by lazy { BYTES * 2u.toUsize() }")
        val width = constants("common/commonMain:width/Width.kt")
        assertContains(width, "public val BYTES: Usize by lazy {")
        assertContains(width, "public val TOTAL: Usize by lazy {")
    }

    @Test
    fun aPlainNumberIsThereFromTheStart() {
        assertContains(constants("common/commonMain:table/Table.kt"), "public val LITERAL: Usize = 5u.toUsize()")
        assertContains(constants("common/commonMain:width/Width.kt"), "public val BITS: Usize = 256u.toUsize()")
    }

    @Test
    fun aFileThatNobodyInTheRingNeedsStaysAsItIs() {
        assertContains(constants("common/commonMain:alone/Alone.kt"), "public val TWICE: Usize = BYTES * 2u")
    }

    @Test
    fun aConstantThatNamesAnotherOneReadsIt() {
        assertContains(constants("common/commonMain:alone/Alone.kt"), "public val LITERAL: Usize\n    get() = LITERAL")
    }

    @Test
    fun aCheckComesAfterTheConstantsItReads() {
        val width = constants("common/commonMain:width/Width.kt")
        assertTrue(width.indexOf("check(TOTAL > 4u)") > width.indexOf("public val TOTAL: Usize"))
    }

    private companion object {
        const val CONSTANTS_LIB = """
pub mod table;
pub mod width;
pub mod alone;
"""

        const val CONSTANTS_ALONE = """
use crate::width;

pub const TWICE: usize = width::BYTES * 2;
pub const LITERAL: usize = crate::table::LITERAL;
"""

        const val CONSTANTS_TABLE = """
use crate::width;

pub const WORDS: usize = width::BYTES / 8;
pub const FIRST: [u64; WORDS] = width::filled(3);
pub const LITERAL: usize = 5;

pub struct Table {
    pub words: [u64; WORDS],
}

impl Table {
    pub const LEN: usize = width::BYTES * 2;
}
"""

        const val CONSTANTS_WIDTH = """
use crate::table::{self, Table};

const _CHECKED: () = assert!(TOTAL > 4);

pub const BITS: usize = 256;
pub const BYTES: usize = BITS / 8;
pub const TOTAL: usize = table::WORDS + Table::LEN;

pub const fn filled(value: u64) -> [u64; 4] {
    [value; 4]
}
"""
    }
}
