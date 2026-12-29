package com.neststudio.pocketshell.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.core.Outbox
import com.neststudio.pocketshell.core.OutboxItem
import com.neststudio.pocketshell.core.OutboxRules
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import java.io.IOException
import java.util.UUID

/**
 * The outgoing message queue ([Outbox]), saved in app preferences after every change so it survives a restart, and
 * sent from an app-wide scope (leaving a screen does not cut a send in half). One sender at a time.
 */
object OutboxStore {
    private const val TAG = "Outbox"
    private const val PREFS = "outbox"
    private const val KEY = "items"

    private val lock = Any()
    private var outbox: Outbox? = null
    private val sending = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()

    private fun loaded(context: Context): Outbox {
        outbox?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val o = Outbox.parse(prefs.getString(KEY, null))
        val now = System.currentTimeMillis()
        if (o.recover(now) > 0) Log.w(TAG, "sends cut off by a restart marked failed")
        o.prune(now)
        outbox = o
        return o
    }

    private fun <T> change(context: Context, block: (Outbox) -> T): T {
        val r: T
        synchronized(lock) {
            val o = loaded(context)
            r = block(o)
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, o.toJson()).commit()
        }
        main.post { listeners.toList().forEach { it() } }
        return r
    }

    fun items(context: Context, pcId: String): List<OutboxItem> = synchronized(lock) { loaded(context).forPc(pcId) }

    /** Called on the main thread whenever the queue changes (a list on screen refreshes). */
    fun addListener(l: () -> Unit) { listeners += l }

    fun removeListener(l: () -> Unit) { listeners -= l }

    /** Queues [text] for [session] on [pcId]; it is sent by [flush] once the PC answers and the session still runs. */
    fun enqueue(context: Context, pcId: String, session: SessionInfo, text: String, enter: Boolean, source: String): OutboxItem =
        change(context) {
            it.prune(System.currentTimeMillis())
            it.add(
                OutboxItem(
                    UUID.randomUUID().toString(), pcId, session.id, session.createdAt, session.displayTitle,
                    text, enter, source, System.currentTimeMillis(),
                ),
            )
        }

    /** Queues a question for the general chat [chatId] (챗); sent like the rest, in order, once the PC answers. */
    fun enqueueChat(context: Context, pcId: String, chatId: String, title: String, text: String): OutboxItem =
        change(context) {
            it.prune(System.currentTimeMillis())
            it.add(
                OutboxItem(
                    UUID.randomUUID().toString(), pcId, chatId, "", title, text, false,
                    com.neststudio.pocketshell.core.AiChatView.SOURCE, System.currentTimeMillis(),
                ),
            )
        }

    fun remove(context: Context, id: String): Boolean = change(context) { it.remove(id) }

    fun clearSent(context: Context, pcId: String): Int = change(context) { it.clearSent(pcId) }

    /** Starts sending what waits for [pcId] (reconnected, screen opened); returns at once. */
    fun flushLater(context: Context, pcId: String) {
        val app = context.applicationContext
        if (items(app, pcId).none { it.state == com.neststudio.pocketshell.core.OutboxState.PENDING }) return
        scope.launch { flush(app, pcId) }
    }

    /**
     * Sends the waiting messages of [pcId] in the order they were typed. Each goes only after the PC confirms the session
     * is the same one and still running; a session that ended fails its messages. Stops (keeping the rest waiting) as
     * soon as the PC cannot be reached.
     */
    private suspend fun flush(context: Context, pcId: String) = sending.withLock {
        val app = context.applicationContext as PkshellApp
        val pairing = app.store.get(pcId) ?: return@withLock
        val api = app.apiFor(pairing)
        while (true) {
            val item = synchronized(lock) { loaded(app).next(pcId) } ?: break
            if (item.source == com.neststudio.pocketshell.core.AiChatView.SOURCE) {
                if (!sendChat(app, api, item)) break
                continue
            }
            val snapshot: SessionInfo? = try {
                api.session(item.sessionId)
            } catch (e: ApiException) {
                if (e.code != 404) break // 401 and the like: leave the queue alone
                null
            } catch (e: IOException) {
                break // still offline
            } catch (e: JSONException) {
                break
            }
            val now = System.currentTimeMillis()
            when (OutboxRules.check(item, snapshot)) {
                OutboxRules.Verdict.ENDED -> { change(app) { it.failSession(pcId, item.sessionId, OutboxRules.ENDED_TEXT, now) }; continue }
                OutboxRules.Verdict.OTHER_SESSION -> { change(app) { it.failSession(pcId, item.sessionId, OutboxRules.OTHER_TEXT, now) }; continue }
                OutboxRules.Verdict.SEND -> Unit
            }
            if (!change(app) { it.begin(item.id) }) continue // cancelled meanwhile
            try {
                api.sendInput(item.sessionId, item.text, item.enter)
                change(app) { it.sent(item.id, System.currentTimeMillis()) }
            } catch (e: ApiException) {
                change(app) {
                    if (e.code == 404) {
                        it.failed(item.id, OutboxRules.ENDED_TEXT, System.currentTimeMillis())
                        it.failSession(pcId, item.sessionId, OutboxRules.ENDED_TEXT, System.currentTimeMillis())
                    } else {
                        it.failed(item.id, e.message ?: "HTTP ${e.code}", System.currentTimeMillis())
                    }
                }
            } catch (e: IOException) {
                if (OutboxRules.undelivered(e)) {
                    change(app) { it.notDelivered(item.id) }
                    break
                }
                // Cut off after connecting: it may have arrived. Not sent again on its own.
                change(app) { it.failed(item.id, "PC에 도착했는지 알 수 없음: ${e.message ?: e.javaClass.simpleName}", System.currentTimeMillis()) }
            }
        }
    }

    /** A queued 챗 question; false = stop flushing for now (offline, or the chat is still answering). */
    private suspend fun sendChat(app: Context, api: com.neststudio.pocketshell.net.ApiClient, item: OutboxItem): Boolean {
        if (!change(app) { it.begin(item.id) }) return true // cancelled meanwhile
        return try {
            api.sendAiChat(item.sessionId, item.text, emptyList())
            change(app) { it.sent(item.id, System.currentTimeMillis()) }
            true
        } catch (e: ApiException) {
            if (e.code == 409) {
                change(app) { it.notDelivered(item.id) } // an answer is being written: try again later
                false
            } else {
                change(app) { it.failed(item.id, if (e.code == 404) "챗이 없어 보내지 않음" else e.message ?: "HTTP ${e.code}", System.currentTimeMillis()) }
                true
            }
        } catch (e: IOException) {
            if (OutboxRules.undelivered(e)) {
                change(app) { it.notDelivered(item.id) }
                false
            } else {
                change(app) { it.failed(item.id, "PC에 도착했는지 알 수 없음: ${e.message ?: e.javaClass.simpleName}", System.currentTimeMillis()) }
                true
            }
        }
    }
}
