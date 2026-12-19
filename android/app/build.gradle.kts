import java.util.Properties

plugins { id("com.android.application") version "9.5.3" }

// The signing key is kept outside the repository: VIDCOMP_KEYS is the folder with vidcomp.keystore and keystore.properties.
// Without it, the release build is left unsigned.
val keyFolder = System.getenv("VIDCOMP_KEYS")?.let { file(it) }
val signing = Properties().apply {
    keyFolder?.resolve("keystore.properties")?.takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "io.github.metoohard.vidcomp"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.metoohard.vidcomp"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = keyFolder!!.resolve("vidcomp.keystore")
            storePassword = signing.getProperty("password")
            keyAlias = "vidcomp"
            keyPassword = signing.getProperty("password")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
    }
}

dependencies {
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.media3:media3-effect:1.11.1")
    implementation("androidx.core:core:1.16.0")
}
