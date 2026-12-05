package com.tasirin.httpdownloadmanager.util

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.Spinner
import com.tasirin.httpdownloadmanager.R

/** Pasang ArrayAdapter standar pada Spinner: item dialog sederhana + daftar
 *  dropdown. Satu pola untuk semua spinner (dialog & pengaturan).
 *  Layout item milik aplikasi (R.layout.spinner_item /
 *  spinner_dropdown_item), BUKAN android.R.layout.simple_spinner_*:
 *  layout framework mewarisi warna teks dari style perangkat sehingga
 *  di sebagian perangkat (STB Android 6) teks dropdown tampil putih di
 *  atas latar popup terang dan tidak terbaca; layout aplikasi mengunci
 *  teks ke warna text_primary tema. */
fun setupSpinner(
    context: Context,
    spinner: Spinner,
    options: List<String>
): ArrayAdapter<String> {
    val adapter = ArrayAdapter(context, R.layout.spinner_item, options)
    adapter.setDropDownViewResource(R.layout.spinner_dropdown_item)
    spinner.adapter = adapter
    return adapter
}
