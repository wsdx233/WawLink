plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library")
}
kotlin {
    androidTarget()
    jvm("desktop")
    jvmToolchain(17)
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
        }
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation("org.apache.commons:commons-compress:1.27.1")
                implementation("com.google.code.gson:gson:2.13.2")
                implementation("org.tukaani:xz:1.10")
            }
        }
        androidMain { dependsOn(jvmSharedMain); dependencies {
            implementation("com.github.luben:zstd-jni:1.5.7-2@aar")
            implementation(project(":terminal-emulator"))
        } }
        val desktopMain by getting { dependsOn(jvmSharedMain); dependencies {
            implementation("com.github.luben:zstd-jni:1.5.7-2")
            implementation("org.jetbrains.pty4j:pty4j:0.13.4")
        } }
        commonTest.dependencies { implementation(kotlin("test")) }
        androidUnitTest.dependencies { implementation(kotlin("test-junit")) }
        val jvmSharedTest by creating { dependsOn(commonTest.get()) }
        val desktopTest by getting { dependsOn(jvmSharedTest) }
    }
}
android {
    namespace = "dev.wawlink.runtime"
    compileSdk = 35
    ndkVersion = "27.0.12077973"
    defaultConfig { minSdk = 26; ndk { abiFilters += "arm64-v8a" } }
    sourceSets["main"].resources.srcDir("src/jvmSharedMain/resources")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

abstract class BuildChrootHelper : Exec() {
    @get:OutputDirectory abstract val libraryDirectory: DirectoryProperty
}

// Package a PIE executable under lib/ so Android extracts it alongside the existing engine binaries.
val ndkCompiler = androidComponents.sdkComponents.ndkDirectory.map { ndk ->
    val binary = if (System.getProperty("os.name").startsWith("Windows")) "clang.exe" else "clang"
    ndk.dir("toolchains/llvm/prebuilt").asFile.listFiles().orEmpty()
        .asSequence().map { it.resolve("bin/$binary") }.single { it.isFile }
}
androidComponents.onVariants { variant ->
    val helper = tasks.register<BuildChrootHelper>("build${variant.name.replaceFirstChar(Char::uppercaseChar)}ChrootHelper") {
        val source = layout.projectDirectory.file("src/androidMain/c/chroot-helper.c")
        inputs.file(source)
        inputs.file(ndkCompiler)
        doFirst {
            val output = libraryDirectory.get().file("arm64-v8a/libwawlink_chroot.so").asFile
            output.parentFile.mkdirs()
            commandLine(ndkCompiler.get(), "--target=aarch64-linux-android26", "-std=c11", "-Wall", "-Wextra", "-Werror",
                "-Os", "-fPIE", "-pie", "-Wl,-z,max-page-size=16384", source.asFile, "-o", output)
        }
    }
    checkNotNull(variant.sources.jniLibs).addGeneratedSourceDirectory(helper, BuildChrootHelper::libraryDirectory)
}
