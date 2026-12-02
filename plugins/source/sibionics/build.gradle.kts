plugins {
    id("kmp-test-defaults")
    kotlin("multiplatform")
    // NOT com.android.library. AGP 9 refuses that plugin together with the multiplatform plugin.
    // Same reason as the :core modules and the other converted plugins.
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.metro)
}

// Generates SibionicsStrings (commonMain) and SibionicsStringIds (androidMain) from this module's
// res/values, the same generator the other plugins use. Registered by hand like :plugins:source,
// because the source repo's registerKeyStrings helper does not exist here; the values are the entry
// for "sibionics" in StringOwnerModules, which is what every shell's generated registry reads.
val generateSibionicsStrings = tasks.register<GenerateKeyStringsTask>("generateSibionicsStrings") {
    resDir.set(layout.projectDirectory.dir("src/androidMain/res"))
    packageName.set("app.aaps.plugins.source.sibionics")
    owner.set("sibionics")
    objectName.set("SibionicsStrings")
    idsObjectName.set("SibionicsStringIds")
    reportFile.set(layout.buildDirectory.file("reports/sibionicsStrings/translations.txt"))
    // Set explicitly: addGeneratedSourceDirectory only derives a convention from the task name, so
    // both properties would land on one directory and the second file written would delete the first.
    commonOutputDir.set(layout.buildDirectory.dir("generated/sibionicsStrings/common"))
    androidOutputDir.set(layout.buildDirectory.dir("generated/sibionicsStrings/android"))
}

kotlin {
    android {
        namespace = "app.aaps.plugins.source.sibionics"
        compileSdk { version = release(Versions.compileSdk) { minorApiLevel = Versions.compileSdkMinor } }
        minSdk = Versions.minSdk
        androidResources { enable = true }
        // isIncludeAndroidResources is what makes Robolectric work - see :core:ui for the detail.
        withHostTest {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
        compilerOptions { jvmTarget.set(Versions.jvmTarget) }

        // Same as the other KMP modules: without it MissingTranslation would switch on, and the
        // locale files that are empty today would fail a release build. The per locale report of
        // GenerateKeyStringsTask covers the same ground.
        lint {
            checkReleaseBuilds = false
            disable += "MissingTranslation"
            disable += "ExtraTranslation"
        }
    }

    // Keeping the targets is what stops an android-only import from quietly reaching common code
    // as more files move across. The ios klibs stay empty: this source is android-only.
    iosArm64()
    iosSimulatorArm64()

    // Desktop (Windows/macOS/Linux).
    jvm()

    // The driver carries the ported JugglucoNG corpus: pure Kotlin, but it leans on java.io (Data
    // streams, RandomAccessFile), which the KMP targets only allow on the JVM family. It lives in
    // jvmSharedMain, shared by androidMain and jvmMain, exactly like :implementation's JVM-only
    // sources. Applied explicitly, because the manual dependsOn below would otherwise switch the
    // automatic hierarchy off and silently unwire iosMain.
    applyDefaultHierarchyTemplate()

    sourceSets {
        val jvmSharedMain = create("jvmSharedMain") { dependsOn(commonMain.get()) }
        androidMain.get().dependsOn(jvmSharedMain)
        jvmMain.get().dependsOn(jvmSharedMain)

        // The names go to commonMain, the R.string id map to androidMain.
        commonMain {
            kotlin.srcDir(generateSibionicsStrings.flatMap { it.commonOutputDir })
            dependencies {
                implementation(project(":core:data"))
                implementation(project(":core:interfaces"))
                implementation(project(":core:keys"))
                implementation(project(":core:objects"))
                implementation(project(":core:ui"))
                implementation(project(":core:utils"))
                implementation(libs.jetbrains.compose.runtime)
                implementation(libs.jetbrains.compose.material3)
                implementation(libs.jetbrains.compose.foundation)
            }
        }

        androidMain {
            kotlin.srcDir(generateSibionicsStrings.flatMap { it.androidOutputDir })
            dependencies {
                implementation(libs.androidx.activity.compose)
                implementation(libs.com.google.zxing.core)
            }
        }

        commonTest {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        jvmTest {
            dependencies {
                implementation(kotlin("test"))
                // The ported JugglucoNG tests are JUnit4 (org.junit.Assert/Test) verbatim, so the
                // vintage engine bridges them onto the JUnit Platform kmp-test-defaults configures.
                implementation(libs.junit.junit)
                runtimeOnly(libs.org.junit.vintage.engine)
                runtimeOnly(libs.org.junit.platform.launcher)
            }
        }

        // Hand written, as in :plugins:source: test-module-dependencies applies com.android.library
        // and cannot be used by a multiplatform module.
        getByName("androidHostTest") {
            dependencies {
                implementation(project(":shared:tests"))
                implementation(kotlin("test"))
                implementation(libs.org.junit.jupiter)
                implementation(libs.org.junit.jupiter.api)
                implementation(libs.org.mockito.junit.jupiter)
                implementation(libs.org.mockito.kotlin)
                implementation(libs.com.google.truth)
                implementation(libs.org.robolectric)
                implementation(libs.org.json.android)
                runtimeOnly(libs.org.junit.vintage.engine)
                runtimeOnly(libs.org.junit.platform.launcher)
            }
        }
    }
}
