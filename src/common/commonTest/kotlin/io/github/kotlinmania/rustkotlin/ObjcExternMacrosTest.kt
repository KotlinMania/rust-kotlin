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
        assertContains(rendered, "): MTLTexture?")
        assertFalse(rendered.contains("ProtocolObject"))
        assertFalse(rendered.contains("Retained<"))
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
        assertContains(rendered, "return objcClassMsgSend<MTLCaptureManager>(\"MTLCaptureManager\", \"sharedCaptureManager\")")
        assertContains(rendered, "return objcInitMsgSend<MTLCaptureManager>(thisRef, \"init\")")
        assertContains(rendered, "public open fun outputURL(): Nsurl?")
        assertContains(rendered, "return objcMsgSend<Nsurl?>(this, \"outputURL\")")
        assertFalse(rendered.contains("Retained?"))
        assertContains(rendered, "return objcMsgSend<Boolean>(this, \"supportsDestination:\", destination)")
        assertContains(rendered, "return objcMsgSendError<Unit, NSError>(this, \"startCaptureWithDescriptor:error:\", descriptor)")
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
}
