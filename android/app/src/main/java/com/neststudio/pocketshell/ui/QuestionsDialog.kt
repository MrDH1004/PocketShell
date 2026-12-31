package com.neststudio.pocketshell.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.Question
import com.neststudio.pocketshell.core.QuestionRow
import com.neststudio.pocketshell.core.Questions
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What [QuestionsDialog] shows: the questions, or why there are none ([retry] = a tap asks again). */
sealed interface QuestionsResult {
    data class Found(val questions: List<Question>) : QuestionsResult
    data class Problem(val text: String, val retry: Boolean = false) : QuestionsResult
}

/**
 * 내 질문: everything asked in one conversation, newest first, over the screen it belongs to (a coding session or a 챗;
 * each hands in only its own). Tap = [open] that place in the conversation; ⋮ or a long press = whole text, copy,
 * 다시 입력 ([reuse]: into the message box, never sent).
 */
class QuestionsDialog(
    private val activity: AppCompatActivity,
    private val load: suspend (progress: (Int) -> Unit) -> QuestionsResult,
    private val open: (Question) -> Unit,
    private val reuse: (Question) -> Unit,
    private val openLink: OnLink,
    query: String = "",
) {
    private val dialog = Dialog(activity, R.style.Theme_Pkshell)
    private val toolbar: MaterialToolbar
    private val search: EditText
    private val status: TextView
    private val list: RecyclerView
    private val adapter = Adapter()
    private val zone = ZoneId.systemDefault()
    private var all: List<Question>? = null
    private var rows: List<QuestionRow> = emptyList()
    private var job: Job? = null
    /** Dialogs over the list (menu, whole text): closed with it. */
    private var over: AlertDialog? = null

    val showing: Boolean get() = dialog.isShowing
    val query: String get() = search.text.toString()

    init {
        val root = LayoutInflater.from(dialog.context).inflate(R.layout.dialog_questions, null)
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        }
        root.applySystemInsets(includeIme = true)
        toolbar = root.findViewById(R.id.questionsToolbar)
        search = root.findViewById(R.id.questionsSearch)
        status = root.findViewById(R.id.questionsStatus)
        list = root.findViewById(R.id.questionsList)
        toolbar.setTitle(R.string.questions_title)
        toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        toolbar.setNavigationContentDescription(R.string.back)
        toolbar.setNavigationOnClickListener { dismiss() }
        list.layoutManager = LinearLayoutManager(dialog.context)
        list.adapter = adapter
        search.setText(query)
        search.visibility = View.GONE
        search.doAfterTextChanged { render(toTop = true) }
        dialog.setOnDismissListener {
            job?.cancel()
            over?.dismiss()
        }
    }

    fun show() {
        // A keyboard left open for the message box would come back over the question gone to.
        (activity.currentFocus as? EditText)?.let {
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
        dialog.show()
        reload()
    }

    fun dismiss() = dialog.dismiss()

    private fun reload() {
        job?.cancel()
        say(activity.getString(R.string.questions_loading))
        job = activity.lifecycleScope.launch {
            val result = load { percent -> say(activity.getString(R.string.questions_loading_percent, percent)) }
            when (result) {
                is QuestionsResult.Problem -> say(result.text, result.retry)
                is QuestionsResult.Found -> {
                    all = result.questions
                    search.visibility = if (result.questions.isEmpty()) View.GONE else View.VISIBLE
                    render(toTop = true)
                }
            }
        }
    }

    private fun say(text: String, retry: Boolean = false) {
        status.text = text
        status.visibility = View.VISIBLE
        status.setOnClickListener(if (retry) View.OnClickListener { reload() } else null)
        status.isClickable = retry
    }

    private fun render(toTop: Boolean) {
        val questions = all ?: return
        rows = Questions.rows(questions, query, zone)
        val found = rows.count { it is QuestionRow.Item }
        toolbar.subtitle = when {
            questions.isEmpty() -> null
            query.isBlank() -> activity.getString(R.string.questions_count, questions.size)
            else -> activity.getString(R.string.questions_found, found, questions.size)
        }
        when {
            questions.isEmpty() -> say(activity.getString(R.string.questions_empty))
            found == 0 -> say(activity.getString(R.string.questions_no_match))
            else -> status.visibility = View.GONE
        }
        adapter.notifyDataSetChanged()
        if (toTop) list.scrollToPosition(0)
    }

    private fun pick(q: Question) {
        if (q.earlier) return whole(q)
        dismiss()
        open(q)
    }

    private fun again(q: Question) {
        if (Questions.again(q).isEmpty()) return toast(R.string.questions_no_text)
        dismiss()
        reuse(q)
        if (q.images + q.files > 0) toast(R.string.questions_without_files)
    }

    private fun menu(q: Question) {
        val actions = listOfNotNull(
            if (q.earlier) null else R.string.questions_go to { pick(q) },
            R.string.questions_whole to { whole(q) },
            R.string.aichat_copy_question to { copy(q) },
            R.string.questions_again to { again(q) },
        )
        over = AlertDialog.Builder(activity)
            .setItems(actions.map { activity.getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    /** The whole question, selectable. */
    private fun whole(q: Question) {
        val d = activity.resources.displayMetrics.density
        val text = TextView(activity).apply {
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.BODY_SP)
            setLineSpacing(0f, ChatRenderer.LINE_SPACING)
            setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
            setTextIsSelectable(true)
            WebLinks.touch(this, { link, ask -> if (!ask) { over?.dismiss(); dismiss() }; openLink(link, ask) })
            this.text = WebLinks.mark(context, q.text.ifBlank { activity.getString(R.string.questions_only_files) })
        }
        val b = AlertDialog.Builder(activity)
            .setTitle(listOfNotNull(Questions.at(q.time, zone)?.let { Questions.dayLabel(it.toLocalDate(), LocalDate.now(zone)) + " " + TIME.format(it) }, files(q)).joinToString(" · ").ifEmpty { activity.getString(R.string.questions_title) })
            .setView(NestedScrollView(activity).apply { addView(text) })
            .setNegativeButton(R.string.aichat_copy_question) { _, _ -> copy(q) }
            .setNeutralButton(R.string.questions_again) { _, _ -> again(q) }
        if (q.earlier) b.setPositiveButton(R.string.close, null)
        else b.setPositiveButton(R.string.questions_go) { _, _ -> pick(q) }
        over = b.show()
    }

    private fun files(q: Question): String? = when {
        q.images > 0 -> activity.getString(R.string.questions_images, q.images)
        q.files > 0 -> activity.getString(R.string.questions_files, q.files)
        else -> null
    }

    private fun copy(q: Question) {
        if (q.text.isBlank()) return toast(R.string.questions_no_text)
        activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("question", q.text))
        toast(R.string.chat_tool_copied)
    }

    private fun toast(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val info: TextView? = v.findViewById(R.id.questionInfo)
        val text: TextView? = v.findViewById(R.id.questionText)
        val more: View? = v.findViewById(R.id.questionMore)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is QuestionRow.Day) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            if (viewType == 1) return Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_question, parent, false))
            val d = parent.resources.displayMetrics.density
            return Holder(TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 13f
                setPadding((20 * d).toInt(), (16 * d).toInt(), (20 * d).toInt(), (4 * d).toInt())
                androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
            })
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            when (val row = rows[position]) {
                is QuestionRow.Day -> (h.itemView as TextView).text = Questions.dayLabel(row.date, LocalDate.now(zone))
                is QuestionRow.Item -> {
                    val q = row.q
                    val info = listOfNotNull(row.at?.let(TIME::format), files(q), if (q.earlier) activity.getString(R.string.questions_earlier) else null)
                    h.info?.text = info.joinToString(" · ")
                    h.info?.visibility = if (info.isEmpty()) View.GONE else View.VISIBLE
                    val shown = Questions.preview(q.text, query).ifEmpty { activity.getString(R.string.questions_only_files) }
                    h.text?.text = SpannableString(shown).apply {
                        val mark = ContextCompat.getColor(activity, R.color.accent_container)
                        for (r in Questions.marks(shown, query)) setSpan(BackgroundColorSpan(mark), r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    h.itemView.setOnClickListener { pick(q) }
                    h.itemView.setOnLongClickListener { menu(q); true }
                    h.more?.setOnClickListener { menu(q) }
                }
            }
        }
    }

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}

/** Puts row [at] at the top, and keeps it there while a closing keyboard still changes the height of the list. */
fun RecyclerView.showAtTop(at: Int) {
    val lm = layoutManager as LinearLayoutManager
    val gap = (8 * resources.displayMetrics.density).toInt()
    lm.scrollToPositionWithOffset(at, gap)
    val hold = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (bottom - top != oldBottom - oldTop) post { lm.scrollToPositionWithOffset(at, gap) }
    }
    addOnLayoutChangeListener(hold)
    postDelayed({ removeOnLayoutChangeListener(hold) }, 800)
}

/** Lights up the row of a message for a moment after going to it. [bind] is called whenever a row is bound. */
class QuestionFlash {
    private var id: String? = null
    private var until = 0L

    fun start(messageId: String) {
        id = messageId
        until = android.os.SystemClock.uptimeMillis() + MS
    }

    fun bind(row: View, messageId: String) {
        (row.getTag(R.id.questionInfo) as? android.animation.Animator)?.cancel()
        row.setTag(R.id.questionInfo, null)
        row.foreground = null
        val left = until - android.os.SystemClock.uptimeMillis()
        if (messageId != id || left <= 0) return
        val tint = android.graphics.drawable.ColorDrawable(ContextCompat.getColor(row.context, R.color.accent))
        tint.alpha = (ALPHA * left / MS).toInt()
        row.foreground = tint
        row.setTag(R.id.questionInfo, android.animation.ValueAnimator.ofInt(tint.alpha, 0).apply {
            duration = left
            addUpdateListener { tint.alpha = it.animatedValue as Int }
            start()
        })
    }

    private companion object {
        const val MS = 2500L
        const val ALPHA = 110
    }
}
