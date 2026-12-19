package io.github.kotlinmania.rustkotlin

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class ObjcExternMacrosTest {
    private fun objcContext(): FileHeaderContext =
        FileHeaderContext(
            packageName = "io.github.kotlinmania.objc2metal.generated",
            projectGroup = "io.github.kotlinmania",
            projectNamespace = "io.github.kotlinmania.objc2metal",
            crateNamespaces =
                mapOf(
                    "core" to "io.github.kotlinmania.rustlang.core",
                    "objc2_foundation" to "io.github.kotlinmania.objc2foundation",
                    "objc2" to "io.github.kotlinmania.objc2",
                ),
        )

    @Test
    fun externClassSuperAndConformanceUnwrapCleanly() {
        val source =
            """
            extern_class!(
                #[unsafe(super(NSObject))]
                #[derive(Debug, PartialEq, Eq, Hash)]
                pub struct MTLCaptureDescriptor;
            );

            extern_conformance!(
                unsafe impl NSCopying for MTLCaptureDescriptor {}
            );

            extern_class!(
                #[unsafe(super(NSDimension, NSUnit, NSObject))]
                pub struct NSUnitLength;
            );
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "public open class MTLCaptureDescriptor : NSObject(), NSCopying")
        assertContains(rendered, "public open class NSUnitLength : NSDimension()")
        assertFalse(rendered.contains("UnresolvedTypeLayout"))
    }

    @Test
    fun externProtocolAndWrapperErasuresRenderInterfaceCleanly() {
        val source =
            """
            extern_protocol!(
                /// Typeless Metal buffer interface.
                pub unsafe trait MTLBuffer: MTLResource {
                    #[unsafe(method(length))]
                    #[unsafe(method_family = none)]
                    fn length(&self) -> NSUInteger;

                    #[unsafe(method(contents))]
                    #[unsafe(method_family = none)]
                    fn contents(&self) -> NonNull<c_void>;

                    #[unsafe(method(newTextureWithDescriptor:offset:bytesPerRow:))]
                    #[unsafe(method_family = new)]
                    fn newTextureWithDescriptor_offset_bytesPerRow(
                        &self,
                        descriptor: &MTLTextureDescriptor,
                        offset: NSUInteger,
                        bytes_per_row: NSUInteger,
                    ) -> Option<Retained<ProtocolObject<dyn MTLTexture>>>;
                }
            );
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "Typeless Metal buffer interface.")
        assertContains(rendered, "public interface MTLBuffer : MTLResource")
        assertContains(rendered, "public fun length(): NSUInteger")
        assertContains(rendered, "public fun newTextureWithDescriptorOffsetBytesPerRow(")
        assertContains(rendered, "import io.github.kotlinmania.objc2.rc.retained.Retained")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.protocolobject.ProtocolObject")
        assertContains(rendered, "): Retained<ProtocolObject<MTLTexture>>?")
    }

    @Test
    fun externMethodsLowerInstanceClassInitAndErrorSelectors() {
        val source =
            """
            extern_class!(
                #[unsafe(super(NSObject))]
                pub struct MTLCaptureManager;
            );

            impl MTLCaptureManager {
                extern_methods!(
                    #[unsafe(method(sharedCaptureManager))]
                    #[unsafe(method_family = none)]
                    pub unsafe fn sharedCaptureManager() -> Retained<MTLCaptureManager>;

                    #[unsafe(method(init))]
                    #[unsafe(method_family = init)]
                    pub unsafe fn init(this: Allocated<Self>) -> Retained<Self>;

                    #[unsafe(method(supportsDestination:))]
                    #[unsafe(method_family = none)]
                    pub fn supportsDestination(&self, destination: MTLCaptureDestination) -> bool;

                    #[unsafe(method(startCaptureWithDescriptor:error:_))]
                    #[unsafe(method_family = none)]
                    pub fn startCaptureWithDescriptor_error(
                        &self,
                        descriptor: &MTLCaptureDescriptor,
                    ) -> Result<(), Retained<NSError>>;

                    #[unsafe(method(outputURL))]
                    #[unsafe(method_family = none)]
                    pub fn outputURL(&self) -> Option<Retained<NSURL>>;

                    #[unsafe(method(stopCapture))]
                    #[unsafe(method_family = none)]
                    pub fn stopCapture(&self);
                );
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "public open class MTLCaptureManager : NSObject()")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcClassMsgSend")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcInitMsgSend")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcMsgSend")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcMsgSendError")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcMsgSendUnit")
        assertContains(rendered, "import io.github.kotlinmania.objc2.rc.retained.Retained")
        assertContains(rendered, "return objcClassMsgSend<Retained<MTLCaptureManager>>(\"MTLCaptureManager\", \"sharedCaptureManager\")")
        assertContains(rendered, "return objcInitMsgSend<Retained<MTLCaptureManager>>(thisRef, \"init\")")
        assertContains(rendered, "public open fun outputURL(): Retained<Nsurl>?")
        assertContains(rendered, "return objcMsgSend<Retained<Nsurl>?>(this, \"outputURL\")")
        assertContains(rendered, "return objcMsgSend<Boolean>(this, \"supportsDestination:\", destination)")
        assertContains(rendered, "return objcMsgSendError<Unit, Retained<NSError>>(this, \"startCaptureWithDescriptor:error:\", descriptor)")
        assertContains(rendered, "objcMsgSendUnit(this, \"stopCapture\")")
    }

    @Test
    fun objcNsStringAndSelMacrosAndAnyObjectLowerCleanly() {
        val source =
            """
            pub fn demo(obj: &AnyObject) -> NSString {
                let _s = sel!(startCaptureWithDescriptor:error:);
                ns_string!("hello")
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "obj: Any")
        assertContains(rendered, "\"startCaptureWithDescriptor:error:\"")
        assertContains(rendered, "NSString(\"hello\")")
    }

    @Test
    fun macTypesBooleanAliasDoesNotCoerceKotlinBoolToUByte() {
        val source =
            """
            pub type Boolean = u8;
            pub struct NSRange { pub location: usize, pub length: usize }
            impl NSRange {
                pub fn is_empty(&self) -> bool { self.length == 0 }
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "public open fun isEmpty(): kotlin.Boolean")
        assertFalse(rendered.contains(".toUByte()"))
    }

    @Test
    fun genericExternFnTraitImplParenthesizesReceiverAndDoesNotEmitUnboundFnCallback() {
        val source =
            """
            pub trait MethodImplementation {
                fn imp(self) -> usize;
            }
            impl<T, R, A> MethodImplementation for extern "C" fn(T, A) -> R {
                fn imp(self) -> usize { 0 }
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "((T, A) -> R).imp()")
        assertFalse(rendered.contains("fun interface FnCallback"))
    }

    @Test
    fun genericStandaloneImplConstSkippedAndReceiverlessTraitGenericFnDoesNotEmitUnboundSam() {
        val source =
            """
            pub struct Sel;
            pub struct AnyObject;
            pub struct Imp;
            pub trait Encode {
                const ENCODING: i32;
            }
            pub trait EncodeArguments {
                const ENCODINGS: &'static [i32];
                unsafe fn __invoke<R>(msg_send_fn: Imp, receiver: *mut AnyObject, sel: Sel, args: Self) -> R;
            }
            impl Encode for i8 {
                const ENCODING: i32 = 1;
            }
            impl EncodeArguments for () {
                const ENCODINGS: &'static [i32] = &[];
                unsafe fn __invoke<R>(msg_send_fn: Imp, receiver: *mut AnyObject, sel: Sel, _: Self) -> R {
                    let msg_send_fn: unsafe extern "C-unwind" fn(*mut AnyObject, Sel) -> R = unsafe {
                        core::mem::transmute(msg_send_fn)
                    };
                    unsafe { msg_send_fn(receiver, sel) }
                }
            }
            impl<A: Encode, B: Encode> EncodeArguments for (A, B) {
                const ENCODINGS: &'static [i32] = &[A::ENCODING, B::ENCODING];
                unsafe fn __invoke<R>(msg_send_fn: Imp, receiver: *mut AnyObject, sel: Sel, (a, b): Self) -> R {
                    let msg_send_fn: unsafe extern "C-unwind" fn(*mut AnyObject, Sel, A, B) -> R = unsafe {
                        core::mem::transmute(msg_send_fn)
                    };
                    unsafe { msg_send_fn(receiver, sel, a, b) }
                }
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "public val Byte.Companion.ENCODING: Int get() = 1")
        assertContains(rendered, "public val Unit.ENCODINGS: SliceRef<Int> get() = SliceRef.empty(PrimitiveLayouts.I32)")
        assertFalse(rendered.contains("ENCODINGS1"))
        assertFalse(rendered.contains("A.ENCODING"))
        assertFalse(rendered.contains("fun interface FnCallback"))
    }

    @Test
    fun fourAndFourteenElementTupleDestructuringEmitsTypedIndexedBindings() {
        val source =
            """
            pub trait ConvertArguments<Inner> {
                fn into_arguments(self) -> Inner;
            }
            pub fn invoke4<A, B, C, D>((a, b, c, d): (A, B, C, D)) -> (A, B, C, D) {
                (a, b, c, d)
            }
            impl<A, B, C, D> ConvertArguments<(A, B, C, D)> for (A, B, C, D) {
                fn into_arguments(self) -> (A, B, C, D) {
                    let (a, b, c, d) = self;
                    (a, b, c, d)
                }
            }
            pub fn invoke14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14>(
                (a, b, c, d, e, f, g, h, i, j, k, l, m, n): (T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14)
            ) -> T14 {
                n
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "@Suppress(\"UNCHECKED_CAST\")\n    val a = tupleArg0[0] as A")
        assertContains(rendered, "@Suppress(\"UNCHECKED_CAST\")\n    val a = this[0] as A")
        assertContains(rendered, "@Suppress(\"UNCHECKED_CAST\")\n    val n = tupleArg0[13] as T14")
        assertFalse(rendered.contains("val (a, b, c, d)"))
        assertFalse(rendered.contains("val (a, b, c, d, e, f, g, h, i, j, k, l, m, n)"))
    }

    @Test
    fun blockLocalEnumGlobQualifiesVariantsWithoutShadowingKotlinBuiltins() {
        val sources =
            mapOf(
                "lib.rs" to "pub mod helper;\npub mod user;",
                "helper.rs" to
                    """
                    pub enum Primitive {
                        Int,
                        String,
                        Char,
                    }
                    impl Primitive {
                        pub fn to_code(self) -> i32 { 0 }
                    }
                    pub enum Helper<E> {
                        Primitive(Primitive),
                        BitField(u8, Option<(u64, E)>),
                        NoneInvalid,
                    }
                    pub fn helper_cmp(h: Helper<i32>) -> i32 {
                        use Helper::*;
                        match h {
                            Primitive(p) => p.to_code(),
                            BitField(size, None) => size as i32,
                            BitField(size, Some((off, _))) => (size as i32) + (off as i32),
                            NoneInvalid => 0,
                        }
                    }
                    pub fn prim_kind(p: Primitive) -> i32 {
                        use Primitive::*;
                        match p {
                            Int => 1,
                            String => 2,
                            Char => 3,
                        }
                    }
                    """.trimIndent(),
                "user.rs" to
                    """
                    use crate::helper::{Helper, Primitive};
                    pub fn use_helper(h: Helper<i32>) -> i32 {
                        use Helper::*;
                        match h {
                            Primitive(_) => 1,
                            BitField(sz, None) => sz as i32,
                            BitField(sz, Some(_)) => sz as i32,
                            NoneInvalid => 0,
                        }
                    }
                    """.trimIndent(),
            )
        val written =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.sample",
                        "-o",
                        "proj/src/common/commonMain/kotlin/io/github/kotlinmania/sample",
                        "crate/src",
                    ),
                sources = sources.mapKeys { "crate/src/${it.key}" },
                dirRoot = "crate/src",
                rustKotlinProperties =
                    RustKotlinProperties(
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.sample",
                        projectName = "sample-kotlin",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                    ),
            )
        val helperKt = written.entries.first { it.key.endsWith("/Helper.kt") }.value
        val userKt = written.entries.first { it.key.endsWith("/User.kt") }.value
        assertFalse(helperKt.contains("import io.github.kotlinmania.sample.helper.Primitive.*"))
        assertFalse(helperKt.contains("import io.github.kotlinmania.sample.helper.Helper.*"))
        assertFalse(userKt.contains("import io.github.kotlinmania.sample.helper.Helper.*"))
        assertContains(helperKt, "is Helper.Primitive")
        assertContains(helperKt, "is Helper.BitField")
        assertContains(helperKt, "val (size, _) =")
        assertContains(userKt, "is Helper.BitField")
        assertContains(userKt, "val (sz, _) =")
    }

    @Test
    fun crossFileTransparentNewtypesAndFnAliasBridgeCleanlyInFfiActuals() {
        val sources =
            mapOf(
                "lib.rs" to "pub mod runtime;\npub mod ffi;",
                "runtime/mod.rs" to
                    """
                    use core::ffi::c_void;
                    use core::ptr::NonNull;
                    pub type Imp = unsafe extern "C-unwind" fn();
                    #[repr(transparent)]
                    pub struct Sel {
                        ptr: NonNull<c_void>,
                    }
                    pub mod bool_mod {
                        mod inner {
                            pub(crate) type BOOL = bool;
                        }
                        #[repr(transparent)]
                        pub struct Bool {
                            value: inner::BOOL,
                        }
                    }
                    """.trimIndent(),
                "ffi/class.rs" to
                    """
                    use core::ffi::c_char;
                    use crate::runtime::{Imp, Sel};
                    use crate::runtime::bool_mod::Bool;
                    pub struct AnyClass;
                    pub struct Method;
                    extern "C" {
                        pub fn class_getClassMethod(cls: *const AnyClass, name: Sel) -> *const Method;
                        pub fn class_respondsToSelector(cls: *const AnyClass, sel: Sel) -> Bool;
                        pub fn class_addMethod(cls: *mut AnyClass, name: Sel, imp: Imp, types: *const c_char) -> Bool;
                        pub fn class_replaceMethod(cls: *mut AnyClass, name: Sel, imp: Imp, types: *const c_char) -> Option<Imp>;
                        pub fn sel_registerName(name: *const c_char) -> Sel;
                    }
                    """.trimIndent(),
            )
        val written =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.objc2",
                        "-o",
                        "proj/src/common/commonMain/kotlin/io/github/kotlinmania/objc2",
                        "crate/src",
                    ),
                sources = sources.mapKeys { "crate/src/${it.key}" },
                dirRoot = "crate/src",
                metadataStripPrefix = "crate/src/",
                rustKotlinProperties =
                    RustKotlinProperties(
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.objc2",
                        projectName = "objc2-kotlin",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        projectFfiName = "Objc2",
                    ),
            )
        val nativeActuals =
            written.entries.firstOrNull { it.key.endsWith("ClassNativeActuals.kt") }?.value
                ?: error("Missing ClassNativeActuals.kt in ${written.keys}")
        val jvmActuals =
            written.entries.firstOrNull { it.key.endsWith("ClassJvmActuals.kt") }?.value
                ?: error("Missing ClassJvmActuals.kt in ${written.keys}")
        val jsActuals =
            written.entries.firstOrNull { it.key.endsWith("ClassJsActuals.kt") }?.value
                ?: error("Missing ClassJsActuals.kt in ${written.keys}")
        val cHeader =
            written.entries.firstOrNull { it.key.endsWith("ffi_cls_class_wrapper.h") }?.value
                ?: error("Missing ffi_cls_class_wrapper.h in ${written.keys}")

        assertContains(cHeader, "bool objc2FfiClsClassClassRespondsToSelector")
        assertContains(cHeader, "void* objc2FfiClsClassClassGetClassMethod(void* cls, void* name);")
        assertContains(nativeActuals, "name.ptr.rawAddress.toCPointer<ByteVar>()")
        assertContains(nativeActuals, "Bool(objc2FfiClsClassClassRespondsToSelector")
        assertContains(nativeActuals, "Sel(NonNull.newUnchecked(MutPtr(objc2FfiClsClassSelRegisterName")
        // A method's implementation is handed to C as its address, and the one C returns is that address.
        assertContains(nativeActuals, "public actual fun classAddMethod(cls: MutPtr, name: Sel, imp: CFnPtr, types: ConstPtr): Bool")
        assertContains(nativeActuals, "imp.rawAddress.toCPointer<ByteVar>()")
        assertContains(nativeActuals, "public actual fun classReplaceMethod(cls: MutPtr, name: Sel, imp: CFnPtr, types: ConstPtr): CFnPtr? =")
        assertContains(nativeActuals, ".let { if (it == 0L) null else CFnPtr.fromRawAddress(it) }")
        assertFalse(nativeActuals.contains("Imp { }"), nativeActuals)
        assertContains(jvmActuals, "sel.ptr.rawAddress")
        assertContains(jvmActuals, "Bool(FfiClsClassJniBridge.objc2FfiClsClassClassAddMethod")
        assertContains(jsActuals, "Bool((ffiClsClassNapiAddon.objc2FfiClsClassClassRespondsToSelector")
        assertFalse(nativeActuals.contains("= \n    Bool()"))
    }

    @Test
    fun declarativeExprMsgSendSelClassOverrideLocalMacroRulesCleanly() {
        val source =
            """
            #[macro_export]
            macro_rules! msg_send {
                (${'$'}(${'$'}tt:tt)*) => {
                    msg_send_parse!(${'$'}(${'$'}tt)*)
                };
            }
            pub struct Sel;
            pub struct AnyClass;
            pub trait NSObjectProtocol {
                fn is_equal(&self, other: i32) -> bool {
                    msg_send![self, isEqual: other]
                }
                fn hash(&self) -> usize {
                    msg_send![self, hash]
                }
            }
            pub fn call_super_and_lookup(this: &AnyClass, cls: &AnyClass) -> u32 {
                let _s: Sel = sel!(setFoo:bar:);
                let _c: &AnyClass = class!(NSObject);
                let _i: &AnyClass = __class_inner!("NSObject", "NSObject");
                msg_send![super(this, cls), foo]
            }
            """.trimIndent()
        val rendered = renderSingleKotlinFile(source, objcContext()).text
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcMsgSend")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcMsgSendSuper")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcSel")
        assertContains(rendered, "import io.github.kotlinmania.objc2.runtime.objcClass")
        assertContains(rendered, "objcMsgSend<Boolean>(this, \"isEqual:\", other)")
        assertContains(rendered, "objcMsgSend<Usize>(this, \"hash\")")
        assertContains(rendered, "objcSel(\"setFoo:bar:\")")
        assertContains(rendered, "objcClass(\"NSObject\")")
        assertContains(rendered, "objcMsgSendSuper<UInt>(thisRef, cls, \"foo\")")
        assertFalse(rendered.contains("return msgSendParse"))
    }

    @Test
    fun opaqueFfiHandleCoercionNestedMacroExportAndDistinctSupertraitAssocsWorkAcrossCrate() {
        val sources =
            mapOf(
                "lib.rs" to
                    """
                    #![no_std]
                    #[macro_use]
                    mod macros;
                    pub mod runtime;
                    """.trimIndent(),
                "macros/mod.rs" to
                    """
                    mod declare_item;
                    """.trimIndent(),
                "macros/declare_item.rs" to
                    """
                    #[macro_export]
                    macro_rules! __emit_traits {
                        (${'$'}ty:ident) => {
                            impl ${'$'}crate::runtime::BaseType for ${'$'}ty {
                                type Super = ${'$'}crate::runtime::OpaqueHandle;
                                fn cls() -> &'static ${'$'}crate::runtime::OpaqueHandle {
                                    loop {}
                                }
                            }
                            impl ${'$'}crate::runtime::DerivedTarget for ${'$'}ty {}
                        };
                    }
                    """.trimIndent(),
                "runtime.rs" to
                    """
                    use core::marker::PhantomData;

                    #[repr(C)]
                    pub struct OpaqueHandle {
                        _priv: [u8; 0],
                        _p: PhantomData<*mut ()>,
                    }

                    extern "C" {
                        fn c_offset(handle: *const OpaqueHandle) -> isize;
                        fn c_lookup(handle: *const OpaqueHandle) -> *const OpaqueHandle;
                    }

                    impl OpaqueHandle {
                        pub fn offset_value(&self) -> isize {
                            unsafe { c_offset(self) }
                        }

                        pub fn parent_ref(&self) -> Option<&OpaqueHandle> {
                            unsafe { c_lookup(self).as_ref() }
                        }
                    }

                    pub trait BaseType {
                        type Super;
                        fn cls() -> &'static OpaqueHandle;
                    }

                    pub trait DerivedTarget: BaseType {}

                    pub struct DerivedObj;
                    crate::__emit_traits!(DerivedObj);
                    """.trimIndent(),
            )
        val written =
            runSplitCrateCommand(
                args =
                    arrayOf(
                        "-r",
                        "--force",
                        "-p",
                        "io.github.kotlinmania.objc2",
                        "-o",
                        "proj/src/common/commonMain/kotlin/io/github/kotlinmania/objc2",
                        "crate/src",
                    ),
                sources = sources.mapKeys { "crate/src/${it.key}" },
                dirRoot = "crate/src",
                metadataStripPrefix = "crate/src/",
                rustKotlinProperties =
                    RustKotlinProperties(
                        projectGroup = "io.github.kotlinmania",
                        projectNamespace = "io.github.kotlinmania.objc2",
                        projectName = "objc2-kotlin",
                        crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
                        projectFfiName = "Objc2",
                    ),
            )
        val runtimeKt =
            written.entries.firstOrNull { it.key.endsWith("Runtime.kt") }?.value
                ?: error("Missing Runtime.kt in ${written.keys}")
        val runtimeNativeActuals =
            written.entries.firstOrNull { it.key.endsWith("RuntimeNativeActuals.kt") }?.value
                ?: error("Missing RuntimeNativeActuals.kt in ${written.keys}")

        assertContains(runtimeKt, "public open class OpaqueHandle(\n    public val fieldStorage: MutPtr,")
        assertContains(runtimeKt, "public fun typeLayout(): TypeLayout<OpaqueHandle>")
        assertContains(runtimeKt, "cOffset(this.fieldStorage.asConstPtr())")
        assertContains(runtimeKt, "cLookup(this.fieldStorage.asConstPtr()).asRef<OpaqueHandle>(typeLayoutT = OpaqueHandle.typeLayout())")
        assertContains(runtimeKt, "DerivedTarget<OpaqueHandle>")
        assertFalse(runtimeKt.contains("DerivedTarget<Any>"), "DerivedTarget must inherit Super=OpaqueHandle, not Any:\n$runtimeKt")
        assertContains(runtimeNativeActuals, "public actual fun cOffset(handle: ConstPtr): Isize")
    }

    @Test
    fun omittedDefaultTypeParamsAttachCompanionAndUnwrapOrDefaultAndAsRefReturnFlowWork() {
        val source =
            """
            use core::marker::PhantomData;

            pub struct DefaultTag;
            pub struct OpaqueHandle {
                _priv: [u8; 0],
                _p: PhantomData<*mut ()>,
            }
            pub struct DefaultedOwner<'a, E = DefaultTag>(PhantomData<&'a E>);

            impl DefaultedOwner<'_> {
                pub const fn create() -> Option<Self> {
                    None
                }
            }

            pub fn check_defaulted() -> DefaultedOwner<'static, DefaultTag> {
                DefaultedOwner::create().unwrap_or_default()
            }

            pub fn deref_handle(ptr: *const OpaqueHandle) -> &'static OpaqueHandle {
                let resolved = unsafe { ptr.cast::<OpaqueHandle>().as_ref().unwrap_unchecked() };
                resolved
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.sample",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.sample",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            )
        val rendered = renderSingleKotlinFile(source, header).text
        assertContains(rendered, "public companion object {")
        assertContains(rendered, "public fun create(): DefaultedOwner<DefaultTag>?")
        assertContains(rendered, "DefaultedOwner.create() ?: DefaultedOwner.default()")
        assertContains(rendered, "asRef<OpaqueHandle>(typeLayoutT = OpaqueHandle.typeLayout())!!")
    }

    @Test
    fun witnessConstantsUnderscoreMethodsQSelfTailAssocsAndValuePositionGenericFnEtaExpandWork() {
        val source =
            """
            use core::ptr::NonNull;

            pub trait SuperType {
                fn super_cls() -> u32;
            }

            pub trait BaseClass {
                type Ivars;
                type Super: SuperType;
                const NAME: &'static str;
                fn __drop_offset() -> i32;
            }

            pub trait HelperExt {
                const HAS_FLAG: bool;
            }

            impl<T: BaseClass> HelperExt for T {
                const HAS_FLAG: bool = true;
            }

            pub trait DispatchInner {
                type Inner: BaseClass;
                fn forward_super() -> u32 {
                    <Self::Inner as BaseClass>::Super::super_cls()
                }
            }

            unsafe fn flag_offset<T: BaseClass>(ptr: NonNull<T>) -> i32 {
                if T::HAS_FLAG {
                    T::__drop_offset()
                } else {
                    0
                }
            }

            unsafe fn callback_fn<T: BaseClass>(ptr: NonNull<T>, code: u32) {
                let _off = flag_offset(ptr);
                let _s = T::NAME;
                let _c = code;
            }

            pub fn register_callback<T: BaseClass>(cb: fn(NonNull<T>, u32)) {
                let _ = cb;
            }

            pub fn install_for<T: BaseClass>() {
                let f: fn(NonNull<T>, u32) = callback_fn::<T>;
                register_callback(f);
            }
            """.trimIndent()
        val header =
            FileHeaderContext(
                packageName = "io.github.kotlinmania.sample",
                projectGroup = "io.github.kotlinmania",
                projectNamespace = "io.github.kotlinmania.sample",
                crateNamespaces = mapOf("core" to "io.github.kotlinmania.rustlang.core"),
            )
        val rendered = renderSingleKotlinFile(source, header).text
        assertContains(rendered, "superClsInnerFn: () -> UInt")
        assertContains(rendered, "return superClsInnerFn()")
        assertContains(rendered, "blanketHelperExtHasFlag<Ivars, Super, T>()")
        assertContains(rendered, "dropOffsetTFn: () -> Int")
        assertContains(rendered, "nameTVal: String = \"\"")
        assertContains(rendered, "flagOffset<Ivars, Super, T>(ptr, dropOffsetTFn)")
        assertContains(rendered, "{ arg0: NonNull, arg1: UInt -> callbackFn<Ivars, Super, T>(arg0, arg1, nameTVal, dropOffsetTFn) }")
    }
}
