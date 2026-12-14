plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.stryde.lab"
    compileSdk = 34
    defaultConfig { applicationId = "com.stryde.lab"; minSdk = 26; targetSdk = 34; versionCode = 1; versionName = "0.1" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("com.google.android.gms:play-services-location:21.3.0") }
