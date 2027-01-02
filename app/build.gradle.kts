import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)  // AGP 9: built-in Kotlin (KGP dibundel)
    id("jacoco")                            // laporan cakupan unit test (toolVersion default Gradle)
    // Tools audit Kotlin (issue #3076, meniru streamt): temuan lama di
    // baseline ter-commit, temuan baru menggagalkan job audit build.yml.
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

detekt {
    buildUponDefaultConfig.set(true)
    allRules.set(false)
    parallel.set(true)
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    baseline.set(file("$rootDir/config/detekt/baseline.xml"))
}

ktlint {
    // Versi ktlint dipin eksplisit: default plugin bisa berubah antar
    // rilis patch-nya. 2.0.0 = rilis ktlint terbaru (7 Des 2026).
    version.set("2.0.0")
    android.set(true)
    baseline.set(file("$rootDir/config/ktlint/baseline.xml"))
}

// Gerbang coverage Kover (issue #3076): melengkapi JaCoCo yang sudah
// ada (ambang LINE 15% di bawah). Batas konservatif supaya penurunan
// besar tertangkap; angka pastinya disetel dari laporan CI pertama.
kover {
    reports {
        verify {
            rule {
                minBound(25)
            }
        }
    }
}

android {
    namespace = "com.tasirin.httpdownloadmanager"
    // compileSdk 37 / targetSdk 36: compileSdk 37 disyaratkan androidx.core
    // 1.19.1 (PR #116, keputusan owner 2026-10-28); targetSdk tetap 36.
    // Perilaku runtime baru aktif saat targetSdk naik — lihat AGENTS.md.
    compileSdk = 37

    defaultConfig {
        applicationId = "com.tasirin.httpdownloadmanager"
        minSdk = 23
        // targetSdk 36: Android 6 (minSdk 23) tetap didukung penuh; minSdk
        // naik 21 -> 23 atas keputusan owner 2026-10-28 (syarat appcompat 1.8).
        // Android 6–10: WRITE_EXTERNAL_STORAGE + legacy storage bekerja penuh.
        // Android 11+: MANAGE_EXTERNAL_STORAGE ("Akses semua file").
        // targetSdk 35+: boot-start download lewat JobScheduler (BootResumeJobService)
        // karena dataSync FGS dilarang start dari BOOT_COMPLETED; edge-to-edge
        // ditangani applyEdgeToEdge di 4 aktivitas; predictive back default aktif
        // (tidak ada onBackPressed custom, pakai OnBackPressedDispatcher AndroidX).
        targetSdk = 36
        // Nilai dasar build lokal; CI mengoper -PverName/-PverCode per build
        // (name 1.<run/1000>.<run%1000> skema rollover, code 100000 + run).
        versionCode = (findProperty("verCode") as String?)?.toIntOrNull() ?: 1
        versionName = (findProperty("verName") as String?) ?: "1.0"
    }

    // UI memakai Inggris (default values/); locale library lain (ar, de, fr,
    // es, ...) dibuang dari resources.arsc — hemat ukuran.
    androidResources {
        localeFilters += listOf("en")
    }

    signingConfigs {
        create("release") {
            val storeFileProp = project.findProperty("storeFile") as String?
            val storePasswordProp = project.findProperty("storePassword") as String?
            val keyAliasProp = project.findProperty("keyAlias") as String?
            val keyPasswordProp = project.findProperty("keyPassword") as String?
            if (!storeFileProp.isNullOrBlank() && !storePasswordProp.isNullOrBlank() &&
                !keyAliasProp.isNullOrBlank() && !keyPasswordProp.isNullOrBlank()
            ) {
                storeFile = rootProject.file(storeFileProp)  // workflow meneruskan path absolut /tmp/keystore.jks; path absolut dipertahankan
                storePassword = storePasswordProp
                keyAlias = keyAliasProp
                keyPassword = keyPasswordProp
            }
        }
    }

    buildTypes {
        debug {
            // (issue #1730) APK debug yang diunggah sebagai artifact PR
            // harus TIDAK debuggable: debuggable=true mengizinkan
            // inspeksi data aplikasi via run-as/JDWP pada perangkat
            // yang memasangnya — terbukti dari APK artifact PR run
            // 46292084197 (android:debuggable = true di <application>).
            // Properti `-PciNonDebuggable` hanya disetel langkah build
            // PR di CI; tanpa properti itu debug tetap debuggable
            // seperti biasa (debugging lokal di Android Studio tak
            // terganggu).
            isDebuggable =
                (project.findProperty("ciNonDebuggable") as String?)?.toBoolean() != true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val signing = signingConfigs.getByName("release")
            val storeFile = signing.storeFile
            if (storeFile != null && storeFile.exists()) {
                signingConfig = signing
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Kotlin 2.4 me-resolve forEach ke default method Java (Iterable#forEach, API 24).
        // Desugaring membuatnya aman di minSdk 23 (Android 6+) tanpa mengubah kode.
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/**",
            // Metadata developer/reflection ini tidak dibaca saat runtime APK.
            "**/*.kotlin_builtins",
            "DebugProbesKt.bin"
        )
    }

    lint {
        // Pengaman kompatibilitas API 23 (minSdk): kegagalan lint (mis. NewApi) menggagalkan build.
        abortOnError = true
        // Laporan TEKS lint dipaksa ke path yang diunggah workflow
        // (issue #429): tanpa ini lokasi laporan teks bergantung versi
        // AGP (di AGP 8 ia tidak berada di build/reports melainkan di
        // intermediates), sehingga langkah upload bisa menunjuk berkas
        // yang tidak pernah dibuat dan kegagalan lint kehilangan
        // diagnostiknya secara diam-diam.
        textReport = true
        textOutput = file("build/reports/lint-results-debug.txt")
        // Laporan lint selalu dibuat otomatis; warning tampil sebagai annotation CI.
        // Sengaja dinonaktifkan:
        // - OldTargetApi: targetSdk 36 sengaja (naik 37 menyusul setelah uji manual
        //   Android 16 sesuai peta jalan AGENTS.md), bukan bug.
        // GradleDependency SENGAJA diaktifkan lagi (issue #1728): dulu
        // dimatikan karena "update dikelola Dependabot", tapi Dependabot
        // mingguan (maks 5 PR Gradle terbuka) bisa tertunda/penuh,
        // sehingga dependensi usang menua tanpa sinyal apa pun. Sebagai
        // warning lint (bukan error) ia kini tampil sebagai annotation
        // CI tanpa menggagalkan build (`abortOnError` hanya untuk
        // error) — Dependabot tetap yang memperbarui versinya.
        disable += setOf("OldTargetApi")
    }
}

kotlin {
    // DSL baru (KGP 2.x): menggantikan kotlinOptions yang dihapus di Kotlin 2.4+.
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.nanohttpd)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.kotlinx.coroutines.android)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    testImplementation(libs.junit)
    // org.json asli untuk unit test JVM (android.jar hanya stub). Test-only:
    // tidak ikut ke APK.
    testImplementation(libs.org.json)
}

// --- JaCoCo coverage (unit test JVM) ---
// Ekstensi jacoco (plugin Gradle) menempel di semua task Test; exec data
// ditulis ke build/jacoco/testDebugUnitTest.exec. (AGP 9 tidak lagi
// mendukung blok testOptions.unitTests.all { jacoco { ... } }.)
tasks.withType<Test>().configureEach {
    extensions.configure<JacocoTaskExtension>("jacoco") {
        isIncludeNoLocationClasses = true
        // Hindari ClassNotFoundException di agent saat JDK memuat kelas hidden
        // (GeneratedSerializationConstructorAccessor) pada Java 17+.
        excludes = (excludes ?: emptyList()) + "jdk.internal.*"
    }
}

val jacocoExecData = layout.buildDirectory.file("jacoco/testDebugUnitTest.exec")
// AGP 9 (built-in Kotlin): kelas ada di built_in_kotlinc + javac, bukan
// tmp/kotlin-classes seperti AGP 8 + KGP.
val jacocoClassDirs = files(
    layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
    layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")
)

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    group = "verification"
    description = "Laporan cakupan unit test (JaCoCo)."
    reports {
        xml.required.set(true)
        html.required.set(false)
        csv.required.set(false)
    }
    classDirectories.setFrom(jacocoClassDirs)
    executionData.setFrom(jacocoExecData)
    sourceDirectories.setFrom(files("src/main/java"))
}

tasks.register<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn("testDebugUnitTest")
    group = "verification"
    description = "Gagalkan build bila cakupan garis di bawah ambang (lihat CI)."
    executionData.setFrom(jacocoExecData)
    classDirectories.setFrom(jacocoClassDirs)
    sourceDirectories.setFrom(files("src/main/java"))
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                // Naik bertahap seiring tambah test (issue #1727): 8,5% ->
                // 15%. Cakupan LINE aktual 17,9% (2957/16521) di CI run
                // 47307810981, head 17777cb2, 4 Des 2026 — ambang 15%
                // menyisakan margin ~3 poin untuk fluktuasi PR normal,
                // tapi menggagalkan regresi besar (hapus separuh test
                // akan menjatuhkan cakupan jauh di bawah 15%).
                minimum = "0.15".toBigDecimal()
            }
        }
    }
}
