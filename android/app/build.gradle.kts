plugins {
    id("com.android.application")
}

android {
    namespace = "com.noein360.abcounter"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.noein360.abcounter"
        minSdk = 28
        targetSdk = 36
        versionCode = 2
        versionName = "1.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.health.connect:connect-client:1.1.0")
}

// Web アプリの画面（リポジトリ直下の index.html など）を、ビルドのたびにアプリの中へコピーする
val copyWeb by tasks.registering(Copy::class) {
    from(rootProject.file("../index.html"), rootProject.file("../icon.svg"))
    into(layout.projectDirectory.dir("src/main/assets"))
}
tasks.named("preBuild") { dependsOn(copyWeb) }
