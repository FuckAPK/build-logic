import com.android.build.api.dsl.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

/**
 * Shared configuration for FuckAPK *library* modules (currently `:ui`).
 *
 * Defaults: compileSdk 37, minSdk 24, Java 21 / Kotlin jvmTarget 21, consumer proguard rules
 * from `consumer-rules.pro`, and a non-minified release variant (libraries are shrunk by the
 * consuming app).
 */
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val localConsumerRules = file("consumer-rules.pro")
val localProguardRules = file("proguard-rules.pro")

extensions.configure<LibraryExtension> {
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }

    defaultConfig {
        minSdk = 24
        if (localConsumerRules.isFile) {
            consumerProguardFiles(localConsumerRules)
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (localProguardRules.isFile) {
                proguardFiles(localProguardRules)
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

extensions.configure<KotlinAndroidProjectExtension> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}
