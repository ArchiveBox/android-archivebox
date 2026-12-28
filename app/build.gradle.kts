import java.util.Properties

plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
val version = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }
val releaseStore = System.getenv("ANDROID_KEYSTORE_PATH")
android {
    namespace = "io.archivebox.app"
    // Compose 1.13 uses minor SDK APIs while the app still targets Android 37.
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "io.archivebox.app"
        minSdk = 28
        targetSdk = 37
        versionCode = (providers.gradleProperty("versionCode").orNull ?: System.getenv("VERSION_CODE") ?: version.getProperty("versionCode")).toInt()
        versionName = providers.gradleProperty("versionName").orNull ?: System.getenv("VERSION_NAME") ?: version.getProperty("versionName")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    if (releaseStore != null) {
        signingConfigs.create("release") {
            storeFile = file(releaseStore)
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("ANDROID_KEY_ALIAS")
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseStore != null) signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions { animationsDisabled = true }
    sourceSets.getByName("androidTest").assets.directories.add(rootProject.file("docs").path)
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
// An unsigned artifact is not an installable beta. Fail before release packaging.
tasks.matching { it.name == "validateSigningRelease" || it.name == "packageRelease" || it.name == "signReleaseBundle" }.configureEach {
    doFirst { check(releaseStore != null) { "Configure the four ANDROID_KEYSTORE_* / ANDROID_KEY_* environment variables for a signed release." } }
}
dependencies {
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jmdns:jmdns:3.6.5")
    implementation("org.java-websocket:Java-WebSocket:1.6.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.apache.commons:commons-compress:1.28.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-web:3.7.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}

val prepareUnkernel = tasks.register<Exec>("prepareUnkernel") {
    inputs.file(rootProject.file("scripts/prepare-unkernel.mjs"))
    outputs.dir(layout.buildDirectory.dir("unkernel/Unkernel"))
    workingDir(rootProject.projectDir)
    commandLine("node", "scripts/prepare-unkernel.mjs")
}
android.sourceSets.getByName("main").assets.directories.add("build/unkernel/Unkernel")
tasks.named("preBuild") { dependsOn(prepareUnkernel) }
