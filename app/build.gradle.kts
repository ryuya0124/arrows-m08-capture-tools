import java.security.KeyStore
import java.util.Properties

plugins {
    id("com.android.application")
}

// 署名設定ファイルの読み込み（環境変数またはユーザーホーム配下から取得）
val signingPropsPath =
    System.getenv("ARROWS_CAPTURE_SIGNING_PROPS")
        ?: "${System.getProperty("user.home")}/.android/keystores/arrows-m08-capture-tools-signing.properties"
val signingPropsFile = file(signingPropsPath)
val releaseSigningProps =
    Properties().apply {
        if (signingPropsFile.isFile) {
            signingPropsFile.inputStream().use { load(it) }
        }
    }

android {
    namespace = "net.ryuya_dev.arrowscapture"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "net.ryuya_dev.arrowscapture"
        minSdk = 35
        targetSdk = 36
        versionCode = 9
        versionName = "1.0.5"

        ndk {
            // M08 (MT6897) は 64bit arm64-v8a 専用のため不要 ABI を除外して APK を軽量化
            abiFilters += "arm64-v8a"
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("ja", "en")
    }

    signingConfigs {
        if (signingPropsFile.isFile) {
            create("release") {
                enableV2Signing = true
                enableV3Signing = true
                storeFile = file(releaseSigningProps.getProperty("storeFile"))
                storePassword = releaseSigningProps.getProperty("storePassword")
                keyAlias = releaseSigningProps.getProperty("keyAlias")
                // keytool が生成する PKCS12 では、拡張子が .jks でも鍵とストアのパスワードが共通になる。
                val format = KeyStore.getInstance(checkNotNull(storeFile), checkNotNull(storePassword).toCharArray()).type
                storeType = format
                keyPassword = if (format.equals("PKCS12", ignoreCase = true)) storePassword
                    else releaseSigningProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            vcsInfo { include = false }
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (signingPropsFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // APK 内非圧縮 STORED 配置によりホストプロセスから 3 段ロード可能にする
            useLegacyPackaging = false
        }
        resources {
            // ライセンス本文は Java リソースとは別に assets/legal/ に同梱する。
            excludes +=
                listOf(
                    "DebugProbesKt.bin",
                    "kotlin/**",
                    "META-INF/*.version",
                    "META-INF/androidx/**",
                    "META-INF/services/kotlinx.*",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/*.kotlin_module",
                )
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("io.github.libxposed:api:102.0.0")
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("dev.ryuya.xposedkit:xposed-runtime-kit:0.2.2")
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("com.google.android.material:material:1.14.0")
}

// 依存や原文だけが変わった場合も、配布対象とライセンス一覧を再照合する。
tasks.withType<Test>().configureEach {
    val releaseModules = configurations.named("releaseRuntimeClasspath")
        .flatMap { it.incoming.artifacts.resolvedArtifacts }
        .map { artifacts -> artifacts.map { it.id.componentIdentifier.displayName }.sorted().joinToString(",") }
    inputs.property("releaseModules", releaseModules)
    inputs.dir("src/main/assets/legal")
    inputs.file(rootProject.file("LICENSE"))
    doFirst { systemProperty("releaseModules", releaseModules.get()) }
}

// リリース用のコードでもローカル単体テストを実行できるようにする。
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}
