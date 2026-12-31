import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val unsignedCheck = providers.gradleProperty("unsignedCheck").orNull == "true"
val releaseCertificate = rootProject.file("gradle/release-cert.sha256").readText().trim()

android {
    namespace = "com.home.wirelessprint"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.home.wirelessprint"
        minSdk = 24
        targetSdk = 35
        versionCode = 6
        versionName = "2.2.0"
    }

    // Keep the signer of the locally distributed 2.0.0 APK, even if the SDK
    // regenerates its default keystore. Never publish an unverified replacement.
    val keyDir = file(providers.environmentVariable("WIRELESSPRINT_KEY_DIR")
        .getOrElse("${System.getProperty("user.home")}/.android/wirelessprint"))
    val passwordFile = keyDir.resolve("store.pass")
    val official = signingConfigs.create("official") {
        storeFile = keyDir.resolve("release.p12")
        storeType = "PKCS12"
        keyAlias = "wirelessprint"
        if (!unsignedCheck && passwordFile.isFile) {
            storePassword = passwordFile.readText().trim()
            keyPassword = storePassword
        }
    }
    val localSigner = !unsignedCheck && keyDir.isDirectory
    if (!unsignedCheck) {
        val verifyKey = tasks.register("verifyReleaseKey") {
            doLast {
                val path = requireNotNull(official.storeFile)
                check(path.isFile && official.storePassword != null) {
                    "Restore release.p12 and store.pass in $keyDir or use -PunsignedCheck=true for CI."
                }
                val store = KeyStore.getInstance(path, official.storePassword!!.toCharArray())
                val cert = checkNotNull(store.getCertificate(official.keyAlias)) { "Signing certificate missing" }
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                check(digest.joinToString("") { "%02x".format(it) } == releaseCertificate) {
                    "Wrong WirelessPrint signing certificate. Restore the original keystore."
                }
            }
        }
        tasks.matching { it.name == "preReleaseBuild" || (localSigner && it.name == "preDebugBuild") }
            .configureEach { dependsOn(verifyKey) }
    }

    buildTypes {
        debug {
            if (localSigner) signingConfig = official
        }
        release {
            if (!unsignedCheck) signingConfig = official
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions.unitTests.isIncludeAndroidResources = true

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.recyclerview:recyclerview:1.3.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
