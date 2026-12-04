plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "top.g2022cyk.gnssscreen"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "top.g2022cyk.gnssscreen"
        minSdk = 31
        targetSdk = 37
        versionCode = 37
        versionName = "1.35"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // AGP 9 起用 optimization.enable 开 R8（取代旧的 isMinifyEnabled）。
            // packageScope 默认只覆盖部分三方包，放开到 ** 才会连自己的代码一起裁剪+混淆。
            optimization {
                enable = true
                packageScope = setOf("**")
            }
            // 资源收缩：删掉代码里没引用的 string/layout/drawable
            isShrinkResources = true
            // 只吃工程自己的规则文件；默认的 proguard-android-optimize.txt 会保留
            // SourceFile/LineNumberTable，与"彻底混淆"的目标冲突，所以不引它。
            proguardFiles("proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}