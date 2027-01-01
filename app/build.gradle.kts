plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
val proxy = (System.getenv("PROXY_URL") ?: "").trim().trimEnd('/')
require(proxy.startsWith("https://")) { "Add the PROXY_URL variable in GitHub" }

android {
    buildFeatures { buildConfig = true }
    namespace = "com.example.tradebot"
    compileSdk = 37
    packaging { resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DISCLAIMER", "META-INF/DEPENDENCIES",
        "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/FastDoubleParser-*") }
    // Same key on every build, so updates install over the old app.
    signingConfigs { getByName("debug") { storeFile = file("debug.keystore")
        storePassword = System.getenv("KEYSTORE_PASSWORD")
        keyAlias = "androiddebugkey"
        keyPassword = System.getenv("KEYSTORE_PASSWORD") } }
    defaultConfig { buildConfigField("String", "WC_PROJECT_ID", "\"${(System.getenv("WC_PROJECT_ID") ?: "").trim()}\""); applicationId = "com.example.tradebot"; minSdk = 26; targetSdk = 34; versionCode = 1; versionName = "1.0"
        buildConfigField("String", "PROXY_URL", "\"$proxy\"") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    implementation(platform("com.reown:android-bom:1.6.19"))
    implementation("com.reown:android-core")
    implementation("com.reown:sign")
    implementation("org.web3j:crypto:4.12.3")
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
