// Override build script for the ":rhvoice-core" project (wired in settings.gradle.kts).
// projectDir = external/RHVoice/src/android/RHVoice-core (the submodule, untouched).
//
// Upstream builds this directory as a standalone `com.android.application` with
// several product flavors (Alpha/Dev) and its own CMake/NDK native build. We
// instead build it here as a plain `com.android.library` so its JNI classes
// (TTSEngine, VoiceInfo, etc.) and native .so can be linked directly into our
// own app process - no separate installed app, no inter-process TTS binding.
//
// KNOWN GUESSES IN THIS FILE (fix these from the first CI failure):
//   - externalNativeBuild: no longer a fixed guessed path - see the
//     self-locating search below, which finds the real Android.mk/
//     CMakeLists.txt in the checked-out submodule at configuration time.
//   - The dependency list below is seeded from the imports visible in
//     RHVoiceService.java (Guava, AndroidX lifecycle/preference/localbroadcast).
//     Add/remove based on real compiler errors.
//   - namespace must match whatever package the submodule's R class / resources
//     expect. com.github.olga_yakovleva.rhvoice.android is the app's known
//     package name; change this if resource references don't resolve.

// --- Locate the real native build script instead of guessing -----------
// Confirmed from upstream's build.gradle: RHVoice-core is built with
// ndk-build (an Android.mk), not CMake - it has a defaultConfig block like
// `externalNativeBuild { ndkBuild { arguments 'V=1'; cppFlags = [...] } }`.
// The submodule is a plain `git clone` done by an earlier CI step (see
// settings.gradle.kts), so by the time Gradle configures this project the
// real file is already on disk - no need to hardcode/guess its exact
// sub-path, which is what caused the previous CXX1400 failure. Search for
// it instead, and fail loudly with the actual candidates found if the
// search is ambiguous, rather than guessing again.
val rhvoiceCoreDir = projectDir
val ndkBuildCandidates = rhvoiceCoreDir.walkTopDown()
    .onEnter { it.name != ".git" && it.name != "build" && it.name != ".externalNativeBuild" && it.name != ".cxx" }
    .filter { it.isFile && it.name == "Android.mk" }
    .toList()
val cmakeCandidates = rhvoiceCoreDir.walkTopDown()
    .onEnter { it.name != ".git" && it.name != "build" && it.name != ".externalNativeBuild" && it.name != ".cxx" }
    .filter { it.isFile && it.name == "CMakeLists.txt" }
    .toList()

plugins {
    id("com.android.library")
}

android {
    namespace = "com.github.olga_yakovleva.rhvoice.android"
    compileSdk = 34

    defaultConfig {
        minSdk = 21
        // SettingsListFragment.java reads BuildConfig.VERSION_NAME directly.
        // Library modules' defaultConfig has no versionName property (that's
        // application-only DSL) and AGP won't generate the field on its own,
        // so declare it manually as a custom BuildConfig field instead.
        buildConfigField("String", "VERSION_NAME", "\"1.0\"")

        ndk {
            // Trim to the ABIs you actually ship to keep build times down.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        if (ndkBuildCandidates.size == 1) {
            externalNativeBuild {
                ndkBuild {
                    // Matches upstream's own defaultConfig.externalNativeBuild.ndkBuild block.
                    arguments += listOf("V=1")
                    cppFlags += listOf("-fexceptions", "-frtti", "-std=c++11")
                }
            }
        }
    }

    externalNativeBuild {
        when {
            ndkBuildCandidates.size == 1 -> ndkBuild {
                path = ndkBuildCandidates.single()
            }
            ndkBuildCandidates.isEmpty() && cmakeCandidates.size == 1 -> cmake {
                path = cmakeCandidates.single()
            }
            else -> throw GradleException(
                "Could not uniquely locate RHVoice-core's native build script under " +
                    "$rhvoiceCoreDir.\n" +
                    "Android.mk candidates (${ndkBuildCandidates.size}): $ndkBuildCandidates\n" +
                    "CMakeLists.txt candidates (${cmakeCandidates.size}): $cmakeCandidates\n" +
                    "Pick the right one and hardcode it here."
            )
        }
    }

    // Upstream's AndroidManifest.xml declares this as a launchable application
    // (icon, theme, a MAIN/LAUNCHER activity, broadcast receivers for its own
    // data-download flow). That is invalid for a library and will conflict
    // with our app's own manifest during merge, so we swap in a trimmed
    // manifest that only declares the package name.
    sourceSets {
        getByName("main") {
            manifest.srcFile("${rootDir}/rhvoice-core-library-manifest.xml")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Android.mk does `$(call import-module,prefab/curl)` (used by the native
    // side of the voice-pack download workers for HTTPS transport). Prefab is
    // how AGP wires a Maven AAR's prebuilt native library into ndk-build's
    // import path, and it's off by default.
    buildFeatures {
        buildConfig = true
        prefab = true
    }
}

dependencies {
    // Provides the "curl" Prefab package (module tag "prefab/curl") that
    // Android.mk imports. Google's own ndkports build of libcurl.
    implementation("com.android.ndk.thirdparty:curl:7.85.0-beta-1")
    // curl's own Prefab metadata declares a dependency on an "openssl"
    // package - Prefab resolves that as a sibling Gradle dependency, not
    // something bundled inside the curl AAR, so it must be declared too.
    // Must be the exact release ndkports paired with curl 7.85.0-beta-1
    // (their commit history publishes them together) - a mismatched OpenSSL
    // version makes Prefab report "depends on an incompatible library".
    implementation("com.android.ndk.thirdparty:openssl:1.1.1q-beta-1")

    implementation("com.google.guava:guava:33.2.1-android")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    // RHVoiceService extends a Service and uses ServiceLifecycleDispatcher,
    // which lives in lifecycle-service, not lifecycle-runtime-ktx.
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")

    // Voice-data download/sync workers (DataPack, DataWorker, DataSyncWorker,
    // NetworkDataSyncWorker, ConfirmNetworkDataWorker, PackageDirectoryWorker).
    implementation("androidx.work:work-runtime:2.9.1")

    // Material widgets used by the UI fragments (MaterialToolbar, MaterialButton,
    // MaterialDividerItemDecoration, MaterialAlertDialogBuilder, DynamicColors).
    implementation("com.google.android.material:material:1.12.0")

    // PlayerFragment is written against the legacy (pre-Media3) ExoPlayer 2 API
    // (com.google.android.exoplayer2.*), so pin ExoPlayer 2 rather than Media3,
    // which lives under a different package.
    //
    // Must stay BELOW r2.18.0: that release changed AudioAttributes
    // .getAudioAttributesV21()'s return type from android.media.AudioAttributes
    // to a new AudioAttributesV21 wrapper class (to speed up ART verification
    // on API<21). PlayerFragment.java calls
    // `b.setAudioAttributes(audioAttrs.getAudioAttributesV21())` expecting the
    // old android.media.AudioAttributes return type directly, so a >=2.18.0
    // release fails with "AudioAttributesV21 cannot be converted to
    // AudioAttributes". 2.17.1 is the last release before that change.
    implementation("com.google.android.exoplayer:exoplayer:2.17.1")

    // Repository parses the package directory JSON with Moshi over an Okio source.
    implementation("com.squareup.moshi:moshi:1.15.1")
    implementation("com.squareup.okio:okio:3.9.0")

    // MyApplication extends MultiDexApplication and installs the Conscrypt
    // security provider.
    implementation("androidx.multidex:multidex:2.0.1")
    implementation("org.conscrypt:conscrypt-android:2.5.2")

    // MainActivity/SettingsActivity call androidx.activity.EdgeToEdge, added in
    // activity 1.9.0; the preference/lifecycle deps above may pull in an older
    // transitive version, so force it explicitly.
    implementation("androidx.activity:activity:1.9.1")
}
