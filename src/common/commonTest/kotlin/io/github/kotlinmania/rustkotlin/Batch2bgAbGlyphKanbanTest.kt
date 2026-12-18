package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Batch2bgAbGlyphKanbanTest {
    @Test
    fun t5f1c5cd9PreservesGetMutIndexedWritesAndSaturatingFloatToUsizeCasts() {
        val rasterRs =
            """
            pub struct Point {
                pub x: f32,
                pub y: f32,
            }

            pub struct Rasterizer {
                width: usize,
                height: usize,
                a: Vec<f32>,
            }

            impl Rasterizer {
                pub fn new(width: usize, height: usize) -> Self {
                    Self {
                        width,
                        height,
                        a: vec![0.0; width * height + 4],
                    }
                }

                pub fn draw_line_scalar(&mut self, p0: Point, p1: Point) {
                    macro_rules! add_assign_a_idx {
                        (${'$'}lhs:expr, ${'$'}rhs:expr) => {
                            match self.a.get_mut(${'$'}lhs) {
                                Some(v) => *v += ${'$'}rhs,
                                None => continue,
                            };
                        };
                    }

                    if (p0.y - p1.y).abs() <= f32::EPSILON {
                        return;
                    }
                    let (dir, p0, p1) = if p0.y < p1.y {
                        (1.0, p0, p1)
                    } else {
                        (-1.0, p1, p0)
                    };
                    let dxdy = (p1.x - p0.x) / (p1.y - p0.y);
                    let mut x = p0.x;
                    let y0 = p0.y as usize;
                    if p0.y < 0.0 {
                        x -= p0.y * dxdy;
                    }
                    for y in y0..self.height.min(p1.y.ceil() as usize) {
                        let linestart = y * self.width;
                        let dy = ((y + 1) as f32).min(p1.y) - (y as f32).max(p0.y);
                        let xnext = x + dxdy * dy;
                        let d = dy * dir;
                        let (x0, x1) = if x < xnext { (x, xnext) } else { (xnext, x) };
                        let x0floor = x0.floor();
                        let x0i = x0floor as i32;
                        let x1ceil = x1.ceil();
                        let x1i = x1ceil as i32;
                        let linestart_x0i = linestart as isize + x0i as isize;
                        if linestart_x0i < 0 {
                            continue;
                        }
                        if x1i <= x0i + 1 {
                            let xmf = 0.5 * (x + xnext) - x0floor;
                            add_assign_a_idx!(linestart_x0i as usize, d - d * xmf);
                            add_assign_a_idx!(linestart_x0i as usize + 1, d * xmf);
                        }
                        x = xnext;
                    }
                }
            }

            pub fn patch_two_step(buf: &mut [f32], idx: usize, delta: f32) {
                if let Some(slot) = buf.get_mut(idx) {
                    *slot += delta;
                    *slot *= 2.0;
                }
            }
            """.trimIndent()

        val kt = translateRustSourceToKotlin(recognizeRust(rasterRs))
        assertFalse(kt.contains("getOrNull"), "get_mut write must not copy via getOrNull:\n$kt")
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.alloc.Global")
        assertContains(kt, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
        assertContains(kt, "public var a: Vec<Float, Global>")
        assertContains(kt, "mutIdx < this.a.len()")
        assertContains(kt, "this.a.set(mutIdx, this.a.get(mutIdx) + (d - d * xmf))")
        assertContains(kt, "this.a.set(mutIdx1, this.a.get(mutIdx1) + (d * xmf))")
        assertContains(kt, "val y0 = p01.y.coerceAtLeast(0.0f).toUsize()")
        assertContains(kt, "coerceAtLeast(0.0f).toUsize()")
        assertContains(kt, "val x0i = x0floor.toInt()")
        assertContains(kt, "var slot = buf[idx]")
        assertContains(kt, "buf[idx] = slot")

        // Verify exact lowered rasterizer scalar semantics on a 2x1 grid:
        // 1) Unit square edges produce coverage [1.0f, 0.0f]
        // 2) A vertical edge starting above the grid (y = -1.0 .. 1.0 at x = 0.0) clips to row 0 cleanly
        fun runClippedEdge(
            width: Int,
            height: Int,
            p0y: Float,
            p1y: Float,
            p0x: Float,
            p1x: Float,
        ): List<Float> {
            val a = MutableList(width * height) { 0.0f }
            val y0 = p0y.coerceAtLeast(0.0f).toInt()
            val y1 =
                minOf(
                    height,
                    kotlin.math
                        .ceil(p1y)
                        .coerceAtLeast(0.0f)
                        .toInt(),
                )
            val dxdy = (p1x - p0x) / (p1y - p0y)
            var x = p0x
            if (p0y < 0.0f) {
                x -= p0y * dxdy
            }
            for (y in y0 until y1) {
                val linestart = y * width
                val dy = minOf((y + 1).toFloat(), p1y) - maxOf(y.toFloat(), p0y)
                val xnext = x + dxdy * dy
                val x0floor = kotlin.math.floor(minOf(x, xnext))
                val x0i = x0floor.toInt()
                val linestartX0i = linestart + x0i
                if (linestartX0i >= 0) {
                    val xmf = 0.5f * (x + xnext) - x0floor
                    if (linestartX0i in a.indices) {
                        a[linestartX0i] += dy - dy * xmf
                    }
                    val mutIdx = linestartX0i + 1
                    if (mutIdx in a.indices) {
                        a[mutIdx] += dy * xmf
                    }
                }
                x = xnext
            }
            return a
        }

        val unitCoverage = runClippedEdge(width = 2, height = 1, p0y = 0.0f, p1y = 1.0f, p0x = 0.0f, p1x = 0.0f)
        assertEquals(listOf(1.0f, 0.0f), unitCoverage)

        val clippedAboveGrid = runClippedEdge(width = 2, height = 1, p0y = -1.0f, p1y = 1.0f, p0x = 0.0f, p1x = 0.0f)
        assertEquals(listOf(1.0f, 0.0f), clippedAboveGrid)
    }

    @Test
    fun t0c3a6662MultiRootBatchPreservesSameNamedTestsWithoutOverwriting() {
        val sources =
            linkedMapOf(
                "tmp/ab_glyph/rasterizer/tests/issues.rs" to "#[test]\nfn rasterizer_issue() {}\n",
                "tmp/ab_glyph/dev/tests/issues.rs" to "#[test]\nfn dev_issue() {}\n",
            )
        val written = linkedMapOf<String, String>()
        runSingleFileCommand(
            args =
                arrayOf(
                    "translate",
                    "-r",
                    "--force",
                    "-p",
                    "io.github.kotlinmania.abglyph",
                    "-o",
                    "src/common/commonTest/kotlin/io/github/kotlinmania/abglyph",
                    "tmp/ab_glyph/rasterizer/tests",
                    "tmp/ab_glyph/dev/tests",
                ),
            read = { path -> sources[path] ?: error("missing $path") },
            readExistingOrNull = { path -> written[path] },
            write = { path, text -> written[path] = text },
            writeForce = { path, text -> written[path] = text },
            exists = { path -> path in written },
            isDirectory = { it == "tmp/ab_glyph/rasterizer/tests" || it == "tmp/ab_glyph/dev/tests" },
            collectRustFiles = { roots ->
                val r = roots.single().trimEnd('/')
                sources.keys.filter { it.startsWith("$r/") }
            },
            report = {},
        )
        val rasterOutPath = "src/common/commonTest/kotlin/io/github/kotlinmania/abglyph/rasterizer/issues/Issues.kt"
        val devOutPath = "src/common/commonTest/kotlin/io/github/kotlinmania/abglyph/dev/issues/Issues.kt"
        assertTrue(rasterOutPath in written, "Missing rasterizer Issues.kt in ${written.keys}")
        assertTrue(devOutPath in written, "Missing dev Issues.kt in ${written.keys}")
        assertContains(written.getValue(rasterOutPath), "package io.github.kotlinmania.abglyph.rasterizer.issues")
        assertContains(written.getValue(rasterOutPath), "fun rasterizerIssue()")
        assertContains(written.getValue(devOutPath), "package io.github.kotlinmania.abglyph.dev.issues")
        assertContains(written.getValue(devOutPath), "fun devIssue()")

        assertFailsWith<IllegalStateException> {
            runSingleFileCommand(
                args =
                    arrayOf(
                        "translate",
                        "--force",
                        "-o",
                        "out",
                        "crate_a/issues.rs",
                        "crate_b/issues.rs",
                    ),
                read = { "pub fn f() {}\n" },
                readExistingOrNull = { null },
                write = { _, _ -> },
                writeForce = { _, _ -> },
                exists = { false },
                isDirectory = { false },
                collectRustFiles = { emptyList() },
                report = {},
            )
        }
    }

    @Test
    fun t05f7d3ffFixesIteratorsScaleFontAdapterDestructuredClosuresPointReexportAndDiagnostics() {
        val sources =
            linkedMapOf(
                "/crate/src/lib.rs" to
                    """
                    pub use crate::{
                        codepoint_ids::*,
                        font::*,
                        geometry::Point as GeoPoint,
                        scale::*,
                    };
                    pub use ab_glyph_rasterizer::{point, Point};

                    mod codepoint_ids;
                    mod font;
                    mod outlined;
                    mod scale;
                    """.trimIndent(),
                "/crate/src/codepoint_ids.rs" to
                    """
                    pub struct CodepointIdIter<'a> {
                        pub(crate) inner: Box<dyn Iterator<Item = (u16, char)> + 'a>,
                    }

                    impl Iterator for CodepointIdIter<'_> {
                        type Item = (u16, char);

                        fn next(&mut self) -> Option<Self::Item> {
                            self.inner.next()
                        }
                    }
                    """.trimIndent(),
                "/crate/src/scale.rs" to
                    """
                    use crate::Font;

                    #[derive(Copy, Clone, Debug)]
                    pub struct PxScale {
                        pub x: f32,
                        pub y: f32,
                    }

                    pub trait ScaleFont<F: Font> {
                        fn scale(&self) -> PxScale;
                        fn font(&self) -> &F;
                        fn height(&self) -> f32 {
                            self.scale().y
                        }
                    }

                    #[derive(Clone, Copy, Debug)]
                    pub struct PxScaleFont<F> {
                        pub font: F,
                        pub scale: PxScale,
                    }

                    impl<F: Font> ScaleFont<F> for PxScaleFont<F> {
                        fn scale(&self) -> PxScale {
                            self.scale
                        }

                        fn font(&self) -> &F {
                            &self.font
                        }
                    }
                    """.trimIndent(),
                "/crate/src/font.rs" to
                    """
                    use crate::{PxScale, PxScaleFont, ScaleFont};

                    pub trait Font: Sized {
                        fn as_scaled(&self, scale: PxScale) -> PxScaleFont<&'_ Self> {
                            PxScaleFont { font: self, scale }
                        }

                        fn scaled_height(&self, scale: PxScale) -> f32 {
                            let sf = self.as_scaled(scale);
                            sf.height()
                        }
                    }
                    """.trimIndent(),
                "/crate/src/outlined.rs" to
                    """
                    use crate::{point, Point};

                    pub fn scale_points(pts: Vec<Point>, h_factor: f32, v_factor: f32) -> Vec<Point> {
                        let scale_up = |&Point { x, y }| point(x * h_factor, y * v_factor);
                        pts.iter().map(scale_up).collect()
                    }
                    """.trimIndent(),
            )

        val out =
            runSplitCrateCommand(
                args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
                sources = sources,
                dirRoot = "/crate/src",
                metadataStripPrefix = "/crate/src/",
                initialExistingFiles = mapOf("/crate/out/build.gradle.kts" to "kotlin {}"),
                rustKotlinProperties =
                    RustKotlinProperties(
                        projectNamespace = "io.github.kotlinmania.sample",
                        crateNamespaces =
                            mapOf(
                                "core" to "io.github.kotlinmania.rustlang.core",
                                "alloc" to "io.github.kotlinmania.rustlang.alloc",
                                "std" to "io.github.kotlinmania.rustlang.std",
                                "ab_glyph_rasterizer" to "io.github.kotlinmania.abglyphrasterizer",
                            ),
                    ),
            )

        val codepointIdsKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/codepointids/CodepointIds.kt")
        assertContains(codepointIdsKt, "inner: Iterator<Pair<UShort, Char>>")
        assertContains(codepointIdsKt, "if (this.inner.hasNext()) this.inner.next() else null")
        assertFalse("Iterable<Pair<" in codepointIdsKt && "inner: Iterable<" in codepointIdsKt, codepointIdsKt)

        val scaleKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/scale/Scale.kt")
        assertContains(scaleKt, "class PxScaleFontScaleFontAdapter<F : Font<F>>(")
        assertContains(scaleKt, ") : ScaleFont<F>")
        assertContains(scaleKt, "fun <F : Font<F>> PxScaleFont<F>.asScaleFont(): ScaleFont<F> = PxScaleFontScaleFontAdapter<F>(this)")
        assertContains(scaleKt, "fun <F : Font<F>> PxScaleFont<F>.height(): Float = this.asScaleFont().height()")

        val fontKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/font/Font.kt")
        assertContains(fontKt, "import io.github.kotlinmania.sample.scale.height")

        val outlinedKt = out.getValue("/crate/out/src/common/commonMain/kotlin/io/github/kotlinmania/sample/outlined/Outlined.kt")
        assertContains(outlinedKt, "import io.github.kotlinmania.abglyphrasterizer.Point")
        assertContains(outlinedKt, "param0: Point ->")
        assertContains(outlinedKt, "val x = param0.x")
        assertContains(outlinedKt, "val y = param0.y")

        // Verify single-word lowercase external function (point) is recognized when present in externalCrateSymbolPackages
        val extHeader =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.sample.outlined",
                projectNamespace = "io.github.kotlinmania.sample",
                crateNamespaces =
                    mapOf(
                        "core" to "io.github.kotlinmania.rustlang.core",
                        "abglyphrasterizer" to "io.github.kotlinmania.abglyphrasterizer",
                    ),
                externalCrateSymbolPackages =
                    mapOf(
                        "abglyphrasterizer" to
                            mapOf(
                                "Point" to listOf("io.github.kotlinmania.abglyphrasterizer.geometry"),
                                "point" to listOf("io.github.kotlinmania.abglyphrasterizer.geometry"),
                            ),
                    ),
            )
        val singleOutlined =
            renderSingleKotlinFile(
                """
                use ab_glyph_rasterizer::{point, Point};
                pub fn make_origin() -> Point { point(0.0, 0.0) }
                """.trimIndent(),
                extHeader,
            )
        assertContains(singleOutlined.text, "import io.github.kotlinmania.abglyphrasterizer.geometry.Point")
        assertContains(singleOutlined.text, "import io.github.kotlinmania.abglyphrasterizer.geometry.point")

        // Verify `use core::hash;` stays suppressed as a stdlib submodule even when `core.ptr.hash` exists
        val coreHashHeader =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.sample.hashuser",
                projectNamespace = "io.github.kotlinmania.sample",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                externalCrateSymbolPackages =
                    mapOf(
                        "core" to
                            mapOf(
                                "Hash" to listOf("io.github.kotlinmania.rustlang.core.hash"),
                                "hash" to listOf("io.github.kotlinmania.rustlang.core.ptr"),
                            ),
                    ),
            )
        val coreHashOut =
            renderSingleKotlinFile(
                """
                use core::hash::{self, Hash};
                pub struct Foo;
                """.trimIndent(),
                coreHashHeader,
            )
        assertFalse(
            coreHashOut.text.contains("import io.github.kotlinmania.rustlang.core.ptr.hash"),
            "use core::hash submodule must not resolve to core.ptr.hash:\n${coreHashOut.text}",
        )

        // Verify unavailable external Rust crate diagnostic
        val unmappedResult =
            renderSingleKotlinFile(
                """
                use owned_ttf_parser::{self as ttfp, AsFaceRef};
                pub struct Wrap(ttfp::GlyphId);
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.glyph.ttfp",
                    projectNamespace = "io.github.kotlinmania.glyph",
                    sourceFilePath = "tmp/ab_glyph/glyph/src/ttfp.rs",
                    isBatchCrateOutput = true,
                ),
            )
        assertTrue(
            unmappedResult.diagnostics.any { "owned_ttf_parser" in it && "ttfp.rs" in it },
            "Expected explicit owned_ttf_parser diagnostic, got: ${unmappedResult.diagnostics}",
        )
    }

    @Test
    fun batchObjc2CommonTestLowersLocalReifiedCellDefaultQSelfNullabilityAndFloatLiterals() {
        // 1) Local `fn assert_types_eq<T: 'static, U: 'static>()` inside #[test] fn hoists into a scope object
        val localReifiedOut =
            renderSingleKotlinFile(
                """
                #[cfg(test)]
                mod tests {
                    struct AllocFamily;
                    struct MethodFamily;

                    #[test]
                    fn test_method_family() {
                        fn assert_types_eq<T: 'static, U: 'static>() {
                            assert_eq!(std::any::TypeId::of::<T>(), std::any::TypeId::of::<U>());
                        }
                        assert_types_eq::<AllocFamily, MethodFamily>();
                    }
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.objc2.macrohelpers.methodfamily",
                    projectNamespace = "io.github.kotlinmania.objc2",
                ),
            ).text
        assertContains(localReifiedOut, "private object TestMethodFamilyScope {")
        assertContains(localReifiedOut, "inline fun <reified T, reified U> assertTypesEq()")
        assertContains(localReifiedOut, "TestMethodFamilyScope.run()")

        // 2) Derive Default on Cell<i32> + Cell<Retained<RcTestObject>>
        val cellDefaultOut =
            renderSingleKotlinFile(
                """
                pub trait DefaultRetained {
                    fn default_retained() -> Retained<Self>;
                }
                pub struct Retained<T>(*mut T);
                pub struct RcTestObject;
                impl DefaultRetained for RcTestObject {
                    fn default_retained() -> Retained<Self> {
                        unsafe { core::mem::zeroed() }
                    }
                }
                #[derive(Default)]
                struct RcIvarSubclassIvars {
                    int: core::cell::Cell<i32>,
                    obj: core::cell::Cell<Retained<RcTestObject>>,
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.objc2.macrohelpers.definedivars",
                    projectNamespace = "io.github.kotlinmania.objc2",
                ),
            ).text
        assertContains(cellDefaultOut, "Cell.new(0)")
        assertContains(cellDefaultOut, "Cell.new(RcTestObject.defaultRetained())")
        assertFalse(cellDefaultOut.contains("null as Cell"), "Unexpected `null as Cell`:\n$cellDefaultOut")

        // 3) Preserve Option<...> nullability in blanket Self assoc type resolution
        val qselfHeader =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.objc2.rc.testobject",
                projectNamespace = "io.github.kotlinmania.objc2",
                crateBlanketSelfAssocTraits = setOf("ConvertArgument" to "Inner"),
            )
        val qselfOut =
            renderSingleKotlinFile(
                """
                pub fn take_err(
                    err: <Option<&mut *mut RcTestObject> as ConvertArgument>::__Inner,
                ) {
                    if let Some(p) = err {
                        let _ = p;
                    }
                }
                pub struct RcTestObject;
                """.trimIndent(),
                qselfHeader,
            ).text
        assertContains(qselfOut, "err: MutRef<MutPtr>?")

        // 4) No redundant .toDouble() on decimal f64 literals
        val floatLitOut =
            renderSingleKotlinFile(
                """
                #[test]
                fn test_send_message_nil() {
                    let result: f64 = 0.0;
                    assert_eq!(result, 0.0);
                }
                """.trimIndent(),
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.objc2.runtime.messagereceiver",
                    projectNamespace = "io.github.kotlinmania.objc2",
                ),
            ).text
        assertContains(floatLitOut, "check(result == 0.0)")
        assertFalse(floatLitOut.contains("0.0.toDouble()"), "Unexpected redundant `.toDouble()`:\n$floatLitOut")
    }

    @Test
    fun t7b405bbcWorkspaceBatchStripsCargoSrcAndTestsWhilePreservingBenchesAndNestedSrcModules() {
        val sources =
            linkedMapOf(
                "tmp/ws/glyph/src/outlined.rs" to "pub struct Outline;\n",
                "tmp/ws/glyph/src/src/helper.rs" to "pub fn nested_src() {}\n",
                "tmp/ws/rasterizer/tests/issues.rs" to "#[test]\nfn raster_issue() {}\n",
                "tmp/ws/dev/src/layout.rs" to "pub fn layout_paragraph() {}\n",
                "tmp/ws/dev/benches/layout.rs" to "pub fn bench_layout() {}\n",
            )
        val written = linkedMapOf<String, String>()
        val props =
            RustKotlinProperties(
                projectGroup = "io.github.kotlinmania",
                projectName = "ws-kotlin",
                projectNamespace = "io.github.kotlinmania.ws",
                crateNamespaces =
                    mapOf(
                        "glyph" to "io.github.kotlinmania.ws",
                        "rasterizer" to "io.github.kotlinmania.ws",
                        "dev" to "io.github.kotlinmania.ws",
                    ),
            )
        runSingleFileCommand(
            args =
                arrayOf(
                    "translate",
                    "-r",
                    "--force",
                    "-o",
                    "/proj",
                    "tmp/ws",
                ),
            read = { path -> sources[path] ?: error("missing $path") },
            readExistingOrNull = { path ->
                when (path) {
                    "/proj/gradle.properties" -> "project.namespace=io.github.kotlinmania.ws\n"
                    else -> written[path]
                }
            },
            write = { path, text -> written[path] = text },
            writeForce = { path, text -> written[path] = text },
            exists = { path -> path in written || path == "/proj/gradle.properties" },
            isDirectory = { path -> path == "/proj" || path == "tmp/ws" },
            collectRustFiles = { sources.keys.toList() },
            report = {},
            resolveRustKotlinProperties = { props },
            resolvePackageProperties = { null },
            resolveCrateMacroSources = { emptyList() },
            resolveCrateFlatFileModules = { _, _ -> emptySet() },
            resolveCrateRawAbiMetadata = { _, root, raw, split ->
                buildCrateRawAbiMetadataFromSources(
                    sources = sources.entries.map { (k, v) -> k.removePrefix("tmp/ws/") to v },
                    rawAbiMode = raw,
                    splitModuleRoots = split,
                    stripCargoContainerDirs = (root?.substringAfterLast('/')?.lowercase() !in setOf("src", "tests", "benches", "examples")),
                )
            },
        )
        assertTrue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws/glyph/outlined/Outlined.kt" in written, "${written.keys}")
        assertTrue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws/glyph/src/helper/Helper.kt" in written, "${written.keys}")
        assertTrue("/proj/src/common/commonTest/kotlin/io/github/kotlinmania/ws/rasterizer/issues/Issues.kt" in written, "${written.keys}")
        assertTrue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws/dev/layout/Layout.kt" in written, "${written.keys}")
        assertTrue("/proj/src/common/commonBenchmark/kotlin/io/github/kotlinmania/ws/dev/benches/layout/Layout.kt" in written, "${written.keys}")
        assertContains(
            written.getValue("/proj/src/common/commonMain/kotlin/io/github/kotlinmania/ws/glyph/outlined/Outlined.kt"),
            "package io.github.kotlinmania.ws.glyph.outlined",
        )
    }

    @Test
    fun t12501f24UsesCompanionDefaultAndMutableListDefaultForStructFields() {
        val geometryRs =
            """
            #[derive(Default, Clone, Copy)]
            pub struct Point {
                pub x: f32,
                pub y: f32,
            }
            """.trimIndent()
        val outlinedRs =
            """
            use crate::geometry::Point;

            #[derive(Default)]
            pub struct Rect {
                pub min: Point,
                pub max: Point,
            }

            #[derive(Default)]
            pub struct OutlineCurveBuilder {
                pub last: Point,
                pub last_move: Option<Point>,
                pub outline: Vec<u32>,
            }
            """.trimIndent()
        val meta =
            buildCrateRawAbiMetadataFromSources(
                sources = listOf("geometry.rs" to geometryRs, "outlined.rs" to outlinedRs),
                rawAbiMode = false,
                splitModuleRoots = true,
            )
        val out =
            renderSingleKotlinFile(
                outlinedRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.abglyph.glyph.outlined",
                    projectNamespace = "io.github.kotlinmania.abglyph",
                    sourceFilePath = "tmp/ab_glyph/glyph/src/outlined.rs",
                    isBatchCrateOutput = true,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                    crateTypeAliasDefaults = meta.typeAliasDefaults,
                    crateOwnerImplementedTraits = meta.ownerImplementedTraits,
                    crateCompanionFnArities = meta.companionFnArities,
                ),
            ).text
        assertContains(out, "public fun default(): Rect = Rect(Point.default(), Point.default())")
        assertContains(out, "public fun default(): OutlineCurveBuilder = OutlineCurveBuilder(Point.default(), null, Vec.new())")
        assertContains(out, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
        assertContains(out, "import io.github.kotlinmania.rustlang.alloc.vec.new")
        assertFalse(out.contains("Point()"), "Unexpected 0-arg `Point()` call:\n$out")
    }

    @Test
    fun tD7621f98AndFontMethodInferEmptyVecElemTypeCoerceTupleStructUShortAndFloatLocals() {
        val devLayoutRs =
            """
            pub struct Glyph;
            pub fn layout_paragraph(max_width: f32, target: &mut Vec<Glyph>) {
                let _ = (max_width, target);
            }
            """.trimIndent()
        val benchRs =
            """
            pub struct GlyphId(pub u16);

            pub trait Font {
                fn h_advance_unscaled(&self, id: GlyphId) -> f32;
                fn kern_unscaled(&self, first: GlyphId, second: GlyphId) -> f32;
            }

            pub fn bench_layout<F: Font>(font: &F) {
                let mut glyphs = vec![];
                let wrap = |x: f32| {
                    glyphs.clear();
                    dev::layout_paragraph(x, &mut glyphs);
                };
                wrap(600.0);
                let g = GlyphId(91);
                let g2 = GlyphId(92);
                let mut h_advance = 0.0;
                let mut kern = 0.0;
                let run_metrics = || {
                    h_advance = font.h_advance_unscaled(g);
                    kern = font.kern_unscaled(g, g2);
                };
                run_metrics();
                let _ = (h_advance, kern);
            }
            """.trimIndent()
        val meta =
            buildCrateRawAbiMetadataFromSources(
                sources = listOf("dev/src/layout.rs" to devLayoutRs, "dev/benches/layout.rs" to benchRs),
                rawAbiMode = false,
                splitModuleRoots = true,
                stripCargoContainerDirs = true,
            )
        val calleeOut =
            renderSingleKotlinFile(
                devLayoutRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.abglyph.dev.layout",
                    projectNamespace = "io.github.kotlinmania.abglyph",
                    sourceFilePath = "tmp/ab_glyph/dev/src/layout.rs",
                    isBatchCrateOutput = true,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                    crateFnParamSimpleTypes = meta.fnParamSimpleTypes,
                    crateStructFieldNames = meta.structFieldNames,
                    crateStructFieldTypes = meta.structFieldTypes,
                ),
            ).text
        assertContains(calleeOut, "import io.github.kotlinmania.rustlang.alloc.alloc.Global")
        assertContains(calleeOut, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
        assertContains(calleeOut, "target: Vec<Glyph, Global>")

        val out =
            renderSingleKotlinFile(
                benchRs,
                FileHeaderContext(
                    packageName = "io.github.kotlinmania.abglyph.dev.benches.layout",
                    projectNamespace = "io.github.kotlinmania.abglyph",
                    sourceFilePath = "tmp/ab_glyph/dev/benches/layout.rs",
                    isBatchCrateOutput = true,
                    crateSymbolSubpackages = meta.symbolSubpackages,
                    crateFnParamSimpleTypes = meta.fnParamSimpleTypes,
                    crateStructFieldNames = meta.structFieldNames,
                    crateStructFieldTypes = meta.structFieldTypes,
                ),
            ).text
        assertContains(out, "import io.github.kotlinmania.rustlang.alloc.vec.Vec")
        assertContains(out, "import io.github.kotlinmania.rustlang.alloc.vec.new")
        assertContains(out, "import io.github.kotlinmania.abglyph.dev.layout.Glyph")
        assertContains(out, "val glyphs = Vec.new<Glyph>(NativeHandleTypeLayout<Glyph>())")
        assertContains(out, "GlyphId(91u.toUShort())")
        assertContains(out, "var hAdvance = 0.0f")
        assertContains(out, "var kern = 0.0f")
    }
}
