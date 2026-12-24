package com.tasirin.httpdownloadmanager.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContract

/**
 * Pemilih folder SAF yang hibahnya bisa disimpan persisten (issue
 * #2424): kontrak bawaan `ActivityResultContracts.OpenDocumentTree`
 * TIDAK memasang flag hibah apa pun pada intent-nya, sehingga
 * `takePersistableUriPermission` melempar SecurityException dan
 * hibah folder hilang begitu proses mati — persis sebab upload ke
 * SSD eksternal tetap gagal walau folder sudah dipilih ulang di
 * STB Android 6. Kontrak ini memasang flag baca/tulis/persisten/
 * prefix yang sama dengan intent manual launchExtraFolderPicker &
 * launchDocumentTree (yang selama ini hanya dipakai cek
 * resolveActivity, bukan yang benar-benar diluncurkan launcher).
 */
class OpenDocumentTreePersistable : ActivityResultContract<Uri?, Uri?>() {

    override fun createIntent(context: Context, input: Uri?): Intent {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        // EXTRA_INITIAL_URI baru ada di API 26 (pola volumeInitialUri).
        if (Build.VERSION.SDK_INT >= 26 && input != null) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)
        }
        return intent
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}
