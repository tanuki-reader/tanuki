import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.metro)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    // Room generates expect/actual declarations (e.g. the database constructor); opt in so the
    // still-in-Beta expect/actual-classes feature doesn't emit warnings on every build.
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    iosArm64()
    iosSimulatorArm64()

    androidLibrary {
        namespace = "app.tanuki.core.data"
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

        withHostTest { isReturnDefaultValues = true }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.core.domain)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.androidx.room.runtime)
            implementation(libs.androidx.sqlite.bundled)
            // DataStore-backed app preferences (theme). okio provides the on-disk Path the
            // multiplatform store is created with (see PreferencesFileFactory).
            implementation(libs.androidx.datastore.preferences.core)
            implementation(libs.okio)
            // Downloaded chapters carry a manifest.json; see DownloadManifestDto.
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.okio.fakefilesystem)
        }
        // Host JVM can't load the Android AAR's native lib; MigrationsTest needs the desktop one.
        getByName("androidHostTest").dependencies { implementation(libs.androidx.sqlite.bundled.jvm) }
    }
}

// Room's KSP processor must run for every Kotlin target (Android + iOS).
dependencies {
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspIosArm64", libs.androidx.room.compiler)
    add("kspIosSimulatorArm64", libs.androidx.room.compiler)
}

room {
    schemaDirectory("$projectDir/schemas")
}