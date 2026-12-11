import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
    id("com.android.library")
    `maven-publish`
}

val soraVersion = "0.23.6"
val upstreamTextMate = configurations.detachedConfiguration(
    dependencies.create("io.github.Rosemoe.sora-editor:language-textmate:$soraVersion@aar"),
).apply { isTransitive = false }
dependencies.registerTransform(PatchTextMateCaptures::class) {
    from.attribute(ARTIFACT_TYPE_ATTRIBUTE, "aar")
    to.attribute(ARTIFACT_TYPE_ATTRIBUTE, "wawlink-textmate-jar")
}
val patchedTextMate = upstreamTextMate.incoming.artifactView {
    attributes.attribute(ARTIFACT_TYPE_ATTRIBUTE, "wawlink-textmate-jar")
}.files

kotlin {
    androidTarget { publishLibraryVariants("release", "debug") }
    jvm("desktop")
    jvmToolchain(17)
    sourceSets {
        commonMain.dependencies {
            api(project(":agent-protocol"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.components.resources)
            implementation(compose.animation)
            implementation(compose.ui)
            // HCT / Material dynamic roles; Kotlin 2.1.10, no Compose dependency (Apache-2.0).
            implementation("com.materialkolor:material-color-utilities:2.0.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
        }
        androidMain.get().dependsOn(jvmSharedMain)
        androidMain.dependencies {
            implementation("io.github.Rosemoe.sora-editor:editor:$soraVersion")
            implementation(patchedTextMate)
            // The pinned upstream AAR has no resources or consumer rules. Its classes ship as
            // a local JAR; retain the dependencies from the original Maven runtime variant.
            runtimeOnly("com.google.code.gson:gson:2.13.1")
            runtimeOnly("org.jruby.jcodings:jcodings:1.0.63")
            runtimeOnly("org.jruby.joni:joni:2.2.6")
            runtimeOnly("org.snakeyaml:snakeyaml-engine:2.9")
            runtimeOnly("org.eclipse.jdt:org.eclipse.jdt.annotation:2.3.100")
        }
        androidUnitTest.dependencies { implementation(kotlin("test-junit")) }
        val desktopMain by getting {
            dependsOn(jvmSharedMain)
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation("com.fifesoft:rsyntaxtextarea:3.6.0")
                // JavaFX 21 runs on the application's JDK 17. Ship WebKit natives with the app.
                val os = System.getProperty("os.name").lowercase()
                val arm = System.getProperty("os.arch") in setOf("aarch64", "arm64")
                val platform = when {
                    os.contains("mac") -> if (arm) "mac-aarch64" else "mac"
                    os.contains("win") -> "win"
                    else -> if (arm) "linux-aarch64" else "linux"
                }
                listOf("base", "graphics", "controls", "media", "web").forEach {
                    implementation("org.openjfx:javafx-$it:21.0.13:$platform")
                }
            }
        }
        val desktopTest by getting { dependencies { implementation(kotlin("test")) } }
    }
}
android {
    namespace = "dev.wawlink.ui"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Pure tokenizer regressions run on the JVM; only Sora's Android logger needs default stubs.
    testOptions.unitTests.isReturnDefaultValues = true
    sourceSets.getByName("test").resources.srcDir("src/commonMain/composeResources/files")
}
compose.resources {
    publicResClass = true
    packageOfResClass = "dev.wawlink.ui.resources"
    generateResClass = always
}

/** Sora 0.23.6: pass TextMate's captured source to Matcher.appendReplacement as literal text. */
@CacheableTransform
abstract class PatchTextMateCaptures : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        ZipFile(inputArtifact.get().asFile).use { aar ->
            val classes = checkNotNull(aar.getEntry("classes.jar")) { "Sora TextMate AAR is missing classes.jar" }
            ZipInputStream(aar.getInputStream(classes)).use { input ->
                ZipOutputStream(outputs.file("language-textmate-patched.jar").outputStream().buffered()).use { output ->
                    val buffer = ByteArray(8192)
                    var patched = false
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(ZipEntry(entry.name).apply { time = 0L })
                        if (entry.name == "org/eclipse/tm4e/core/internal/utils/RegexSource.class") {
                            output.write(patchReplacement(input.readBytes()))
                            patched = true
                        } else {
                            while (true) {
                                val count = input.read(buffer)
                                if (count == -1) break
                                output.write(buffer, 0, count)
                            }
                        }
                        output.closeEntry()
                    }
                    check(patched) { "Sora TextMate classes.jar is missing RegexSource" }
                }
            }
        }
    }

    private fun patchReplacement(bytecode: ByteArray): ByteArray {
        val source = ClassNode().also { ClassReader(bytecode).accept(it, 0) }
        val method = source.methods.single { it.name == "replaceCaptures" }
        val matcher = "java/util/regex/Matcher"
        val append = method.instructions.asSequence().filterIsInstance<MethodInsnNode>().single {
            it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == matcher && it.name == "appendReplacement" &&
                it.desc == "(Ljava/lang/StringBuffer;Ljava/lang/String;)Ljava/util/regex/Matcher;"
        }
        // The argument at the top of the stack is the replacement string. Stack depth is unchanged.
        method.instructions.insertBefore(append, MethodInsnNode(
            Opcodes.INVOKESTATIC, matcher, "quoteReplacement", "(Ljava/lang/String;)Ljava/lang/String;", false,
        ))
        return ClassWriter(0).also { source.accept(it) }.toByteArray()
    }
}
