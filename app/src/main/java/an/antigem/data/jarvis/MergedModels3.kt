package an.antigem.data.jarvis

import an.antigem.MainActivity
import an.antigem.data.remote.PromptExpansion
import an.antigem.i18n.L
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

// Merged from JarvisTalkActivity.kt
/**
 * The invisible screen the Jarvis tile and the "Jarvis" shortcut open: Jarvis starts listening while it is in front
 * (that is what lets its microphone service start with the app in the background), then it closes at once. See
 * [JarvisLauncher].
 */
class JarvisTalkActivity : Activity() {
    private var handled = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    @Suppress("DEPRECATION")
    override fun onResume() {
        super.onResume()
        if (handled) return
        handled = true
        runCatching { JarvisLauncher.launch(this) }.onFailure { Log.w("JarvisLauncher", "launch: ${it.message}", it) }
        finish()
        overridePendingTransition(0, 0)
    }
}

// Merged from JarvisText.kt
/**
 * A chat reply as words. Every agent stores more than the reply in a message's text: the model's thinking
 * (`<!-- thought -->…<!-- /thought -->`, possibly still open while it streams), tool-call placeholders
 * (`<!-- tool_call:… -->`), error cards (`<!-- error -->{json}<!-- /error -->`) and hidden instructions. None of that may
 * ever be read out or passed on as what an agent "said"; the error card becomes one plain sentence instead.
 */
object JarvisText {
    private val thought = Regex("<!--\\s*thought[^>]*-->[\\s\\S]*?(<!--\\s*/thought\\s*-->|$)")
    // only the app's own thinking marker can be open (still streaming); anything else must be closed, so a reply that
    // merely mentions "<thinking>" or "<!--" keeps the rest of its text
    private val thoughtTag = Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE)
    private val thinkingTag = Regex("<thinking>[\\s\\S]*?</thinking>", RegexOption.IGNORE_CASE)
    private val errorCard = Regex("<!--\\s*error[^>]*-->([\\s\\S]*?)<!--\\s*/error\\s*-->")
    private val comment = Regex("<!--[\\s\\S]*?-->")
    private val field = { name: String -> Regex("\"$name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"") }
    private val userMessage = field("userMessage")
    private val title = field("title")

    data class Reply(
        /** What the agent wrote for the user (no thinking, markers or hidden blocks). */
        val text: String,
        /** The error the turn ended with, in one line, if any. */
        val error: String?
    )

    fun reply(raw: String?): Reply {
        if (raw.isNullOrBlank()) return Reply("", null)
        var s = PromptExpansion.collapse(raw)
        val errors = errorCard.findAll(s).mapNotNull { errorLine(it.groupValues[1]) }.toList()
        s = errorCard.replace(s, " ")
        s = thought.replace(s, " ")
        s = thoughtTag.replace(s, " ")
        s = thinkingTag.replace(s, " ")
        s = comment.replace(s, " ")
        s = s.replace(Regex("[ \\t]+\\n"), "\n").replace(Regex("\\n{3,}"), "\n\n").replace(Regex("[ \\t]{2,}"), " ").trim()
        return Reply(s, errors.lastOrNull())
    }

    /** The reply with its error (if any) as a closing sentence: what a manager is told an agent answered. */
    fun report(raw: String?): String {
        val r = reply(raw)
        return when {
            r.error == null -> r.text
            r.text.isBlank() -> "Error: ${r.error}"
            else -> "${r.text}\n\nError: ${r.error}"
        }
    }

    private fun unescape(s: String) = s.replace("\\\"", "\"").replace("\\n", " ").replace("\\t", " ").replace("\\\\", "\\")

    private fun errorLine(json: String): String? {
        val msg = userMessage.find(json)?.groupValues?.get(1)?.let(::unescape)?.trim()
        val t = title.find(json)?.groupValues?.get(1)?.let(::unescape)?.trim()
        val line = listOfNotNull(t?.takeIf { it.isNotBlank() }, msg?.takeIf { it.isNotBlank() && it != t }).joinToString(": ")
        return line.ifBlank { json.trim().take(160).ifBlank { null } }?.take(300)
    }
}

// Merged from JarvisTileService.kt
/**
 * The "Jarvis" Quick Settings tile: one tap talks to Jarvis from anywhere. While hands-free mode runs it starts
 * listening right away; while AntiGem runs in the background it listens without opening the app
 * ([JarvisTalkActivity]); otherwise it opens the app and starts listening there. On the lock screen the phone is
 * unlocked first.
 */
class JarvisTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        JarvisPreferences.init(this)
        qsTile?.apply {
            state = if (JarvisPreferences.enabled.value) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Jarvis"
            if (Build.VERSION.SDK_INT >= 29) subtitle = if (JarvisPreferences.handsFree.value) L.jarvis.tileService.handsFree else if (JarvisPreferences.enabled.value) L.jarvis.tileService.tapToTalk else L.jarvis.tileService.off
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        JarvisPreferences.init(this)
        if (JarvisController.isAttached && JarvisPreferences.enabled.value && JarvisPreferences.handsFree.value) {
            val talk = { runCatching { startService(Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_TALK)) }; Unit }
            // from the lock screen only after unlocking: whoever holds a locked phone must not talk to Jarvis
            if (isLocked) unlockAndRun { talk() } else talk()
            return
        }
        if (JarvisController.isAttached && JarvisPreferences.enabled.value && JarvisPreferences.voiceAssistant.value) {
            // AntiGem is running: an invisible screen starts Jarvis' microphone and closes, the app stays in the back
            val talk = Intent(this, JarvisTalkActivity::class.java).setAction(JarvisLauncher.ACTION_TALK).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (isLocked) unlockAndRun { open(talk, 76) } else open(talk, 76)
            return
        }
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_TALK, JarvisPreferences.enabled.value)
        // MainActivity is exported: it starts listening only for an intent the app signed
        an.antigem.data.security.AppIntentKey.sign(this, intent, an.antigem.data.security.AppIntentKey.JARVIS_TALK)
        open(intent, 77)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open(intent: Intent, code: Int) {
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        /** MainActivity starts listening when it is opened with this extra. */
        const val EXTRA_TALK = "an.antigem.jarvis.EXTRA_TALK"
    }
}

// Merged from JarvisYesNo.kt
/**
 * Reads the user's spoken answer to an approval question. Anything that is not clearly a yes is not a yes:
 * - a "no" word anywhere wins ("not", "never", "wait", "hold on", "later", "unsure", "can't"…), so "I'm not sure",
 *   "not okay" and "okay wait" are NO;
 * - YES only when the whole answer is a short yes ("yes", "okay", "go ahead", "yes do it"), with nothing else in it;
 * - YES_ALL only for "approve all" (or "approve everything") said on its own;
 * - a risky action needs the fixed phrase [RISKY_PHRASE] ("yes, run it"); a plain "yes" is not enough.
 */
object JarvisYesNo {
    enum class Decision { YES, YES_ALL, NO, UNCLEAR }

    /** What the user says to approve a risky action (punctuation and "please" / "Jarvis" around it don't matter). */
    const val RISKY_PHRASE = "yes run it"

    /** Longer answers are sentences, not a yes. */
    private const val MAX_WORDS = 6

    private val noWords = Regex(
        "\\b(no|nope|nah|not|never|nevermind|reject|rejected|deny|denied|don'?t|dont|stop|cancel|negative|decline|" +
            "wait|hold|hang|later|unsure|maybe|skip|abort|dunno)\\b|\\b\\w+n't\\b"
    )
    private val strong = setOf(
        "yes", "yeah", "yep", "yup", "approve", "approved", "allow", "ok", "okay", "sure", "accept", "proceed", "confirm",
        "confirmed", "affirmative", "alright", "correct"
    )
    private val filler = setOf("please", "jarvis", "hey", "go", "ahead", "do", "it", "that", "this", "run", "fine", "then", "thanks", "thank", "you", "now")
    private val strongPhrases = listOf("go ahead", "do it", "run it")
    private val polite = setOf("please", "jarvis", "hey")
    private val allPhrases = setOf("approve all", "approve everything", "approve them all", "approve all of them")

    fun normalize(text: String?): String = text.orEmpty().lowercase()
        .replace('’', '\'').replace('‘', '\'')
        .replace(Regex("[^\\p{L}\\p{N}' ]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun parse(text: String?, risky: Boolean = false): Decision {
        val t = normalize(text)
        if (t.isEmpty()) return Decision.UNCLEAR
        if (noWords.containsMatchIn(t)) return Decision.NO
        val words = t.split(' ')
        val core = words.filter { it !in polite }.joinToString(" ")
        if (risky) return if (core == RISKY_PHRASE) Decision.YES else Decision.UNCLEAR
        if (words.size > MAX_WORDS) return Decision.UNCLEAR
        if (core in allPhrases) return Decision.YES_ALL
        val onlyYesWords = words.all { it in strong || it in filler }
        val saysYes = words.any { it in strong } || strongPhrases.any { " $t ".contains(" $it ") }
        return if (onlyYesWords && saysYes) Decision.YES else Decision.UNCLEAR
    }
}
