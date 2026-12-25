package com.tasirin.httpdownloadmanager.util

import android.graphics.Color
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Android 15+ (aplikasi bertarget API 35+, termasuk targetSdk 36) memaksa edge-to-edge: konten digambar di bawah
 *  status/navigation bar. Panggil setelah setContentView dengan root view;
 *  padding root otomatis menyesuaikan insets system bar (aman Android 6+). */
fun ComponentActivity.applyEdgeToEdge(root: View, darkBars: Boolean = false) {
    // Semua layar kini bertema terang (keputusan owner 2026-11-08,
    // mencabut tema gelap 2026-10-30): default ikon status/nav bar GELAP
    // agar terlihat di atas latar terang. darkBars = true hanya bila ada
    // layar berlatar gelap lagi suatu hari (issue #1127).
    val barStyle = if (darkBars) {
        SystemBarStyle.dark(Color.TRANSPARENT)
    } else {
        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    }
    enableEdgeToEdge(
        statusBarStyle = barStyle,
        navigationBarStyle = barStyle
    )
    // Padding XML root keempat sisi dipertahankan dan insets
    // display-cutout ikut dihitung (issue #2480, vertikal #2562):
    // konten tak lagi tertutup notch saat landscape atau kehilangan
    // padding desain — termasuk padding atas/bawah XML yang dulu
    // ditimpa murni insets.
    val baseLeft = root.paddingLeft
    val baseTop = root.paddingTop
    val baseRight = root.paddingRight
    val baseBottom = root.paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout()
        )
        v.setPadding(
            baseLeft + bars.left, baseTop + bars.top,
            baseRight + bars.right, baseBottom + bars.bottom
        )
        WindowInsetsCompat.CONSUMED
    }
}
