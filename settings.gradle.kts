pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "PhoneGroupingTTS"
include(":app")

// --- RHVoice in-process integration -----------------------------------
// RHVoice-core lives at external/RHVoice/src/android/RHVoice-core - fetched
// by a plain `git clone` in the CI workflow (see .github/workflows/build.yml),
// not a git submodule, since that path is left empty by default and only
// exists once the CI's clone step runs. We include it as a project here but
// override its build script with our own (rhvoice-core.gradle.kts, at the
// repo root) so it compiles as an Android *library* instead of upstream's
// standalone application - without ever editing the cloned source itself.
include(":rhvoice-core")
project(":rhvoice-core").projectDir = file("external/RHVoice/src/android/RHVoice-core")
// buildFileName is resolved relative to projectDir, so this walks back up to the
// repo root to use OUR tracked override file - the upstream build.gradle
// (application, multi-flavor) is never touched or referenced.
project(":rhvoice-core").buildFileName = "../../../../../rhvoice-core.gradle.kts"
