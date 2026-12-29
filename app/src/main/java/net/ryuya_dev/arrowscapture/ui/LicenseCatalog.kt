package net.ryuya_dev.arrowscapture.ui

import androidx.annotation.StringRes
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.R

internal data class LicenseEntry(
    @StringRes val name: Int,
    val module: String,
    val version: String?,
    val license: String = "Apache-2.0",
    val asset: String = "legal/APACHE-2.0.txt",
) {
    val coordinate: String get() = if (version == null) module else "$module:$version"
}

internal object LicenseCatalog {
    val entries = listOf(
        LicenseEntry(
            R.string.app_name, BuildConfig.APPLICATION_ID, BuildConfig.VERSION_NAME,
            "MIT", "legal/PROJECT-MIT.txt",
        ),
        LicenseEntry(
            R.string.license_dexkit, "org.luckypray:dexkit", "2.3.1",
            "LGPL-3.0-or-later / Apache-2.0", "legal/DEXKIT-2.3.1.txt",
        ),
        LicenseEntry(
            R.string.license_libcxx, "dev.rikka.ndk.thirdparty:cxx", "1.2.0",
            "Apache-2.0 WITH LLVM-exception", "legal/LIBCXX-1.2.0.txt",
        ),
        LicenseEntry(R.string.license_flatbuffers, "com.google.flatbuffers:flatbuffers-java", "23.5.26"),
        LicenseEntry(R.string.license_libxposed_service, "io.github.libxposed:service", "102.0.0"),
        LicenseEntry(R.string.license_libxposed_interface, "io.github.libxposed:interface", "102.0.0"),
        // 本アプリとは著作権表記が異なるため、v0.2.2 の LICENSE を個別に収録する。
        LicenseEntry(
            R.string.license_xposed_runtime_kit, "dev.ryuya.xposedkit:xposed-runtime-kit", "0.2.2",
            "MIT", "legal/XPOSED-RUNTIME-KIT-0.2.2.txt",
        ),
        LicenseEntry(R.string.license_material, "com.google.android.material:material", "1.14.0"),
        LicenseEntry(R.string.license_androidx, "androidx.*", null),
        LicenseEntry(
            R.string.license_kotlin, "org.jetbrains.kotlin:kotlin-stdlib", "2.5.0",
            "Apache-2.0 / BSD-3-Clause / Boost-1.0", "legal/KOTLIN-2.5.0.txt",
        ),
        LicenseEntry(R.string.license_kotlin_jdk7, "org.jetbrains.kotlin:kotlin-stdlib-jdk7", "1.8.22"),
        LicenseEntry(R.string.license_kotlin_jdk8, "org.jetbrains.kotlin:kotlin-stdlib-jdk8", "1.8.22"),
        LicenseEntry(R.string.license_coroutines_android, "org.jetbrains.kotlinx:kotlinx-coroutines-android", "1.6.4"),
        LicenseEntry(R.string.license_coroutines_core, "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm", "1.6.4"),
        LicenseEntry(R.string.license_jetbrains_annotations, "org.jetbrains:annotations", "13.0"),
        LicenseEntry(R.string.license_jspecify, "org.jspecify:jspecify", "1.0.0"),
        LicenseEntry(R.string.license_error_prone, "com.google.errorprone:error_prone_annotations", "2.15.0"),
        LicenseEntry(R.string.license_listenable_future, "com.google.guava:listenablefuture", "1.0"),
    )
}
