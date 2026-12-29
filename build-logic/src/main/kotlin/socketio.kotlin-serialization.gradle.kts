// The kotlinx.serialization adapter: a published JVM library with the serialization compiler plugin.
plugins {
    id("socketio.kotlin-library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val libs = the<VersionCatalogsExtension>().named("libs")

// Publish the standard library that kotlinx.serialization needs. With the 2.2 one as this module's
// own dependency, Maven would prefer it, because it is nearer than the one kotlinx.serialization declares.
kotlin {
    coreLibrariesVersion = libs.findVersion("serialization-stdlib").get().requiredVersion
}
