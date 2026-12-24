package cl.smfi.demo

import android.content.Context
import cl.smfi.AppContainer
import cl.smfi.data.repository.LocalSession
import cl.smfi.ui.InspectionFormState

internal object DemoData {
    const val available = false

    fun fill(form: InspectionFormState): InspectionFormState = form

    @Suppress("UNUSED_PARAMETER")
    suspend fun seed(context: Context, container: AppContainer, session: LocalSession, online: Boolean): String = ""
}
