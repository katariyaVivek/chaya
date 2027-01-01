package com.chaya.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.chaya.app.ChayaApplication
import com.chaya.app.ai.AiResult
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlaylistMatch
import com.chaya.app.subtitles.SubtitlePipeline

/** [PlatformSheet] with the person's subtitle languages and AI service, which are the same wherever a link is looked up. */
@Composable
fun LinkSheet(
    state: LinkState,
    onDismiss: () -> Unit,
    onChoose: (PlatformChoice, SubtitlePipeline?) -> Unit,
    onSavePost: (List<Int>) -> Unit,
    onRetry: () -> Unit,
    onRetryWithSignIn: () -> Unit,
    onOpenWebpage: (String) -> Unit,
    onOpenAiModel: () -> Unit,
    watchPlaylist: PlaylistMatch? = null,
    onOpenPlaylist: ((PlaylistMatch) -> Unit)? = null,
) {
    val app = LocalContext.current.applicationContext as ChayaApplication
    val subtitlePrefs = app.subtitlePipelinePreferences
    val aiConfigured = remember(state) {
        val settings = app.aiKeys.settings
        settings.service() != null && !settings.model.isNullOrBlank() && app.aiKeys.endpoint(settings) is AiResult.Done
    }
    PlatformSheet(
        state = state,
        onDismiss = onDismiss,
        onChooseWithSubtitles = { choice, pipeline ->
            if (!choice.isAudioOnly) subtitlePrefs.recordTargetLanguage(pipeline?.targetLanguage)
            onChoose(choice, pipeline)
        },
        initialTargetLanguage = subtitlePrefs.lastTargetLanguage,
        quickLanguages = subtitlePrefs.quickLanguages(),
        aiConfigured = aiConfigured,
        onOpenAiModel = onOpenAiModel,
        onRetry = onRetry,
        onRetryWithSignIn = onRetryWithSignIn,
        onOpenWebpage = onOpenWebpage,
        onSavePost = onSavePost,
        watchPlaylist = watchPlaylist,
        onOpenPlaylist = onOpenPlaylist,
    )
}
