import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    androidLibrary {
        namespace = "app.tanuki.assets.designSystem"
        compileSdk =
            libs.versions.android.compileSdk
                .get()
                .toInt()
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()

        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }

        // Packages `androidMain/res` (the Bricolage Grotesque display font); the AGP KMP library plugin
        // disables Android resource processing by default.
        androidResources {
            enable = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.ui)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.compose.components.resources)
            // The search bars' system back, which leaves search before it leaves the screen.
            implementation(libs.androidx.navigationevent.compose)
            // Cover art loading for MangaCoverTile. The MangaCover primitive stays loader-agnostic
            // (image slot); the tile is the app-level convenience that fills it via Coil's singleton
            // ImageLoader (configured in App.kt). Kept an implementation dep so consumers don't inherit it.
            implementation(libs.coil.compose)
            // For coverImageRequest's httpHeaders(): a couple of sources' image CDNs check the Referer
            // and 403 without it, so a cover request has to be able to carry headers.
            implementation(libs.coil.network.core)
        }
    }
}

compose.resources {
    // Deterministic package for the generated `Res`, as in the feature modules.
    packageOfResClass = "app.tanuki.assets.designSystem.resources"
    // Features read the generic labels (Unread/Read, ...) rather than each re-declaring them.
    publicResClass = true
}

dependencies {
    androidRuntimeClasspath(libs.compose.uiTooling)
}