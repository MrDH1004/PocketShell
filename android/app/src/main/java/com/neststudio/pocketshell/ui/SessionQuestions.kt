package com.neststudio.pocketshell.ui

import android.content.Context
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ChatPage
import com.neststudio.pocketshell.core.QuestionPage
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.delay
import org.json.JSONException
import java.io.IOException

/** 내 질문 of a coding session: read by the PC from the AI CLI's own record. */
class SessionQuestions(private val context: Context, private val api: () -> ApiClient?, private val sessionId: () -> String) {
    /** The conversation the last answer was about: its question ids are places in that file only. */
    var transcript: String? = null
        private set

    suspend fun load(progress: (Int) -> Unit): QuestionsResult {
        val a = api() ?: return problem(R.string.questions_failed)
        try {
            while (true) {
                val page = a.questions(sessionId())
                if (!page.ok) return QuestionsResult.Problem(why(page))
                if (!page.more) {
                    transcript = page.transcript
                    return QuestionsResult.Found(page.questions)
                }
                progress(page.percent)
                delay(100)
            }
        } catch (e: ApiException) {
            // 404 without the host's "session not found": a PC from before this list.
            if (e.code == 404) return if (e.body.contains("session not found")) problem(R.string.chat_none) else problem(R.string.questions_old_host)
            return retry(ErrorText.of(context, R.string.questions_failed, e))
        } catch (e: IOException) {
            return retry(ErrorText.of(context, R.string.questions_failed, e))
        } catch (e: JSONException) {
            return problem(R.string.questions_old_host)
        }
    }

    private fun why(p: QuestionPage): String = when {
        p.status == ChatPage.STATUS_NONE -> context.getString(R.string.chat_none)
        p.reason == ChatPage.REASON_NO_CONVERSATION -> context.getString(R.string.questions_empty)
        p.reason?.startsWith(ChatPage.REASON_NOT_RECORDED) == true -> context.getString(R.string.chat_not_recorded)
        p.reason?.startsWith(QuestionPage.REASON_UNSUPPORTED) == true ->
            context.getString(R.string.questions_unsupported, p.agent.orEmpty().replaceFirstChar { it.uppercase() }.ifEmpty { "AI" })
        p.reason == QuestionPage.REASON_TWO_CODEX -> context.getString(R.string.questions_two_codex)
        else -> context.getString(R.string.questions_no_record)
    }

    private fun problem(text: Int) = QuestionsResult.Problem(context.getString(text))
    private fun retry(text: String) = QuestionsResult.Problem(context.getString(R.string.questions_retry, text), retry = true)
}
