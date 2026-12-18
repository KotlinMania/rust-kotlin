package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class Batch2asObjc2AndStdlibTest {
    private fun runSplitObjc2Like(
        sources: Map<String, String>,
    ): Map<String, String> =
        runSplitCrateCommand(
            args = arrayOf("-r", "--force", "-p", "io.github.kotlinmania.sample", "-o", "/crate/out", "/crate/src"),
            sources = sources,
            dirRoot = "/crate/src",
            metadataStripPrefix = "/crate/src/",
            rustKotlinProperties =
                RustKotlinProperties(
                    projectNamespace = "io.github.kotlinmania.sample",
                    crateNamespaces =
                        mapOf(
                            "core" to "io.github.kotlinmania.rustlang.core",
                            "alloc" to "io.github.kotlinmania.rustlang.alloc",
                            "std" to "io.github.kotlinmania.rustlang.std",
                        ),
                ),
        )

    @Test
    fun extendBoundAndStdEnvFsPathAndExpectLowerCleanly() {
        val forwardingRs =
            """
            use core::iter::Extend;
            pub struct Retained<T>(*mut T);
            impl<T> Retained<T> {
                pub fn deref(&self) -> &T { loop {} }
            }
            impl<A, T: Extend<A>> Extend<A> for Retained<T> {
                fn extend<I: IntoIterator<Item = A>>(&mut self, iter: I) {
                    self.deref().extend(iter);
                }
            }
            """.trimIndent()
        val forwardingNoUseRs =
            """
            pub struct RetainedNoUse<T>(*mut T);
            impl<T> RetainedNoUse<T> {
                pub fn deref(&self) -> &T { loop {} }
            }
            impl<A, T: Extend<A>> Extend<A> for RetainedNoUse<T> {
                fn extend<I: IntoIterator<Item = A>>(&mut self, iter: I) {
                    self.deref().extend(iter);
                }
            }
            """.trimIndent()
        val appleRs =
            """
            use std::env;
            use std::fs;
            use std::path::{Path, PathBuf};

            pub fn read_plist() -> usize {
                let root = PathBuf::from(env::var_os("IPHONE_SIMULATOR_ROOT").expect("missing root"));
                let path = root.join("SystemVersion.plist");
                let bytes = fs::read(&path).unwrap_or_else(|_| Vec::new());
                bytes.len()
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                projectNamespace = "io.github.kotlinmania.sample",
                packageName = "io.github.kotlinmania.sample",
                crateNamespaces =
                    mapOf(
                        "core" to "io.github.kotlinmania.rustlang.core",
                        "alloc" to "io.github.kotlinmania.rustlang.alloc",
                        "std" to "io.github.kotlinmania.rustlang.std",
                    ),
                externalCrateSymbolPackages =
                    mapOf(
                        "core" to
                            mapOf(
                                "Extend" to listOf("io.github.kotlinmania.rustlang.core.iter.traits.collect"),
                            ),
                        "std" to
                            mapOf(
                                "varOs" to listOf("io.github.kotlinmania.rustlang.std.env"),
                                "read" to listOf("io.github.kotlinmania.rustlang.std.fs"),
                                "Path" to listOf("io.github.kotlinmania.rustlang.std.path"),
                                "PathBuf" to listOf("io.github.kotlinmania.rustlang.std.path"),
                                "OsString" to listOf("io.github.kotlinmania.rustlang.std.ffi"),
                            ),
                    ),
                externalCrateNullableReturnFns = setOf("io.github.kotlinmania.rustlang.std.env.varOs"),
                externalCrateFnReturnTypes = mapOf("io.github.kotlinmania.rustlang.std.env.varOs" to "OsString?"),
            )
        val fwdKt = translateRustSourceToKotlin(recognizeRust(forwardingRs), header)
        val fwdNoUseKt = translateRustSourceToKotlin(recognizeRust(forwardingNoUseRs), header)
        val appleKt = translateRustSourceToKotlin(recognizeRust(appleRs), header)
        assertContains(fwdKt, "import io.github.kotlinmania.rustlang.core.iter.traits.collect.Extend")
        assertContains(fwdKt, "T : Extend<A>")
        assertContains(fwdNoUseKt, "import io.github.kotlinmania.rustlang.core.iter.traits.collect.Extend")
        assertContains(fwdNoUseKt, "T : Extend<A>")
        assertContains(appleKt, "import io.github.kotlinmania.rustlang.std.env.varOs")
        assertContains(appleKt, "import io.github.kotlinmania.rustlang.std.fs.read")
        assertContains(appleKt, "import io.github.kotlinmania.rustlang.std.path.PathBuf")
        assertContains(appleKt, "?: error(\"missing root\")")
    }

    @Test
    fun crateNonNominalTraitsAndBareFnMethodWitnessLowerCleanly() {
        val encodeRs =
            """
            pub struct Encoding;
            pub trait RefEncode {}
            pub trait EncodeReturn {
                const ENCODING_RETURN: Encoding;
            }
            impl EncodeReturn for () {
                const ENCODING_RETURN: Encoding = Encoding;
            }
            impl<T> EncodeReturn for T {}

            pub trait EncodeArguments {
                const ENCODINGS: &'static [Encoding];
                unsafe fn __invoke<R: EncodeReturn>(msg_send_fn: usize, args: Self) -> R;
            }
            impl EncodeArguments for () {
                const ENCODINGS: &'static [Encoding] = &[];
                unsafe fn __invoke<R: EncodeReturn>(_msg_send_fn: usize, _args: Self) -> R {
                    loop {}
                }
            }
            """.trimIndent()
        val msgRs =
            """
            use crate::encode::{EncodeArguments, EncodeReturn};
            pub trait Message {}
            pub trait MessageReceiver {
                type __Inner: RefEncode;
                unsafe fn send_super_message<A: EncodeArguments, R: EncodeReturn>(self, sel: usize, args: A) -> R {
                    let _ = (self, sel);
                    unsafe { A::__invoke(0, args) }
                }
            }
            pub struct AnyObject;
            impl Message for AnyObject {}
            impl MessageReceiver for &mut AnyObject {
                type __Inner = AnyObject;
            }
            """.trimIndent()
        val miRs =
            """
            use crate::encode::{EncodeArguments, EncodeReturn, RefEncode};
            use crate::msg::MessageReceiver;
            pub trait MethodImplementation {
                type Callee: RefEncode;
                type Arguments: EncodeArguments;
                type Return: EncodeReturn;
                fn __imp(self) -> usize;
            }
            impl<T, R> MethodImplementation for unsafe extern "C" fn(T, usize) -> R
            where
                T: MessageReceiver,
                R: EncodeReturn,
            {
                type Callee = T::__Inner;
                type Arguments = ();
                type Return = R;
                fn __imp(self) -> usize {
                    let _ = self;
                    0
                }
            }
            """.trimIndent()
        val defineRs =
            """
            use crate::encode::{EncodeReturn, Encoding, EncodeArguments};
            use crate::msg::Message;
            use crate::mi::MethodImplementation;
            pub struct ClassBuilder;
            impl ClassBuilder {
                pub unsafe fn add_method<T: Message, F: MethodImplementation<Callee = T>>(&mut self, sel: usize, func: F) {
                    let _ = (self, sel, F::Arguments::ENCODINGS, F::Return::ENCODING_RETURN, func.__imp());
                }
            }
            """.trimIndent()
        val ivarsRs =
            """
            use crate::define::ClassBuilder;
            use crate::msg::{AnyObject, MessageReceiver};
            unsafe extern "C" fn dealloc(this_ref: &mut AnyObject, _cmd: usize) {
                unsafe {
                    MessageReceiver::send_super_message(this_ref, 0, ())
                }
            }
            pub fn setup(builder: &mut ClassBuilder) {
                let func: unsafe extern "C" fn(_, _) = dealloc;
                unsafe { builder.add_method(0, func) };
            }
            """.trimIndent()

        val out =
            runSplitObjc2Like(
                mapOf(
                    "/crate/src/encode.rs" to encodeRs,
                    "/crate/src/msg.rs" to msgRs,
                    "/crate/src/mi.rs" to miRs,
                    "/crate/src/define.rs" to defineRs,
                    "/crate/src/ivars.rs" to ivarsRs,
                ),
            )
        val miKt = out.entries.first { it.key.endsWith("Mi.kt") }.value
        val defineKt = out.entries.first { it.key.endsWith("Define.kt") }.value
        val ivarsKt = out.entries.first { it.key.endsWith("Ivars.kt") }.value

        assertFalse("<Inner," in miKt, "Phantom lifted assoc Inner must be pruned from imp():\n$miKt")
        assertFalse("MessageReceiver<Inner>" in miKt, "Dead MessageReceiver<Inner> bound must be pruned:\n$miKt")
        assertFalse("EncodeReturn" in miKt && "where R : EncodeReturn" in miKt, "Non-nominal EncodeReturn must be suppressed:\n$miKt")

        assertFalse("<Arguments" in defineKt || "<Return" in defineKt || ", T," in defineKt, "Dead pruned type params must be removed from addMethod:\n$defineKt")
        assertContains(defineKt, "encodingsArgumentsVal: List<Encoding> = emptyList()")
        assertContains(defineKt, "encodingReturnReturnVal: Encoding")
        assertContains(defineKt, "impFFn: (F) -> Usize")

        assertContains(ivarsKt, "Unit.ENCODINGS")
        assertContains(ivarsKt, "Unit.ENCODING_RETURN")
        assertContains(ivarsKt, "import io.github.kotlinmania.sample.mi.imp")
        assertContains(ivarsKt, ".imp()")
        assertContains(ivarsKt, "<Unit>(")
    }

    @Test
    fun nominalTraitLiftedAssocsKeptAndWitnessImportsPreferTraitSubpackage() {
        val nominalRs =
            """
            pub trait DefinedClass {
                type Ivars;
                type Super;
            }
            pub fn drop_flag_offset<T: DefinedClass>() -> usize {
                0
            }
            pub fn register<T: DefinedClass>() -> usize {
                drop_flag_offset::<T>()
            }
            """.trimIndent()
        val ffiRs = "pub struct Imp;"
        val miRs =
            """
            pub struct Imp;
            pub trait MethodImplementation {
                type Callee;
                fn __imp(self) -> Imp;
            }
            impl<T> MethodImplementation for unsafe extern "C" fn(T) {
                type Callee = T;
                fn __imp(self) -> Imp {
                    let _ = self;
                    Imp
                }
            }
            """.trimIndent()
        val builderRs =
            """
            use crate::runtime::mi::MethodImplementation;
            pub fn add_method<T, F: MethodImplementation<Callee = T>>(func: F) {
                let _ = func.__imp();
            }
            """.trimIndent()
        val out =
            runSplitObjc2Like(
                mapOf(
                    "/crate/src/nominal.rs" to nominalRs,
                    "/crate/src/ffi.rs" to ffiRs,
                    "/crate/src/runtime/mi.rs" to miRs,
                    "/crate/src/builder.rs" to builderRs,
                ),
            )
        val nominalKt = out.entries.first { it.key.endsWith("Nominal.kt") }.value
        val builderKt = out.entries.first { it.key.endsWith("Builder.kt") }.value

        assertContains(nominalKt, "fun <Ivars, Super, T : DefinedClass<Ivars, Super>> dropFlagOffset")
        assertContains(nominalKt, "dropFlagOffset<Ivars, Super, T>()")
        assertContains(builderKt, "import io.github.kotlinmania.sample.runtime.mi.Imp")
        assertContains(builderKt, "impFFn: (F) -> Imp")
    }

    @Test
    fun mixedNonNominalAndNominalBoundsKeepNominalAssocsAndBlanketHelpersKeepTypeParams() {
        val defsRs =
            """
            pub trait EncodeReturn {
                const ENCODING_RETURN: usize;
            }
            impl EncodeReturn for () {
                const ENCODING_RETURN: usize = 0;
            }
            pub trait MsgSendFn: EncodeReturn {
                const MSG_SEND: usize;
            }
            impl<T: EncodeReturn> MsgSendFn for T {
                const MSG_SEND: usize = 0;
            }
            pub fn send<R: EncodeReturn>(v: R) -> (R, usize) {
                (v, R::MSG_SEND)
            }
            pub trait TupleExtender {}
            impl TupleExtender for () {}
            pub trait ClassType {
                type Super;
            }
            pub fn encountered_error<E: ClassType>() -> usize {
                0
            }
            pub fn call_error<A: TupleExtender, E: ClassType>() -> usize {
                encountered_error::<E>()
            }
            pub trait MsgSendError<R> {
                fn send_err<A: TupleExtender, E: ClassType>() -> usize;
            }
            impl<R, MethodFamily: MsgSendFn> MsgSendError<R> for MethodFamily {
                fn send_err<A: TupleExtender, E: ClassType>() -> usize {
                    encountered_error::<E>()
                }
            }
            """.trimIndent()
        val out =
            runSplitObjc2Like(
                mapOf("/crate/src/defs.rs" to defsRs),
            )
        val defsKt = out.entries.first { it.key.endsWith("Defs.kt") }.value

        assertContains(defsKt, "fun <T> blanketMsgSendFnMsgSend(): Usize")
        assertContains(defsKt, "blanketMsgSendFnMsgSend<R>()")
        assertContains(defsKt, "fun <Super, E : ClassType<Super>> callError(): Usize = encounteredError<Super, E>()")
        assertContains(defsKt, "msgSendErrorSendErrMethodFamily(): Usize = encounteredError<Super, E>()")
    }

    @Test
    fun warningCleanupsTransitiveBoundsSmartCastToStringUnusedAndOptionEnv() {
        val modRs =
            """
            use core::mem::ManuallyDrop;
            use core::fmt;

            pub unsafe trait RefEncode {
                const ENCODING_REF: usize;
            }
            pub struct Obj;
            unsafe impl RefEncode for Obj {
                const ENCODING_REF: usize = 0;
            }
            pub trait MessageReceiver {
                type __Inner: ?Sized + RefEncode;
                fn as_raw_receiver(self) -> usize;
            }
            pub trait ConvertArgs {
                type __Inner;
            }
            pub trait RetainSemantics<R> {
                type ReceiverInner: MessageReceiver;
                fn prepare_message_send(receiver: R) -> Self::ReceiverInner;
            }
            pub fn send_msg<R, A: ConvertArgs, MF: RetainSemantics<R>>(receiver: R, _args: A) -> usize {
                MF::prepare_message_send(receiver).as_raw_receiver()
            }

            pub enum Helper<E> {
                BitField(u8, Option<(u64, E)>),
                Other(E),
            }
            pub fn render_bitfield<E>(h: &Helper<E>) -> u8 {
                match h {
                    Helper::BitField(size, Some((off, _))) if *off > 0 => *size,
                    _ => 0,
                }
            }
            pub fn max_size(off_typ: Option<(u64, usize)>) -> usize {
                8usize.max(off_typ.and_then(|(_, sz)| Some(sz)).unwrap_or_default())
            }
            pub fn fmt_and_strings(f: &mut fmt::Formatter<'_>, name: &str, opt: Option<&str>, x: u32) -> Result<String, fmt::Error> {
                let s = name.to_string();
                let msg = format!("a {} b {} c {}", x, "CFRelease", opt.unwrap_or(""));
                fmt::Display::fmt(s, f)?;
                let _unused = ManuallyDrop::new(x);
                let _ = ManuallyDrop::new(s);
                Ok(msg)
            }
            pub fn limits() -> isize {
                isize::MAX as isize
            }
            pub fn check_env() -> (bool, Option<&'static str>) {
                let overridden = option_env!("UNSET_CLASS_OVERRIDE") == Some("1");
                let var = option_env!("MACOSX_DEPLOYMENT_TARGET");
                (overridden, var)
            }
            """.trimIndent()
        val out = runSplitObjc2Like(mapOf("/crate/src/warnings.rs" to modRs))
        val warningsKt = out.entries.first { it.key.endsWith("Warnings.kt") }.value

        // 1. Transitive associated type bound from MessageReceiver -> RefEncode
        assertContains(warningsKt, "Inner : RefEncode")
        // 2. Smart cast in guarded when arm: no redundant `as Helper.BitField<E>` inside body
        assertContains(warningsKt, "val (size, _) = h")
        assertFalse(warningsKt.contains("val (size, _) = h as Helper.BitField<E>"), warningsKt)
        // 3. No redundant conversions
        assertContains(warningsKt, "val msg = RustAllocString.from(\"a \" + x + \" b \" + \"CFRelease\" + \" c \" + ((opt ?: \"\")))")
        assertFalse(warningsKt.contains("(\"CFRelease\").toString()"), warningsKt)
        assertFalse(warningsKt.contains("(opt ?: \"\").toString()"), warningsKt)
        assertFalse(warningsKt.contains("val s = name.toString()"), warningsKt)
        assertContains(warningsKt, "f.append(s.asStr())")
        assertFalse(warningsKt.contains("Long.MAX_VALUE.toLong()"), warningsKt)
        assertFalse(warningsKt.contains("?: 0).toInt()"), warningsKt)
        // 4. Side-effect-free ManuallyDrop::new discarded locals omitted
        assertFalse(warningsKt.contains("\n    x\n"), warningsKt)
        assertFalse(warningsKt.contains("\n    s\n"), warningsKt)
        // 5. option_env! equality folds to false and local gets explicit String? type
        assertContains(warningsKt, "val overridden = false")
        assertContains(warningsKt, "val variable: String? = null")
    }

    @Test
    fun erasedFunctionOverloadsRenameKotlinDeclarationUniformlyWithoutJvmName() {
        val modRs =
            """
            pub struct Allocated<T>(T);
            pub struct Retained<T>(T);
            pub struct Sel;
            pub struct Imp;
            pub struct RetainedReturnValue;

            pub trait MethodImplementation {
                fn imp(self) -> Imp;
            }
            impl<T, R> MethodImplementation for fn(T, Sel) -> R {
                fn imp(self) -> Imp { Imp }
            }
            impl<T> MethodImplementation for fn(Allocated<T>, Sel) -> RetainedReturnValue {
                fn imp(self) -> Imp { Imp }
            }

            pub trait RetainSemantics<Receiver, Return> {
                fn send_inner(receiver: Receiver, sel: Sel) -> Return;
            }
            pub trait MsgSendError<Receiver, Return> {
                fn send_message_error(receiver: Receiver, sel: Sel) -> Result<Return, ()>;
            }
            impl<Receiver, Return, MF: RetainSemantics<Receiver, Option<Retained<Return>>>> MsgSendError<Receiver, Retained<Return>> for MF {
                fn send_message_error(receiver: Receiver, sel: Sel) -> Result<Retained<Return>, ()> {
                    match MF::send_inner(receiver, sel) {
                        Some(v) => Ok(v),
                        None => Err(()),
                    }
                }
            }
            impl<Receiver, MF: RetainSemantics<Receiver, bool>> MsgSendError<Receiver, ()> for MF {
                fn send_message_error(receiver: Receiver, sel: Sel) -> Result<(), ()> {
                    if MF::send_inner(receiver, sel) { Ok(()) } else { Err(()) }
                }
            }
            """.trimIndent()
        val out = runSplitObjc2Like(mapOf("/crate/src/overload.rs" to modRs))
        val overloadKt = out.entries.first { it.key.endsWith("Overload.kt") }.value

        assertFalse(overloadKt.contains("JvmName"), overloadKt)
        assertContains(overloadKt, "public fun <T, R> ((T, Sel) -> R).imp(): Imp")
        assertContains(overloadKt, "public fun <T> ((Allocated<T>, Sel) -> RetainedReturnValue).impRetainedReturnValue(): Imp")
        assertContains(overloadKt, "public fun <Receiver, Return, MF : RetainSemantics<Receiver, Retained<Return>?>> msgSendErrorSendMessageErrorMF(")
        assertContains(overloadKt, "public fun <Receiver, MF : RetainSemantics<Receiver, Boolean>> msgSendErrorSendMessageErrorMFReceiver(")
    }

    @Test
    fun crossFileErasedPointerWitnessAndTypeArgForwardingForSetFinalized() {
        val definedIvarsRs =
            """
            use core::ptr::NonNull;

            pub trait DefinedClass {
                type Ivars;
                const DROP_FLAG_OFFSET: isize;
            }
            pub fn ptr_to_drop_flag<T: DefinedClass>(ptr: NonNull<T>) -> isize {
                let _ = ptr;
                T::DROP_FLAG_OFFSET
            }
            pub unsafe fn set_finalized<T: DefinedClass>(ptr: NonNull<T>) {
                let _ = ptr_to_drop_flag(ptr);
            }
            """.trimIndent()
        val retainSemanticsRs =
            """
            use core::ptr::NonNull;
            use crate::defined_ivars::{set_finalized, DefinedClass};

            pub struct Retained<T>(*mut T);
            impl<T> Retained<T> {
                pub fn as_nonnull_ptr(&self) -> NonNull<T> {
                    loop {}
                }
            }
            pub fn finalize_init<T: DefinedClass>(ret: Retained<T>) {
                unsafe { set_finalized(ret.as_nonnull_ptr()) };
            }
            """.trimIndent()
        val out =
            runSplitObjc2Like(
                mapOf(
                    "/crate/src/defined_ivars.rs" to definedIvarsRs,
                    "/crate/src/retain_semantics.rs" to retainSemanticsRs,
                ),
            )
        val rsKt = out.entries.first { it.key.endsWith("RetainSemantics.kt") }.value

        assertContains(rsKt, "dropFlagOffsetTVal: Isize = Isize.ZERO")
        assertContains(rsKt, "setFinalized<Ivars, T>(ret.asNonnullPtr(), dropFlagOffsetTVal)")
    }

    @Test
    fun crossFileFromRawOptionUnwrapPreservesRetainedTypeArgForSetFinalized() {
        val rcRetainedRs =
            """
            use core::ptr::NonNull;

            pub struct Retained<T: ?Sized>(*mut T);
            impl<T: ?Sized> Retained<T> {
                pub unsafe fn from_raw(ptr: *mut T) -> Option<Self> {
                    let _ = ptr;
                    None
                }
                pub fn as_nonnull_ptr(&self) -> NonNull<T> {
                    loop {}
                }
            }
            """.trimIndent()
        val definedIvarsRs =
            """
            use core::ptr::NonNull;

            pub trait DefinedClass {
                type Ivars;
                const DROP_FLAG_OFFSET: isize;
            }
            pub fn ptr_to_drop_flag<T: DefinedClass>(ptr: NonNull<T>) -> isize {
                let _ = ptr;
                T::DROP_FLAG_OFFSET
            }
            pub unsafe fn set_finalized<T: DefinedClass>(ptr: NonNull<T>) {
                let _ = ptr_to_drop_flag(ptr);
            }
            """.trimIndent()
        val retainSemanticsRs =
            """
            use crate::defined_ivars::{set_finalized, DefinedClass};
            use crate::rc_retained::Retained;

            pub fn convert_message_return<MyObj: DefinedClass>(ret: *mut MyObj) -> Option<Retained<MyObj>> {
                let ret = unsafe { Retained::from_raw(ret) };
                if let Some(ret) = ret {
                    unsafe { set_finalized(ret.as_nonnull_ptr()) };
                    Some(ret)
                } else {
                    None
                }
            }
            """.trimIndent()
        val out =
            runSplitObjc2Like(
                mapOf(
                    "/crate/src/rc_retained.rs" to rcRetainedRs,
                    "/crate/src/defined_ivars.rs" to definedIvarsRs,
                    "/crate/src/retain_semantics.rs" to retainSemanticsRs,
                ),
            )
        val rsKt = out.entries.first { it.key.endsWith("RetainSemantics.kt") }.value

        assertContains(rsKt, "dropFlagOffsetMyObjVal: Isize = Isize.ZERO")
        assertContains(rsKt, "setFinalized<Ivars, MyObj>(ret2.asNonnullPtr(), dropFlagOffsetMyObjVal)")
    }
}
