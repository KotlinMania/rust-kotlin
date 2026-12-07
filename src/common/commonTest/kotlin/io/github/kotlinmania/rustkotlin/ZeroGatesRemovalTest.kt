package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class ZeroGatesRemovalTest {
    private val batchHeader =
        FileHeaderContext(
            packageName = "io.github.kotlinmania.sample",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.sample",
            isBatchCrateOutput = true,
            portLintDirective = "none",
        )

    @Test
    fun batchModeNeverDropsExternalOrStdlibImportsOrStripsExternalCrateQualifiers() {
        val source =
            """
            use owned_ttf_parser::{self as ttfp, AsFaceRef, OutlineBuilder};
            use std::env;
            use std::fs;
            use std::time::Duration;

            pub fn join(a: fn(), b: fn()) {
                rayon_core::join(a, b);
            }

            pub fn floor_wrap(x: f32) -> f32 {
                libm::floorf(x)
            }

            pub fn hash_bytes(data: &[u8]) -> usize {
                let mut h = blake3::Hasher::default();
                let _ = (h, data);
                0
            }

            pub fn read_env_and_file() -> std::io::Result<Duration> {
                let _args = env::args();
                let _cwd = std::env::current_dir();
                let _bytes = fs::read("a.txt");
                Ok(Duration::from_secs(1))
            }

            pub fn use_ttfp(face: &ttfp::Face<'_>) -> bool {
                let _ = face;
                true
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(source, batchHeader).text
        assertContains(kt, "import io.github.kotlinmania.ownedttfparser.Face")
        assertContains(kt, "io.github.kotlinmania.rayoncore.join(a, b)")
        assertContains(kt, "import io.github.kotlinmania.libm.floorf")
        assertContains(kt, "import io.github.kotlinmania.blake3.Hasher")
        assertFalse(kt.contains("core.hash.Hasher"), "blake3::Hasher must not be hijacked to core.hash.Hasher:\n$kt")
        assertContains(kt, "import io.github.kotlinmania.rustlang.std.env.args")
        assertContains(kt, "import io.github.kotlinmania.rustlang.std.env.currentDir")
        assertContains(kt, "import io.github.kotlinmania.rustlang.std.fs.read")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.time.Duration")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.io.error.Error")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.result.Result")
        assertContains(kt, "Result<Duration, Error>")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "ZeroGatesBatch.kt")
    }

    @Test
    fun randConstructorsAndQuickcheckTestsAreNeverSilentlyOmitted() {
        val source =
            """
            use rand::Rng;

            pub struct RandomInput {
                seed: u64,
            }

            impl RandomInput {
                pub fn new(rng: &mut impl Rng) -> Self {
                    Self { seed: rng.next_u64() }
                }
            }

            #[test]
            fn test_random_input() {
                let mut rng = rand::thread_rng();
                let input = RandomInput::new(&mut rng);
                let _ = input;
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(source, batchHeader.copy(testClassName = "RandomInputTests")).text
        assertContains(kt, "import io.github.kotlinmania.rand.Rng")
        assertContains(kt, "import io.github.kotlinmania.rand.threadRng")
        assertContains(kt, "public open class RandomInput")
        assertContains(kt, "public fun new(")
        assertContains(kt, "public fun testRandomInput()")
        assertFalse(kt.contains("Omitted quickcheck/rand"), "Must never omit rand/quickcheck items:\n$kt")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "RandomInputTests.kt")
    }

    @Test
    fun btreeLibcObjc2AnyhowResultCoreFmtAndCoreHelpersUseRealPortedCrates() {
        val source =
            """
            use std::collections::{BTreeMap, BTreeSet};
            use std::sync::atomic::{AtomicUsize, Ordering};
            use core::fmt;
            use core::marker::PhantomData;
            use libc::size_t;

            pub struct Tagged<T> {
                pub marker: PhantomData<T>,
                pub count: AtomicUsize,
                pub sz: size_t,
            }

            impl<T> Tagged<T> {
                pub fn make() -> Self {
                    Self {
                        marker: PhantomData,
                        count: AtomicUsize::new(0),
                        sz: 0,
                    }
                }
            }

            pub fn format_unit(f: &mut fmt::Formatter<'_>) -> fmt::Result {
                let _ = f;
                Ok(())
            }

            pub fn anyhow_ok() -> anyhow::Result<i32> {
                Ok(1)
            }

            pub fn btree_and_core_helpers(t: &Tagged<i32>, x: i32, y: i32) -> (BTreeMap<i32, i32>, BTreeSet<i32>, i32, f32, usize) {
                let m = BTreeMap::new();
                let s = BTreeSet::new();
                let sl = core::slice::from_ref(&x);
                core::mem::drop(sl);
                let best = core::cmp::max(core::cmp::min(x, y), 0);
                let cnt = t.count.load(Ordering::SeqCst);
                (m, s, best, core::f32::consts::PI, cnt)
            }
            """.trimIndent()

        val kt = renderSingleKotlinFile(source, batchHeader).text
        assertContains(kt, "import io.github.kotlinmania.btree.BTreeMap")
        assertContains(kt, "import io.github.kotlinmania.btree.BTreeSet")
        assertContains(kt, "import io.github.kotlinmania.libc.SizeT")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.marker.PhantomData")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.sync.atomic.AtomicUsize")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.sync.atomic.Ordering")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.fmt.Error")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.mem.drop")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.cmp.min")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.cmp.max")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.slice.raw.fromRef")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.num.f32.PI")
        assertContains(kt, "import io.github.kotlinmania.rustlang.core.result.Result")
        assertContains(kt, "public fun formatUnit(f: StringBuilder): Result<Unit, Error>")
        assertContains(kt, "public fun anyhowOk(): io.github.kotlinmania.anyhow.Result<Int>")
        assertContains(kt, "BTreeMap.new()")
        assertContains(kt, "BTreeSet.new()")
        assertContains(kt, "fromRef(x)")
        assertContains(kt, "marker = PhantomData()")
        assertFalse(kt.contains("MutableMap<"), "BTreeMap must not erase to MutableMap:\n$kt")
        assertFalse(kt.contains("MutableSet<"), "BTreeSet must not erase to MutableSet:\n$kt")
        assertFalse(kt.contains("minOf("), "core::cmp::min must not rewrite to minOf:\n$kt")
        assertFalse(kt.contains("maxOf("), "core::cmp::max must not rewrite to maxOf:\n$kt")
        ZeroUnderscoreIdentifierValidator.requireZeroViolations(kt, "ZeroGatesCrates.kt")
    }
}
