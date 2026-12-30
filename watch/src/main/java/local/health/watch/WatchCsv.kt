package local.health.watch

import android.content.Context
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.res.stringResource as label
import local.health.documents.LocalDocumentContract

internal object WatchCsv : LocalDocumentContract<Unit>() {
    override fun createIntent(context: Context,input: Unit)=systemIntent(context,"text/csv","observations.csv")

    // Resolve only the component and the provider. No file is created or opened.
    fun available(context: Context)=runCatching { createIntent(context,Unit) }.isSuccess
}

internal fun LazyListScope.csvOptions(available: Boolean, busy: Boolean, exportAction: ()->Unit) {
    if (!available) {
        item { Detail(label(R.string.csv_unavailable)) }
        if (BuildConfig.FLAVOR=="direct") item { Detail(label(R.string.csv_phone)) }
        return
    }
    item { Detail(label(R.string.csv)) }
    item { Action(label(R.string.csv_save),enabled=!busy) { if (!busy) exportAction() } }
}
