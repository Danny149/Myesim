import com.android.build.api.dsl.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
}

configure<LibraryExtension> {
    namespace = "im.angry.openeuicc_deps"
    compileSdk = 37

    defaultConfig {
        minSdk = 28

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

dependencies {
    api(libs.androidx.core.ktx)
    api(libs.androidx.appcompat)
    api(libs.material)
    api(libs.androidx.constraintlayout)
    api(libs.androidx.preference)
    api(libs.androidx.lifecycle.runtime.ktx)
    api(libs.androidx.lifecycle.service)
    api(libs.androidx.swiperefreshlayout)
    api(libs.androidx.cardview)
    api(libs.androidx.viewpager2)
    api(libs.androidx.datastore.preferences)
    api(libs.zxing.android.embedded)
    api("com.github.MuntashirAkon:libadb-android:3.1.1")
    api("org.conscrypt:conscrypt-android:2.5.3")
    api("org.bouncycastle:bcprov-jdk15to18:1.81")
    api("org.bouncycastle:bcpkix-jdk15to18:1.81")
    api("org.bouncycastle:bcutil-jdk15to18:1.81")
    testImplementation(libs.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

