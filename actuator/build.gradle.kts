plugins {
    alias(libs.plugins.android.application)
}

@Suppress("UNCHECKED_CAST")
val releaseSigning = rootProject.extra["vosReleaseSigning"] as Map<String, String>?

android {
    namespace = "com.vos.actuator"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vos.actuator"
        minSdk = 34
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.1"
        // M1-AUTH-01 probe (eval/m1/auth-probe), in the debug androidTest APK only.
        testInstrumentationRunner = "com.vos.eval.auth.AuthProbe"
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("release") {
                storeFile = file(releaseSigning.getValue("storeFile"))
                storePassword = releaseSigning.getValue("storePassword")
                keyAlias = releaseSigning.getValue("keyAlias")
                keyPassword = releaseSigning.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // AGP's default debug keystore: a different cert from release by construction.
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        // Tier P VOS Image priv-app build (TARGET-PLAN §4.4, M4-PRIV-01): identical to release
        // except it merges actuator/src/tierP/AndroidManifest.xml requesting the exact Tier P
        // signature|privileged allowlist. Never sideloaded as Tier S.
        create("tierP") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
        }
    }

    sourceSets["androidTest"].java.srcDir(rootProject.file("eval/m1/auth-probe/java"))

    buildFeatures {
        buildConfig = true // BuildConfig.DEBUG gates the debug mic/speaker files in TurnService
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // The actuator hosts the VTB registry and binds providers (§3.4).
    implementation(project(":vtb-sdk"))
    implementation(project(":ipc"))
    testImplementation(libs.junit)
    testImplementation(libs.orgjson) // android.jar's org.json is a stub in JVM tests
}
