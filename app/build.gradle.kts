plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "app.booth"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.booth"
        minSdk = 29
        targetSdk = 34
        // -Pbooth.versionCode / -Pbooth.versionName build a test fixture (e.g. a next-code APK for an upgrade test)
        versionCode = (project.findProperty("booth.versionCode") as String?)?.toInt() ?: 17
        versionName = (project.findProperty("booth.versionName") as String?) ?: "1.16"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Shrink the debug APK too (icon library is huge); keep names for readable stack traces.
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true // Robolectric UI tests
        // Robolectric opens ParcelFileDescriptors (the folder export test writes through a documents provider)
        unitTests.all { it.jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED"); it.maxHeapSize = "3g" }
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(bom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    // UI tests on the JVM: the real app, driven by touch, with screenshots (see UiTest)
    testImplementation(bom)
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}

// -Dbooth.keep=DIR keeps sample exports from the unit tests (for checks with xmllint / REAPER)
tasks.withType<Test>().configureEach {
    for (k in listOf("booth.keep", "booth.shots", "booth.btsim", "booth.btsim.figure", "booth.capcal", "booth.btmeasure", "booth.btmeasure.take", "booth.btfix", "booth.btfix.out", "booth.btfix.demo")) System.getProperty(k)?.let { systemProperty(k, it) }
}
