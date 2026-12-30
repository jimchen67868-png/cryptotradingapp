plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
val proxy = (System.getenv("PROXY_URL") ?: "").trim().trimEnd('/')
require(proxy.startsWith("https://")) { "Add the PROXY_URL variable in GitHub" }

android {
    buildFeatures { buildConfig = true }
    namespace = "com.example.tradebot"
    compileSdk = 35
    // Same key on every build, so updates install over the old app.
    signingConfigs { getByName("debug") { storeFile = file("debug.keystore")
        storePassword = System.getenv("KEYSTORE_PASSWORD")
        keyAlias = "androiddebugkey"
        keyPassword = System.getenv("KEYSTORE_PASSWORD") } }
    defaultConfig { applicationId = "com.example.tradebot"; minSdk = 26; targetSdk = 34; versionCode = 1; versionName = "1.0"
        buildConfigField("String", "PROXY_URL", "\"$proxy\"") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
