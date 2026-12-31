plugins {
    // Bumped from 8.5.2 alongside Gradle itself (below) - AGP 8.5.2 predates the Gradle version
    // Kotlin 2.5.0 requires, so both move together to a still-8.x (non-major-bump) pairing.
    id("com.android.application") version "8.13.2" apply false
    // Bumped from 2.0.21: NewPipeExtractor v0.27+ is itself built with Kotlin 2.5.0, and its
    // library metadata can't be read by a Kotlin compiler this far behind (compile error:
    // "Module was compiled with an incompatible version of Kotlin... binary version 2.5.0,
    // expected 2.0.0").
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    // KSP versioning decoupled from the Kotlin version string as of 2.3.0 (it now reads the
    // project's own Kotlin version at build time) - no "2.5.0-x.y.z" tag exists to match the old scheme.
    id("com.google.devtools.ksp") version "2.3.16" apply false
}
