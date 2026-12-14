import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val localProperties = Properties().apply {
    val localFile = rootProject.file("local.properties")
    if (localFile.exists()) {
        localFile.inputStream().use { load(it) }
    }
}

fun readConfigProperty(key: String, defaultValue: String = ""): String {
    val fromGradle = (project.findProperty(key) as? String)?.trim()?.ifBlank { null }
    val fromEnv = System.getenv(key)?.trim()?.ifBlank { null }
    val fromLocal = localProperties.getProperty(key)?.trim()?.ifBlank { null }
    return fromGradle ?: fromEnv ?: fromLocal ?: defaultValue
}

fun buildRelayStreamUrl(host: String, port: Int, secureByDefault: Boolean): String {
    val cleanHost = host.trim().trimEnd('/')
    if (cleanHost.isBlank()) return ""
    val hasExplicitSecureScheme = cleanHost.startsWith("wss://", ignoreCase = true) ||
        cleanHost.startsWith("https://", ignoreCase = true)
    val hasExplicitPlainScheme = cleanHost.startsWith("ws://", ignoreCase = true) ||
        cleanHost.startsWith("http://", ignoreCase = true)
    val withoutScheme = cleanHost
        .replace(Regex("^(?i)(wss?|https?)://"), "")
        .trimEnd('/')
    val hostPortPart = withoutScheme.substringBefore("/")
    if (hostPortPart.isBlank()) return ""
    val scheme = when {
        hasExplicitSecureScheme -> "wss"
        hasExplicitPlainScheme -> "ws"
        secureByDefault -> "wss"
        else -> "ws"
    }
    val hostWithPort = if (hostPortPart.contains(":") || scheme == "wss") hostPortPart else "$hostPortPart:$port"
    return "$scheme://$hostWithPort/v1/stream"
}

android {
    namespace = "com.filetransfer.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.filetransfer.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        manifestPlaceholders["fileProviderAuthority"] = "${applicationId}.fileprovider"
        buildConfigField("String", "FILE_PROVIDER_AUTHORITY", "\"${applicationId}.fileprovider\"")
    }

    signingConfigs {
        create("release") {
            val keystorePath = (project.findProperty("KEYSTORE_FILE") as? String)
                ?: System.getenv("KEYSTORE_FILE")
            val keystoreFile = if (keystorePath != null) file(keystorePath) else null

            if (keystoreFile != null && keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = (project.findProperty("KEYSTORE_PASSWORD") as? String)
                    ?: System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = (project.findProperty("KEY_ALIAS") as? String)
                    ?: System.getenv("KEY_ALIAS") ?: ""
                keyPassword = (project.findProperty("KEY_PASSWORD") as? String)
                    ?: System.getenv("KEY_PASSWORD") ?: ""
            } else {
                logger.warn("==========================================================================")
                logger.warn("[WARNING] Không tìm thấy KEYSTORE_FILE. Tự động fallback sang Debug Keystore.")
                logger.warn("Bản APK này chỉ dùng cho kiểm thử nội bộ/CI. KHÔNG tải lên Google Play Store!")
                logger.warn("==========================================================================")
                // Tự động fallback an toàn ký bằng Debug Keystore trên môi trường CI/CD
                val debugSigning = getByName("debug")
                storeFile = debugSigning.storeFile
                storePassword = debugSigning.storePassword
                keyAlias = debugSigning.keyAlias
                keyPassword = debugSigning.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
            manifestPlaceholders["usesCleartextTraffic"] = "true"

            val defaultProductionRelay = "https://file-transfer-spe2.onrender.com/"
            val host = readConfigProperty("RELAY_HOST", defaultProductionRelay)
            val backupHost = readConfigProperty("BACKUP_RELAY_HOST")
            val relayPort = readConfigProperty("RELAY_PORT").toIntOrNull() ?: 8080
            val lanPort = readConfigProperty("LAN_PORT").toIntOrNull() ?: 8889
            val lanHost = readConfigProperty("LAN_HOST")
            val relayUrl = buildRelayStreamUrl(host, relayPort, secureByDefault = false)

            buildConfigField("String", "DEFAULT_RELAY_HOST", "\"$host\"")
            buildConfigField("String", "BACKUP_RELAY_HOST", "\"$backupHost\"")
            buildConfigField("int", "DEFAULT_RELAY_PORT", "$relayPort")
            buildConfigField("int", "DEFAULT_LAN_PORT", "$lanPort")
            buildConfigField("String", "DEFAULT_LAN_HOST", "\"$lanHost\"")
            buildConfigField("String", "RELAY_URL", "\"$relayUrl\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            manifestPlaceholders["usesCleartextTraffic"] = "false"

            val defaultProductionRelay = "https://file-transfer-spe2.onrender.com/"
            val host = readConfigProperty("RELAY_HOST", defaultProductionRelay)
            val backupHost = readConfigProperty("BACKUP_RELAY_HOST")
            val relayPort = readConfigProperty("RELAY_PORT").toIntOrNull() ?: 443
            val lanPort = readConfigProperty("LAN_PORT").toIntOrNull() ?: 8889
            val lanHost = readConfigProperty("LAN_HOST")
            val relayUrl = buildRelayStreamUrl(host, relayPort, secureByDefault = true)

            buildConfigField("String", "DEFAULT_RELAY_HOST", "\"$host\"")
            buildConfigField("String", "BACKUP_RELAY_HOST", "\"$backupHost\"")
            buildConfigField("int", "DEFAULT_RELAY_PORT", "$relayPort")
            buildConfigField("int", "DEFAULT_LAN_PORT", "$lanPort")
            buildConfigField("String", "DEFAULT_LAN_HOST", "\"$lanHost\"")
            buildConfigField("String", "RELAY_URL", "\"$relayUrl\"")

            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

ksp {
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(libs.tink.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.sqlcipher)
    implementation(libs.androidx.sqlite.ktx)
    implementation(libs.okhttp)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
