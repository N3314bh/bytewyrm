package app.libraryproxyreader.ui

import android.content.Context
import app.libraryproxyreader.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Asks before removing one book from reading history (Home and History screens). */
fun Context.confirmRemoveFromHistory(title: String, onConfirm: () -> Unit) {
    MaterialAlertDialogBuilder(this)
        .setMessage(getString(R.string.confirm_remove_from_history, title))
        .setPositiveButton(R.string.delete) { _, _ -> onConfirm() }
        .setNegativeButton(R.string.cancel, null)
        .show()
}
