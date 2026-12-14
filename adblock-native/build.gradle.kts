import java.io.File
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.process.CommandLineArgumentProvider

plugins {
    alias(libs.plugins.android.library)
}

val disableNativeBuild = providers.gradleProperty("disableNativeBuild").orNull == "true"
val explicitNativeAbis = providers.gradleProperty("nexaNativeAbis").orNull
    ?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    ?.takeIf { it.isNotEmpty() }
val debugDefaultAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val releaseDefaultAbis = listOf("arm64-v8a", "armeabi-v7a")

val localPropertiesFile = rootProject.file("local.properties")
val localProperties = Properties().apply {
    if (localPropertiesFile.isFile) {
        localPropertiesFile.inputStream().use(::load)
    }
}

fun resolveSdkDir(): File? {
    val fromEnv = providers.environmentVariable("ANDROID_HOME").orNull
        ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
    val fromLocal = localProperties.getProperty("sdk.dir")
    return listOfNotNull(fromEnv, fromLocal)
        .map(::File)
        .firstOrNull(File::isDirectory)
}

fun resolveNdkDir(): String? {
    val fromEnv = providers.environmentVariable("ANDROID_NDK_HOME").orNull
        ?: providers.environmentVariable("NDK_HOME").orNull
    if (!fromEnv.isNullOrBlank() && File(fromEnv).isDirectory) return fromEnv
    val ndkRoot = resolveSdkDir()?.let { File(it, "ndk") } ?: return null
    return ndkRoot.listFiles()
        ?.filter(File::isDirectory)
        ?.sortedByDescending(File::getName)
        ?.firstOrNull()
        ?.absolutePath
}

abstract class BuildRustAndroidJniLibsTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:Input
    abstract val manifestPath: Property<String>

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val minSdkVersion: Property<Int>

    @get:Input
    @get:Optional
    abstract val ndkHome: Property<String>

    @get:Input
    abstract val disabled: Property<Boolean>

    @get:Input
    abstract val stripForRelease: Property<Boolean>

    @get:Input
    abstract val enableDiagnostics: Property<Boolean>

    @get:Input
    abstract val cargoTargetDir: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val symbolsDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDir.get().asFile
        val symOut = symbolsDir.get().asFile
        if (disabled.get()) {
            out.deleteRecursively()
            symOut.deleteRecursively()
            out.mkdirs()
            symOut.mkdirs()
            logger.lifecycle("Native Rust build skipped (-PdisableNativeBuild=true)")
            return
        }
        out.mkdirs()
        symOut.mkdirs()
        val ndk = ndkHome.orNull
            ?: error("Android NDK not found. Install NDK r27+ or set ANDROID_NDK_HOME, or pass -PdisableNativeBuild=true.")
        val cargoBin = resolveCargoExecutable()
        val args = mutableListOf(cargoBin, "ndk", "--platform", minSdkVersion.get().toString(), "-o", out.absolutePath)
        for (abi in abis.get()) {
            args.add("-t")
            args.add(abi)
        }
        args.addAll(listOf("build", "--release", "--manifest-path", manifestPath.get(), "-p", "nexa-native-jni"))
        if (enableDiagnostics.get()) {
            args.addAll(listOf("--features", "diagnostics"))
        }

        val workspaceDir = File(manifestPath.get()).parentFile
        val cargoDir = File(cargoBin).parentFile?.absolutePath
        execOperations.exec {
            workingDir = workspaceDir
            commandLine(args)
            environment("ANDROID_NDK_HOME", ndk)
            environment("CARGO_TARGET_DIR", cargoTargetDir.get())
            if (cargoDir != null) {
                val currentPath = System.getenv("PATH").orEmpty()
                environment("PATH", "$cargoDir${File.pathSeparator}$currentPath")
            }
        }

        // Archive unstripped .so copies for crash symbolication, then strip release binaries
        // (APKs store page-aligned native libs uncompressed, so stripping .symtab/.strtab saves ~1.5 MB).
        val stripTool = resolveLlvmStrip(ndk)
        for (abi in abis.get()) {
            val so = File(out, "$abi/libnexa_native.so")
            if (!so.isFile) continue
            val symTarget = File(symOut, "$abi/libnexa_native.so")
            symTarget.parentFile?.mkdirs()
            so.copyTo(symTarget, overwrite = true)
            if (stripForRelease.get() && stripTool != null) {
                execOperations.exec {
                    commandLine(stripTool.absolutePath, "--strip-unneeded", so.absolutePath)
                }
            }
        }
    }

    private fun resolveLlvmStrip(ndk: String): File? {
        val prebuiltDir = File(ndk, "toolchains/llvm/prebuilt")
        return prebuiltDir.listFiles()
            ?.filter(File::isDirectory)
            ?.map { File(it, "bin/llvm-strip") }
            ?.firstOrNull(File::canExecute)
    }

    private fun resolveCargoExecutable(): String {
        val homeCargo = File(System.getProperty("user.home"), ".cargo/bin/cargo")
        return if (homeCargo.canExecute()) homeCargo.absolutePath else "cargo"
    }
}

abstract class BuildRustHostJniTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:Input
    abstract val manifestPath: Property<String>

    @get:Input
    abstract val targetDir: Property<String>

    @get:Input
    abstract val disabled: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDir.get().asFile
        if (disabled.get()) {
            out.deleteRecursively()
            out.mkdirs()
            return
        }
        out.mkdirs()
        val cargoBin = File(System.getProperty("user.home"), ".cargo/bin/cargo")
            .takeIf(File::canExecute)?.absolutePath ?: "cargo"
        val workspaceDir = File(manifestPath.get()).parentFile
        val cargoDir = File(cargoBin).parentFile?.absolutePath
        execOperations.exec {
            workingDir = workspaceDir
            commandLine(
                cargoBin, "build", "--release",
                "--manifest-path", manifestPath.get(),
                "-p", "nexa-native-jni",
                "--features", "diagnostics",
            )
            environment("CARGO_TARGET_DIR", targetDir.get())
            if (cargoDir != null) {
                val currentPath = System.getenv("PATH").orEmpty()
                environment("PATH", "$cargoDir${File.pathSeparator}$currentPath")
            }
        }
        val releaseDir = File(targetDir.get(), "release")
        val libFile = listOf("libnexa_native.so", "libnexa_native.dylib", "nexa_native.dll")
            .map { File(releaseDir, it) }
            .firstOrNull(File::isFile)
            ?: error("Host native library not found in $releaseDir")
        libFile.copyTo(File(out, libFile.name), overwrite = true)
    }
}

val nativeWorkspaceDir = rootProject.file("native")
val rustSourceFiles = fileTree(nativeWorkspaceDir) {
    include("Cargo.toml", "Cargo.lock", ".cargo/config.toml", "**/Cargo.toml", "**/src/**", "**/data/**")
    exclude("target/**")
}

val buildRustHostJni = tasks.register<BuildRustHostJniTask>("buildRustHostJni") {
    rustSources.from(rustSourceFiles)
    manifestPath.set(File(nativeWorkspaceDir, "Cargo.toml").absolutePath)
    targetDir.set(File(nativeWorkspaceDir, "target/host").absolutePath)
    disabled.set(disableNativeBuild)
    outputDir.set(layout.buildDirectory.dir("generated/hostJni"))
}

android {
    namespace = "com.elewashy.nexa.nativebridge"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { test ->
            test.dependsOn(buildRustHostJni)
            val hostDir = buildRustHostJni.flatMap { it.outputDir }
            test.jvmArgumentProviders.add(CommandLineArgumentProvider {
                listOf("-Dnexa.native.lib.dir=${hostDir.get().asFile.absolutePath}")
            })
        }
    }
}

androidComponents {
    onVariants { variant ->
        val variantAbis = explicitNativeAbis
            ?: if (variant.buildType == "release") releaseDefaultAbis else debugDefaultAbis
        val taskName = "buildRustAndroidJniLibs${variant.name.replaceFirstChar(Char::uppercase)}"
        val cargoTask = tasks.register<BuildRustAndroidJniLibsTask>(taskName) {
            rustSources.from(rustSourceFiles)
            manifestPath.set(File(nativeWorkspaceDir, "Cargo.toml").absolutePath)
            abis.set(variantAbis)
            minSdkVersion.set(26)
            ndkHome.set(resolveNdkDir())
            disabled.set(disableNativeBuild)
            stripForRelease.set(variant.buildType == "release")
            enableDiagnostics.set(variant.buildType != "release")
            cargoTargetDir.set(File(nativeWorkspaceDir, "target/android-${variant.name}").absolutePath)
            outputDir.set(layout.buildDirectory.dir("generated/jniLibs/${variant.name}"))
            symbolsDir.set(layout.buildDirectory.dir("outputs/native-symbols/${variant.name}"))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            cargoTask,
            BuildRustAndroidJniLibsTask::outputDir,
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    testImplementation(libs.junit)
}
