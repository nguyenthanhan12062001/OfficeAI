package an.antigem.data.teams.mcp

import an.antigem.BuildConfig
import an.antigem.data.teams.Member
import an.antigem.data.teams.Place
import an.antigem.data.teams.TaskStatus
import an.antigem.data.teams.TeamCore
import an.antigem.data.teams.TeamSecret
import an.antigem.data.teams.TeamTask
import an.antigem.data.teams.tasks.TaskEngine
import org.json.JSONArray
import org.json.JSONObject

// Merged from TeamMcp.kt
/**
 * `team_mcp`: the tools a team member has (docs/teams/10-storage-and-tools.md § team_mcp). Served by the app's local
 * server at `/team/s/<token>` (a member's own server: Claude, Codex) and `/team` (one shared entry: OpenCode names the
 * calling session in `_meta`, Antigravity and DeepSeek Harness pass `me`). A call only counts while that member's turn
 * runs. Debug builds also serve `/team/admin` (tools for testing Teams over adb before its screens exist).
 */
object TeamMcp {

    const val INSTRUCTIONS = "Your tools as a member of the user's AI company in AntiGem: who your colleagues are, your tasks, and " +
        "your memory. Only for team members; other chats are refused."

    private const val PROTOCOL = "2025-06-18"

    /** One HTTP request to `/team…` → (status, JSON body; "" = no body). */
    suspend fun handleHttp(path: String, method: String, body: String): Pair<Int, String> {
        if (method != "POST") return 405 to error(null, -32600, "Use POST for MCP requests").toString()
        val admin = path == "/team/admin"
        if (admin && !BuildConfig.DEBUG) return 404 to "{\"error\": \"Not Found\"}"
        val pathToken = path.removePrefix("/team/s/").takeIf { path.startsWith("/team/s/") }
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) {
            val batch = runCatching { JSONArray(trimmed) }.getOrNull() ?: return 200 to error(null, -32700, "Parse error").toString()
            val out = JSONArray()
            for (i in 0 until batch.length()) {
                val r = batch.optJSONObject(i) ?: continue
                if (r.has("id")) out.put(one(r, pathToken, admin))
            }
            return if (out.length() == 0) 202 to "" else 200 to out.toString()
        }
        val req = runCatching { JSONObject(trimmed) }.getOrNull() ?: return 200 to error(null, -32700, "Parse error").toString()
        if (!req.has("id")) return 202 to ""
        return 200 to one(req, pathToken, admin).toString()
    }

    private suspend fun one(req: JSONObject, pathToken: String?, admin: Boolean): JSONObject {
        val id = req.opt("id")
        return try {
            when (req.optString("method")) {
                "initialize" -> ok(id, JSONObject().apply {
                    put("protocolVersion", req.optJSONObject("params")?.optString("protocolVersion")?.takeIf { it.isNotBlank() } ?: PROTOCOL)
                    put("capabilities", JSONObject().put("tools", JSONObject()))
                    put("serverInfo", JSONObject().put("name", if (admin) "team_admin" else "team_mcp").put("version", "1"))
                    put("instructions", if (admin) TeamAdminTools.INSTRUCTIONS else INSTRUCTIONS)
                })
                "ping" -> ok(id, JSONObject())
                "tools/list" -> ok(id, JSONObject().put("tools", if (admin) TeamAdminTools.tools() else TeamTools.tools()))
                "tools/call" -> {
                    val params = req.optJSONObject("params") ?: JSONObject()
                    val name = params.optString("name")
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    if (admin) return ok(id, TeamAdminTools.call(name, args))
                    val sessionId = caller(pathToken, args, params.optJSONObject("_meta"))
                        ?: return ok(id, TeamTools.refuse("Not a team member's chat: these tools only work for AntiGem team members."))
                    if (!TeamCore.isTurnLive(sessionId)) return ok(id, TeamTools.refuse("Not a team member's turn right now."))
                    ok(id, TeamTools.call(sessionId, name, args))
                }
                else -> error(id, -32601, "Method not found: ${req.optString("method")}")
            }
        } catch (t: Throwable) {
            error(id, -32603, "Internal error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Which member session is calling: the token in the path, `me`, or OpenCode's session id in `_meta`. */
    private fun caller(pathToken: String?, args: JSONObject, meta: JSONObject?): String? {
        pathToken?.let { return TeamSecret.verify(it) }
        args.optString("me").takeIf { it.isNotBlank() }?.let { me -> TeamSecret.verify(me)?.let { return it } }
        val ocSession = meta?.optString("ai.opencode/sessionID")?.takeIf { it.isNotBlank() } ?: return null
        return TeamCore.sessionIdOfNative(ocSession)
    }

    private fun ok(id: Any?, result: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    private fun error(id: Any?, code: Int, message: String) = JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
        .put("error", JSONObject().put("code", code).put("message", message))
}

// Merged from TeamTaskTool.kt
/** `team_task` (docs/teams/04-tasks.md): every task action a member has, checked against who it is and where it calls from. */
object TeamTaskTool {
    private val c get() = TeamCore

    fun call(me: Member, sessionId: String, a: JSONObject): JSONObject {
        val row = c.db.session(sessionId)
        // the task this call comes from (the member's task session)
        val current: TeamTask? = row?.takeIf { it.place == Place.TASK }?.taskId?.let { c.db.task(it) }
        val own = current?.takeIf { it.owner == me.id }
        fun byNum(k: String): TeamTask? = k.trim().removePrefix("#").toIntOrNull()?.let { c.db.taskByNum(it) } ?: c.db.task(k.trim())
        return when (a.optString("action")) {
            "create" -> {
                val to = a.optString("to").trim()
                val brief = a.optString("brief").trim()
                if (to.isEmpty() || brief.isEmpty()) return TeamTools.refuse("Give to and brief (complete on its own).")
                TaskEngine.create(TaskEngine.NewTask(
                    requester = me.id, requesterSession = sessionId, to = to, title = a.optString("title"), brief = brief,
                    doneWhen = a.optString("done_when").takeIf { it.isNotBlank() },
                    needs = a.optString("needs").split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    reviewer = a.optString("reviewer").takeIf { it.isNotBlank() }, parent = own?.id,
                    // a task given from a chat shows its card there; one given from a task folds into that task's card
                    cardChat = if (own == null) row?.chatId else null
                )).fold(
                    { t -> TeamTools.text("Task #${t.num} \"${t.title}\" given to ${TaskEngine.nameOf(t.owner)}" +
                        (if (t.needs.isNotEmpty()) ", starts when #${t.needs.mapNotNull { c.db.task(it)?.num }.joinToString(", #")} are done" else "") +
                        ". The report comes back to you here; end your turn now if you need it.") },
                    { TeamTools.refuse(it.message ?: "Could not make the task.") }
                )
            }
            "finish" -> {
                val t = own ?: return TeamTools.refuse("You can only finish a task you own, from its own chat.")
                // a routine's run: its final words are the message (docs/teams/04-tasks.md § Recurring)
                if (t.routineId != null) return TeamTools.refuse("This is a routine run: don't finish it with the tool. End your turn with the message " +
                    "itself (it is posted as you write it), or with exactly NOTHING NEW.")
                val summary = a.optString("summary").trim().ifEmpty { return TeamTools.refuse("Give a short summary of what you did.") }
                if (c.db.tasks("parent = ?", arrayOf(t.id)).any { !it.settled }) return TeamTools.refuse("Tasks you handed out are still open: wait for their reports first.")
                TaskEngine.ownerFinished(t, summary)
                TeamTools.text(if (t.reviewer != null) "Sent for review to ${TaskEngine.nameOf(t.reviewer)}." else "Task #${t.num} is done.")
            }
            "ask", "block" -> {
                val t = own ?: return TeamTools.refuse("Ask or block from the chat of a task you own.")
                val q = (a.optString("question").ifBlank { a.optString("reason") }).trim().ifEmpty { return TeamTools.refuse("Say what you need.") }
                TaskEngine.ask(t, q, blocked = a.optString("action") == "block")
                TeamTools.text("Sent to ${TaskEngine.nameOf(t.requester)}. Their answer comes back here; end your turn now.")
            }
            "update" -> {
                val t = own ?: return TeamTools.refuse("Update a task you own, from its chat.")
                TaskEngine.update(t.copy(note = a.optString("note").take(120)))
                TeamTools.text("Noted.")
            }
            "answer" -> {
                val t = byNum(a.optString("task")) ?: return TeamTools.refuse("No task ${a.optString("task")}.")
                if (t.requester != me.id) return TeamTools.refuse("Only who gave task #${t.num} answers its questions.")
                TaskEngine.answer(t, a.optString("answer").trim().ifEmpty { return TeamTools.refuse("Give the answer.") }, me.id)
                TeamTools.text("Sent to ${TaskEngine.nameOf(t.owner)}.")
            }
            "reassign", "cancel" -> {
                val t = byNum(a.optString("task")) ?: return TeamTools.refuse("No task ${a.optString("task")}.")
                val lead = c.teams.value.any { it.id == t.team && it.lead == me.id }
                if (t.requester != me.id && !lead) return TeamTools.refuse("Only who gave task #${t.num} (or its team's lead) can change it.")
                if (a.optString("action") == "cancel") { TaskEngine.cancel(t.id); TeamTools.text("Task #${t.num} cancelled.") }
                else TaskEngine.reassign(t.id, a.optString("to")).fold({ TeamTools.text("Task #${t.num} given to ${a.optString("to")}.") },
                    { TeamTools.refuse(it.message ?: "Could not reassign.") })
            }
            "list" -> {
                val mine = c.db.tasks().filter { (it.owner == me.id || it.requester == me.id) && it.status != TaskStatus.CANCELLED }.take(20)
                TeamTools.text(mine.joinToString("\n") { t ->
                    "#${t.num} ${t.title} · ${if (t.owner == me.id) "yours" else "given to ${TaskEngine.nameOf(t.owner)}"} · ${TaskEngine.statusWord(t.status)}"
                }.ifBlank { "No tasks." })
            }
            else -> TeamTools.refuse("action must be create, finish, ask, block, update, answer, reassign, cancel or list.")
        }
    }
}
