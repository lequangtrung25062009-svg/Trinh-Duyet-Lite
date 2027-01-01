plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val rust = rootProject.file("core")
val jni = layout.buildDirectory.dir("rust/jni").get().asFile
val gen = layout.buildDirectory.dir("rust/kotlin").get().asFile
android {
    namespace = "app.br"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.br"; minSdk = 26; targetSdk = 35
        versionCode = 1; versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    sourceSets["main"].jniLibs.srcDir(jni)
    sourceSets["main"].java.srcDir(gen)
}
val cargoBuild by tasks.registering(Exec::class) {
    workingDir = rust
    commandLine("cargo", "ndk", "-t", "arm64-v8a", "--platform", "26", "-o", jni.path, "build", "--release")
}
val bindgen by tasks.registering(Exec::class) {
    dependsOn(cargoBuild); workingDir = rust
    commandLine("cargo", "run", "--bin", "uniffi-bindgen", "--", "generate", "--library",
        "target/aarch64-linux-android/release/libbrowser_core.so", "--language", "kotlin", "--no-format", "--out-dir", gen.path)
}
tasks.named("preBuild") { dependsOn(bindgen) }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("net.java.dev.jna:jna:5.15.0@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
