plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val upstream = rootProject.file("vendor/truesample")
check(upstream.resolve("usbaudio/src/main/cpp/CMakeLists.txt").isFile) {
    "Initialize the pinned USB driver: git submodule update --init vendor/truesample"
}
android {
    namespace = "com.truesample.usbaudio"
    compileSdk = 34
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake { arguments += "-DANDROID_STL=c++_static" }
        }
    }
    sourceSets {
        getByName("main").java.srcDir(upstream.resolve("usbaudio/src/main/java"))
    }
    externalNativeBuild {
        cmake {
            path = upstream.resolve("usbaudio/src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
