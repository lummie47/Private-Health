package local.health.phone

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import local.health.documents.LocalDocumentContract
import local.health.documents.PickerNotice
import local.health.documents.localPicker

/** Only fixed file names and types leave this process for the system picker. */
internal enum class DocumentRequest(val mime: String,val title: String?=null) {
    IMPORT("*/*"), MEASUREMENTS("text/csv","observations.csv"),
    CORRECTIONS("text/csv","manual_corrections.csv"), COMPARISON("text/csv","sleep_comparison.csv"),
    JOURNAL("application/json","journal.json"), BACKUP("application/octet-stream","PrivateHealth.phdb"),
    VERIFY("*/*"), RESTORE("*/*")
}

internal object SystemDocument : LocalDocumentContract<DocumentRequest>() {
    override fun createIntent(context: Context,input: DocumentRequest) =
        systemIntent(context,input.mime,input.title,if (input==DocumentRequest.IMPORT)
            arrayOf("text/csv","text/comma-separated-values","text/plain") else null)
}

@Composable
internal fun documentPicker(message: (String)->Unit, accept: (DocumentRequest,Uri)->Unit): (DocumentRequest)->Unit {
    val context=LocalContext.current.applicationContext
    return localPicker(SystemDocument,{ notice ->
        message(when(notice) {
            PickerNotice.STARTED -> ""
            PickerNotice.CANCELLED -> context.getString(R.string.file_cancelled)
            PickerNotice.REFUSED -> context.getString(R.string.file_refused)
            PickerNotice.PICKER_ERROR -> context.getString(R.string.file_picker_error)
        })
    },accept)
}
