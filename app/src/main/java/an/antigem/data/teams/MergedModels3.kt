package an.antigem.data.teams

import an.antigem.data.teams.chats.ChatEngine
import an.antigem.data.teams.safety.TeamNeeds
import an.antigem.data.teams.tasks.TaskEngine
import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.launch

// Merged from JarvisTeams.kt
/**
 * What Jarvis can do with Teams (docs/teams/11-phases.md, Phase 7): see who is who and what waits on the user, hand the
 * user's request to a member or team, answer a Needs-you item. Only when the user asks Jarvis; nothing runs by itself.
 */
object JarvisTeams {
    private val c get() = TeamCore

    fun overview(): String {
        if (!c.attached) return "Teams is not ready yet (open the app first)."
        val members = c.members.value
        if (members.isEmpty()) return "Teams has no members yet. The user can make some on the Teams page (Teams → New)."
        return buildString {
            appendLine("Members:")
            members.forEach { m ->
                appendLine("- ${m.name}${if (m.role.isNotBlank()) " · ${m.role}" else ""} · ${an.antigem.data.teams.health.MemberHealth.agentName(m.agentKind)} · ${c.stateLine(m.id)}")
            }
            c.teams.value.takeIf { it.isNotEmpty() }?.let { ts ->
                appendLine("Teams:")
                ts.forEach { t -> appendLine("- ${t.name} (lead ${c.member(t.lead)?.name ?: "none"}): ${t.members.mapNotNull { c.member(it)?.name }.joinToString()}") }
            }
            val open = c.db.tasks().filter { !it.settled }
            appendLine(if (open.isEmpty()) "Open tasks: none." else "Open tasks:")
            open.take(10).forEach { appendLine("- #${it.num} ${it.title} · ${TaskEngine.nameOf(it.owner)} · ${TaskEngine.statusWord(it.status)}") }
            val needs = TeamNeeds.items.value
            appendLine(if (needs.isEmpty()) "Needs you: nothing." else "Needs you (answer with jarvis_teams_answer id=…):")
            needs.forEach { n -> appendLine("- id=${n.id} · ${n.kind} · ${c.member(n.memberId)?.name ?: "Teams"}: ${n.text.take(200).replace('\n', ' ')} (${n.why})") }
        }.trim()
    }

    /** The user's request to [to] (a member or team): as a task (default) or a message. Returns at once. */
    fun send(to: String, text: String, asTask: Boolean, title: String?): Result<String> = runCatching {
        check(c.attached) { "Teams is not ready yet" }
        require(text.isNotBlank()) { "text is empty" }
        val key = to.trim().removePrefix("@")
        val team = c.teams.value.firstOrNull { it.name.replace(" ", "").equals(key.replace(" ", ""), true) }
        val member = if (team == null) c.member(key) else null
        require(team != null || member != null) { "Nobody and no team is called \"$to\". Members: ${c.members.value.joinToString { it.name }}." }
        val chat = (team?.id ?: member?.teams?.firstOrNull())?.let { tid -> c.chats().firstOrNull { it.kind == ChatKind.TEAM && it.teamId == tid } }
        if (asTask) {
            val t = TaskEngine.create(TaskEngine.NewTask(requester = "user", requesterSession = null, to = team?.id ?: member!!.id,
                title = title.orEmpty(), brief = text.trim(), cardChat = chat?.id, userWords = text.trim())).getOrThrow()
            "Task #${t.num} \"${t.title}\" given to ${TaskEngine.nameOf(t.owner)}" +
                (chat?.let { " (its card and report are in the ${it.title} chat)" } ?: " (its report is on the task page in Teams)") + "."
        } else if (team != null) {
            val ch = chat ?: error("${team.name} has no team chat")
            ChatEngine.postUser(ch.id, text.trim())
            "Posted in the ${ch.title} chat; ${c.member(team.lead)?.name ?: "the lead"} answers there."
        } else {
            val m = member!!
            c.scope.launch { runCatching { c.dm(m.id, text.trim(), listed = true) } }
            "Sent to ${m.name} in their DM; the answer shows there (and as a notification per the user's settings)."
        }
    }

    /** Answers one Needs-you item ([action]: approve / deny / always / accept / no / answer / allow / decline / raise / wait). */
    fun answer(id: String, action: String, text: String?): Result<String> = runCatching {
        val item = TeamNeeds.items.value.firstOrNull { it.id == id } ?: error("No such item (it may be answered already). Call jarvis_teams for the list.")
        TeamNeeds.answer(item, action.trim().lowercase(), text?.takeIf { it.isNotBlank() })
        "Done."
    }
}

// Merged from TeamSecret.kt
/**
 * Who is calling `team_mcp` (docs/teams/02-runtime.md § Engine adapters): a member session's token is
 * `<sessionId>.<HMAC(secret, sessionId)>`. The secret stays in app-private storage, never in `~/.antigem` where members
 * could read it.
 */
object TeamSecret {
    private const val PREFS = "teams_secret"
    private const val KEY = "secret"

    @Volatile
    private var secret: ByteArray? = null

    fun init(context: Context) {
        if (secret != null) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = sp.getString(KEY, null)
        secret = if (saved != null && saved.length == 64) hexToBytes(saved) else {
            val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
            sp.edit().putString(KEY, b.toHex()).apply()
            b
        }
    }

    fun token(sessionId: String): String = "$sessionId.${mac(sessionId)}"

    /** The session id of a valid token, or null. */
    fun verify(token: String?): String? {
        val t = token?.trim().orEmpty()
        val dot = t.lastIndexOf('.')
        if (dot <= 0) return null
        val id = t.substring(0, dot)
        val given = t.substring(dot + 1)
        val want = mac(id)
        return if (MessageDigest.isEqual(given.toByteArray(), want.toByteArray())) id else null
    }

    private fun mac(id: String): String {
        val key = secret ?: error("TeamSecret.init was not called")
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(id.toByteArray()).toHex().take(32)
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
    private fun hexToBytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
