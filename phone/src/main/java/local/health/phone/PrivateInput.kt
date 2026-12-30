package local.health.phone

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest

/** Apply only to the editor owned by this field. Android IME flags are requests, not isolation. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun privateRequest(original: PlatformTextInputMethodRequest) =
    PlatformTextInputMethodRequest { editor ->
        // Compose initializes EditorInfo on every input/restart, so decorate it afterwards.
        original.createInputConnection(editor).also {
            editor.imeOptions = editor.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                EditorInfo.IME_FLAG_NO_FULLSCREEN
            if ((editor.inputType and InputType.TYPE_MASK_CLASS)==InputType.TYPE_CLASS_TEXT) {
                editor.inputType = (editor.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT.inv()) or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
        }
    }

@OptIn(ExperimentalComposeUiApi::class)
private val privateEditor = PlatformTextInputInterceptor { request, session ->
    session.startInputMethod(privateRequest(request))
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PrivateInput(content: @Composable ()->Unit) {
    InterceptPlatformTextInput(privateEditor,content)
}
