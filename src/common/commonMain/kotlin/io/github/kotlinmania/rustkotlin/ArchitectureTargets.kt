package io.github.kotlinmania.rustkotlin

/**
 * Targets that share source sets. The [parts] are the targets among them that have source sets of their own, for what
 * Rust compiles in one way for some of them and in another for the rest.
 */
internal class ArchitectureTarget(
    val name: String,
    val partitions: List<CfgSourcePartition>,
    val parts: List<ArchitectureTarget> = emptyList(),
    /** What these targets add to the profile of the crate. Where there are parts, each of them says it. */
    private val describe: (CfgTargetProfile) -> CfgTargetProfile = { it },
) {
    /** Whether the parts are systems that one architecture has. */
    val isArchitecture: Boolean get() = partitions.any { it in ARCHITECTURE_PARTITIONS }

    /** The profiles of the targets that are not divided further. */
    fun profiles(base: CfgTargetProfile): List<CfgTargetProfile> =
        if (parts.isEmpty()) listOf(describe(base)) else parts.flatMap { it.profiles(base) }

    /** The target here or beneath that is written in [partition]. */
    fun find(partition: CfgSourcePartition): ArchitectureTarget? =
        if (partitions.any { it.mainRoot == partition.mainRoot }) this else parts.firstNotNullOfOrNull { it.find(partition) }

    companion object {
        private val ARCHITECTURE_PARTITIONS = listOf(aarch64TargetPartition(), x8664TargetPartition())

        /**
         * Every target that common code is compiled for, by architecture and then by system. `Portable` is every
         * architecture that the crate has no code for: each `target_arch` predicate is false there.
         */
        val all: ArchitectureTarget = ArchitectureTarget("", listOf(CfgSourcePartition.Core), listOf(aarch64(), x8664(), portable()))
    }
}

private fun system(
    os: String,
    vendor: String,
    env: String,
    features: String,
    family: String = "unix",
): CfgTargetProfile =
    CfgTargetProfile(
        targetOs = os,
        targetVendor = vendor,
        targetEnv = env,
        targetFamilies = setOf(family),
        targetFeatures = wordSet(features),
    )

/** What the source of a file has, one of them, that Rust compiles differently for the systems of one architecture. */
internal val SYSTEM_PREDICATES: List<String> =
    listOf("target_os", "target_feature", "target_vendor", "target_env", "target_family", "cfg(unix", "cfg(windows", "(unix)", "(windows)")

/** The targets of one system of an architecture, whose source sets start with [sourceRoot]. */
private fun target(name: String, sourceRoot: String, arch: String, system: CfgTargetProfile): ArchitectureTarget =
    ArchitectureTarget(name, listOf(sourceSet(sourceRoot, system.copy(targetArch = arch)))) { it.on(system).copy(targetArch = arch) }

private fun targets(name: String, sourceRoot: String, hints: CfgTargetProfile, vararg parts: ArchitectureTarget): ArchitectureTarget =
    ArchitectureTarget(name, listOf(sourceSet(sourceRoot, hints)), parts.toList())

private fun sourceSet(root: String, hints: CfgTargetProfile) = CfgSourcePartition.TargetSourceSet("${root}Main", "${root}Test", hints)

/**
 * The platforms whose one artifact for [arch] runs on each of [systems], with the machine's own native library: the JVM,
 * Android and JavaScript. It has what all of the systems have.
 */
private fun hosts(arch: String, systems: List<CfgTargetProfile>): ArchitectureTarget =
    ArchitectureTarget(
        "Host",
        HOSTS.map { host -> sourceSet("src/targets/$arch/ffi/${arch}Main/$host", CfgTargetProfile(targetArch = arch)) },
    ) { it.copy(targetArch = arch, systems = systems) }

/** WebAssembly is not among them: to Rust it is an architecture itself, `wasm32`. */
internal val HOSTS: List<String> = listOf("jvm", "android", "js")

private const val APPLE_SIMULATOR = "aes crc dpb fcma fp16 jsconv lor lse neon paca pacg pan pmuv3 ras rcpc rdm sha2 vh"
private const val APPLE_DEVICE = "aes neon pmuv3 sha2"
private const val APPLE_MAC =
    "aes crc dit dotprod dpb dpb2 fcma fhm flagm fp16 frintts jsconv lor lse neon paca pacg pan pmuv3 ras rcpc rcpc2 rdm sb " +
        "sha2 sha3 ssbs vh"

/** The `target_feature`s are what `rustc --print cfg --target` gives for each target. */
private fun aarch64(): ArchitectureTarget {
    val arch = "aarch64"
    val mac = system("macos", "apple", "", APPLE_MAC)
    val linux = system("linux", "unknown", "gnu", "neon")
    val android = system("android", "unknown", "", "neon")

    fun mobile(name: String, os: String, device: String): ArchitectureTarget =
        targets(
            name,
            "src/apple/$os/$os",
            CfgTargetProfile(targetOs = os, targetFamilies = setOf("unix")),
            target(name, "src/apple/$os/$os$device", arch, system(os, "apple", "", APPLE_DEVICE)),
            target("${name}Simulator", "src/apple/$os/${os}SimulatorArm64", arch, system(os, "apple", "sim", APPLE_SIMULATOR)),
        )
    return ArchitectureTarget(
        "Aarch64",
        listOf(aarch64TargetPartition()),
        listOf(
            targets(
                "Apple",
                "src/apple/apple",
                CfgTargetProfile(targetVendor = "apple", targetFamilies = setOf("unix")),
                target("Macos", "src/apple/macos/macosArm64", arch, mac),
                mobile("Ios", "ios", "Arm64"),
                mobile("Tvos", "tvos", "Arm64"),
                mobile("Watchos", "watchos", "DeviceArm64"),
            ),
            target("Linux", "src/native/linux/linuxArm64", arch, linux),
            target("AndroidNative", "src/android/native/androidNativeArm64", arch, android),
            hosts(arch, listOf(mac, linux, android)),
        ),
    )
}

private fun x8664(): ArchitectureTarget {
    val arch = "x86_64"
    val linux = system("linux", "unknown", "gnu", "fxsr sse sse2")
    val windows = system("windows", "pc", "gnu", "cmpxchg16b fxsr sse sse2 sse3", family = "windows")
    val android = system("android", "unknown", "", "fxsr popcnt sse sse2 sse3 sse4.1 sse4.2 ssse3")
    return ArchitectureTarget(
        "X8664",
        listOf(x8664TargetPartition()),
        listOf(
            target("Linux", "src/native/linux/linuxX64", arch, linux),
            target("Mingw", "src/native/mingw/mingwX64", arch, windows),
            target("AndroidNative", "src/android/native/androidNativeX64", arch, android),
            hosts(arch, listOf(linux, windows, android)),
        ),
    )
}

private fun portable(): ArchitectureTarget {
    val systems =
        listOf(
            system("macos", "apple", "", ""),
            system("linux", "unknown", "gnu", ""),
            system("windows", "pc", "gnu", "", family = "windows"),
            system("android", "unknown", "", ""),
        )
    return ArchitectureTarget("Portable", listOf(portableTargetPartition())) {
        it.copy(targetArch = portableTargetPartition().cfgHints.targetArch, systems = systems)
    }
}
