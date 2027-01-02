plugins {
    // Update dependensi bertahap (aturan 12): toolchain aktif AGP 9.5.3
    // dan Gradle 9.9.3; angka pastinya di katalog versi dan wrapper.
    // AGP 9 memakai built-in Kotlin (KGP dibundel, tidak perlu deklarasi KGP).
    alias(libs.plugins.android.application) apply false
    // Tools audit Kotlin (issue #3076): versi di katalog, diterapkan
    // di modul app; job audit build.yml yang menjalankannya.
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.kover) apply false
}
