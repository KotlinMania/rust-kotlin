package io.github.kotlinmania.rustkotlin

import kotlin.time.TimeSource

/**
 * Policy governing how bare `cfg(<flag>)` identifiers and unconfigured `cfg(key = "value")`
 * predicates behave when not explicitly pinned in [CfgTargetProfile].
 */
public enum class UnknownCfgPolicy {
    /**
     * Open-world library default: unknown predicates return tri-state `null` during
     * `#[cfg(...)]` item/field pruning (preserving feature-gated items while allowing
     * complementary `#[cfg(X)]` / `#[cfg(not(X))]` deduplication) and `false` in
     * runtime `cfg!(...)` boolean expressions.
     */
    OPEN_WORLD_NULL,

    /**
     * Closed-world concrete target semantics (matching `rustc` without `--cfg <flag>`):
     * any bare flag or feature not explicitly enabled in [CfgTargetProfile] evaluates
     * to `false`.
     */
    CLOSED_WORLD_FALSE,

    /**
     * Permissive evaluation: unknown bare flags evaluate to `true`.
     */
    PERMISSIVE_TRUE,
}

/**
 * Structured target/features configuration used by `#[cfg(...)]` attribute pruning
 * and `cfg!(...)` boolean expression lowering.
 */
public data class CfgTargetProfile(
    public val pointerWidth: Int = 64,
    public val targetEndian: String = "little",
    public val targetArch: String? = null,
    public val targetOs: String? = null,
    public val targetEnv: String? = null,
    public val targetVendor: String? = null,
    public val targetFamilies: Set<String>? = null,
    public val enabledFeatures: Set<String>? = null,
    public val enabledCfgFlags: Set<String> = emptySet(),
    public val disabledCfgFlags: Set<String> = setOf("doc", "docsrs", "miri", "kani", "debug_assertions"),
    public val unknownPolicy: UnknownCfgPolicy = UnknownCfgPolicy.OPEN_WORLD_NULL,
    public val useRelativeDirPlatformHints: Boolean = false,
    /** What rustc gives `target_feature` for the target, or null where that is not known. */
    public val targetFeatures: Set<String>? = null,
    /**
     * The targets that one artifact runs on, where it runs on several. A predicate holds for it where it holds for each
     * of them.
     */
    public val systems: List<CfgTargetProfile> = emptyList(),
) {
    /** This configuration on [system], one of the targets its artifact runs on. */
    internal fun on(system: CfgTargetProfile): CfgTargetProfile =
        copy(
            targetOs = system.targetOs,
            targetEnv = system.targetEnv,
            targetVendor = system.targetVendor,
            targetFamilies = system.targetFamilies,
            targetFeatures = system.targetFeatures,
            systems = emptyList(),
        )
}

/** Process-local timing and active translation context for a single invocation. */
internal object TranslationSession {
    internal var sourceLayoutFile: io.github.kotlinmania.syn.File? = null
    internal var allowStdlibDestructors: Boolean = false

    /** The traits of the crate being translated that only another crate's generic type implements. */
    internal var foreignTraits: ForeignTraitInstances = ForeignTraitInstances(emptyList())

    /** The traits of the crate being translated whose implementation the result of a call chooses. */
    internal var returnDispatchedTraits: ReturnDispatchedTraits = ReturnDispatchedTraits(ExpandedCrate(emptyList()))

    /** What rustc infers of the crate being translated. */
    internal var crateInference: CrateInference = CrateInference(ExpandedCrate(emptyList()))

    /** The path of the file of the crate that is being translated. */
    internal var translatedPath: String? = null

    /** Which items of the file being translated are written, when its items differ by architecture. */
    internal var partialEmission: PartialEmission? = null

    /** The callback interfaces of the translated file's tests, where those are in more than one source set. */
    internal var testCallbacks: TestCallbacks? = null

    var timings = false
    var rawAbiMode = false
    var finalStructs = false
    var splitModuleRoots = false
    var rulesDirOverride: String? = null
    var activeRuleRegistryOverride: RuntimeRuleRegistry? = null
    var sourceFilePath: String? = null
    var currentRelativeSourceDir: String? = null
    var cfgTargetProfile: CfgTargetProfile = CfgTargetProfile()

    /**
     * The names the crate's own C and assembly define for the linker, when that C is written into the port being
     * translated into. A C function the Rust declares under one of these names is linked from the port's own
     * build, so its binding calls it; it is not looked up in the running process.
     */
    var crateNativeSymbols: Set<String> = emptySet()

    /** Whether the crate's own C names a symbol, as it does a function of the crate's Rust that it calls. */
    var isNamedByCrateC: (String) -> Boolean = { false }

    /**
     * The C condition under which the Rust being translated names each identifier it does not name everywhere,
     * read when the crate's own C is written into the port. A call to a function that C defines is compiled under
     * the condition its Rust name has here.
     */
    var crateNativeNameConditions: Map<String, String> = emptyMap()

    /**
     * What a library made of the crate's own C compiles, by path from the port's root, and the folder it finds
     * that C's headers in. The Node addon's build is given both.
     */
    var crateNativeAddonSources: List<String> = emptyList()
    var crateNativeAddonIncludeDir: String? = null

    /**
     * The crate's prebuilt objects the Node addon links, by path from the port's root: one entry for each platform
     * the crate has objects for.
     */
    var crateNativeAddonObjects: List<NapiPrebuiltObjects> = emptyList()
    var crateModuleSources: Map<String, String> = emptyMap()

    /** The modules that the crate is read with and its own files do not have, by path: an integration test of it. */
    var addedCrateSources: Map<String, String> = emptyMap()
    var crateTypeAliasDefaults: Map<String, String> = emptyMap()
    var crateOptionFnTypes: Set<String> = emptySet()
    var crateStructFieldTypes: Map<String, String> = emptyMap()
    var crateFnReturnTypes: Map<String, String> = emptyMap()
    var crateFnParamPointerKinds: Map<String, List<String>> = emptyMap()
    var crateOpaqueFfiHandleStructs: Set<String> = emptySet()
    var sharedModuleFile: io.github.kotlinmania.syn.File? = null
    var collectBatchPhantomFnStats: Boolean = false
    val batchEmptiedPhantomFnNames: MutableSet<String> = linkedSetOf()
    val batchStillGenericPhantomFnNames: MutableSet<String> = linkedSetOf()

    fun clear() {
        sourceLayoutFile = null
        translatedPath = null
        testCallbacks = null
        allowStdlibDestructors = false
        timings = false
        rawAbiMode = false
        finalStructs = false
        splitModuleRoots = false
        rulesDirOverride = null
        activeRuleRegistryOverride = null
        sourceFilePath = null
        currentRelativeSourceDir = null
        cfgTargetProfile = CfgTargetProfile()
        crateModuleSources = emptyMap()
        addedCrateSources = emptyMap()
        crateTypeAliasDefaults = emptyMap()
        crateOptionFnTypes = emptySet()
        crateStructFieldTypes = emptyMap()
        crateFnReturnTypes = emptyMap()
        crateFnParamPointerKinds = emptyMap()
        crateOpaqueFfiHandleStructs = emptySet()
        sharedModuleFile = null
        collectBatchPhantomFnStats = false
        batchEmptiedPhantomFnNames.clear()
        batchStillGenericPhantomFnNames.clear()
    }

    fun <T> measure(stage: String, action: () -> T): T {
        if (!timings) return action()
        val start = TimeSource.Monotonic.markNow()
        try {
            return action()
        } finally {
            println("timing\t$stage\t${start.elapsedNow().inWholeMicroseconds}us")
        }
    }
}
