import org.jetbrains.kotlin.gradle.dsl.HasConfigurableKotlinCompilerOptions
import org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

/**
 * Consumers compile against the metadata of the published modules: an app on
 * the Kotlin version that AGP 9 bundles (2.2) must be able to read it, so they
 * target language and API version 2.2 and depend on the 2.2 standard library,
 * whatever compiler builds them. socketio-serialization is the exception: its
 * convention plugin raises the standard library to what kotlinx.serialization needs.
 */
fun <T> T.targetPublishedKotlin() where T : KotlinBaseExtension, T : HasConfigurableKotlinCompilerOptions<KotlinJvmCompilerOptions> {
    coreLibrariesVersion = "2.2.20"
    compilerOptions {
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        // Kotlin 2.5 deprecates 2.2 as a language version; every other warning stays an error.
        freeCompilerArgs.add("-Xwarning-level=DEPRECATED_LANGUAGE_VERSION:disabled")
    }
}
