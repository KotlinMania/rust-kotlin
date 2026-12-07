package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectedTypeAliasTest {
    @Test
    fun preservesProjectedBoundsWhenInspectingAnotherGenericMethod() {
        val rust =
            """
            pub trait Source {
                type Item;
                fn next(&mut self) -> Self::Item;
            }

            pub trait IntoValue {
                fn into_value(self) -> usize;
            }

            mod fields {
                pub trait Pair {
                    type First;
                    type Second;
                    fn split(self) -> (Self::First, Self::Second);
                }
                impl<A, B> Pair for (A, B) {
                    type First = A;
                    type Second = B;
                    fn split(self) -> (A, B) { self }
                }
                pub type First<T> = <T as Pair>::First;
                pub type Second<T> = <T as Pair>::Second;
            }
            use self::fields::{First, Second};

            pub struct Reader<I> { iter: I }

            impl<I> Reader<I>
            where I: Source, I::Item: fields::Pair, First<I::Item>: IntoValue, Second<I::Item>: IntoValue
            {
                fn next_pair(&mut self) -> (First<I::Item>, Second<I::Item>) {
                    fields::Pair::split(self.iter.next())
                }
                pub fn read(&mut self) -> usize {
                    let (first, second) = self.next_pair();
                    first.into_value() + second.into_value()
                }
            }
            """.trimIndent()
        val kotlin = renderSingleKotlinFile(rust, FileHeaderContext(packageName = "io.github.kotlinmania.projectionprobe")).text
        assertContains(kotlin, "First : IntoValue")
        assertContains(kotlin, "Second : IntoValue")
        assertContains(kotlin, "Item : Pair<First, Second>")
        assertContains(kotlin, "Pair<First, Second>")
        assertFalse("First<Item>" in kotlin, kotlin)
    }

    @Test
    fun projectsThroughPrimitiveAliasesAndCallsTheCheckedConstructor() {
        val niche =
            """
            pub struct SignedDescriptor(i32);
            pub struct UnsignedDescriptor(u64);

            pub trait Niche {
                type Type;
            }

            pub type Checked<T> = <T as Niche>::Type;
            impl Niche for i32 { type Type = SignedDescriptor; }
            impl Niche for u64 { type Type = UnsignedDescriptor; }

            impl SignedDescriptor {
                pub fn new(value: i32) -> Option<Self> {
                    if value == -1 { None } else { Some(Self(value)) }
                }
            }

            impl UnsignedDescriptor {
                pub fn new(value: u64) -> Option<Self> {
                    if value == u64::MAX { None } else { Some(Self(value)) }
                }
            }
            """.trimIndent()
        val raw =
            """
            pub type CInt = i32;
            pub type RawFd = CInt;
            pub type RawSocket = u64;
            """.trimIndent()
        val consumer =
            """
            use crate::raw::{RawFd, RawSocket};

            pub type CheckedFd = crate::niche::Checked<RawFd>;
            pub type CheckedSocket = crate::niche::Checked<RawSocket>;
            pub type Ordinary<T> = Option<T>;

            pub fn borrow(fd: RawFd) -> CheckedFd {
                CheckedFd::new(fd).expect("fd != -1")
            }

            pub fn socket(raw: RawSocket) -> CheckedSocket {
                CheckedSocket::new(raw).expect("socket != INVALID_SOCKET")
            }
            """.trimIndent()
        val metadata =
            buildCrateRawAbiMetadataFromSources(
                sources =
                    listOf(
                        "lib.rs" to "pub mod niche;\npub mod raw;\npub mod consumer;",
                        "niche.rs" to niche,
                        "raw.rs" to raw,
                        "consumer.rs" to consumer,
                    ),
                splitModuleRoots = true,
            )
        val namespace = "io.github.kotlinmania.sample"
        val header =
            FileHeaderContext(
                projectGroup = "io.github.kotlinmania",
                projectNamespace = namespace,
                isBatchCrateOutput = true,
            ).withCrateMetadata(metadata)

        val provider = renderSingleKotlinFile(niche, header.copy(packageName = "$namespace.niche")).text
        assertFalse(provider.contains("typealias Checked<T>"), provider)
        assertFalse(provider.contains("class Checked<T>"), provider)

        val kotlin = renderSingleKotlinFile(consumer, header.copy(packageName = "$namespace.consumer")).text
        assertContains(kotlin, "import $namespace.niche.SignedDescriptor")
        assertContains(kotlin, "import $namespace.niche.UnsignedDescriptor")
        assertContains(kotlin, "typealias CheckedFd = SignedDescriptor")
        assertContains(kotlin, "typealias CheckedSocket = UnsignedDescriptor")
        assertContains(kotlin, "typealias Ordinary<T>")
        assertTrue(Regex("""(?:SignedDescriptor|CheckedFd)\.new\(fd\)""").containsMatchIn(kotlin), kotlin)
        assertTrue(Regex("""(?:UnsignedDescriptor|CheckedSocket)\.new\(raw\)""").containsMatchIn(kotlin), kotlin)
        assertContains(kotlin, "fd != -1")
        assertContains(kotlin, "socket != INVALID_SOCKET")
    }
}
