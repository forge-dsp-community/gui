// For the emulator test only: rom = a stand-in for the Forge service of the head unit's ROM (gui#60, #63, #64),
// gps = fixes with a speed (gui#49)
plugins { id("com.android.application") version "8.7.3" }
android {
    namespace = "com.avin.avant4.car"
    compileSdk = 35
    defaultConfig { minSdk = 24; targetSdk = 35; versionCode = 1; versionName = "1" }
    flavorDimensions += "part"
    productFlavors {
        create("rom") { applicationId = "com.avin.avant4.car" }
        create("gps") { applicationId = "fake.gps" }
    }
    buildFeatures { aidl = true }
    // the interface as the app has it
    sourceSets["rom"].aidl.srcDir("../../../app/src/main/aidl")
}
