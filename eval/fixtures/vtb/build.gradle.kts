// M5-VTB-01 eval fixtures: two external VTB v0 provider APKs (eval/m5/vtb-smoke.sh).
//   valid    com.vos.fixture.vtb, signed with this machine's debug key.
//   foreign  com.vos.fixture.vtb.foreign, signed with a throwaway key made in build/ at build time.
// Debug variants only; never shipped or installed outside emulator / Phone B smoke runs.
plugins {
    alias(libs.plugins.android.application)
}

val foreignKeystore = layout.buildDirectory.file("foreign-key/foreign.p12").get().asFile
val makeForeignKey = tasks.register<Exec>("makeForeignKey") {
    outputs.file(foreignKeystore)
    onlyIf { !foreignKeystore.exists() }
    doFirst { foreignKeystore.parentFile.mkdirs() }
    commandLine(
        File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-noprompt",
        "-keystore", foreignKeystore.path, "-storetype", "PKCS12", "-storepass", "android", "-keypass", "android",
        "-alias", "foreign", "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
        "-dname", "CN=VOS throwaway VTB foreign fixture",
    )
}

android {
    namespace = "com.vos.fixture.vtb"
    compileSdk = 35

    defaultConfig {
        minSdk = 34
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.1-fixture"
    }

    signingConfigs {
        create("foreign") {
            storeFile = foreignKeystore
            storeType = "PKCS12"
            storePassword = "android"
            keyAlias = "foreign"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = null
        }
    }

    flavorDimensions += "signer"
    productFlavors {
        create("valid") {
            dimension = "signer"
            applicationId = "com.vos.fixture.vtb"
            signingConfig = signingConfigs.getByName("debug")
        }
        create("foreign") {
            dimension = "signer"
            applicationId = "com.vos.fixture.vtb.foreign"
            signingConfig = signingConfigs.getByName("foreign")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.enable = false }
}

tasks.configureEach {
    if (name.startsWith("package") || name.startsWith("validateSigning")) dependsOn(makeForeignKey)
}

dependencies {
    implementation(project(":vtb-sdk"))
}
