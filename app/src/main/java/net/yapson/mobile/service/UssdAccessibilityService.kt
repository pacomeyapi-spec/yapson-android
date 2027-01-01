package net.yapson.mobile.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import net.yapson.mobile.utils.UssdLog
import net.yapson.mobile.utils.UssdRunner

/**
 * Service d'accessibilité — pilote les dialogues USSD opérateur.
 *
 * Quand une session est active (UssdRunner.isBusy()), on parcourt TOUTES les
 * fenêtres (pas seulement rootInActiveWindow), on repère le dialogue USSD
 * (champ de saisie + bouton, ou AlertDialog, ou paquet télécom) et on agit.
 * Le scan multi-fenêtres est indispensable sur Transsion (Tecno/Infinix/itel),
 * très répandus en Côte d'Ivoire : le dialogue USSD n'y est pas dans la fenêtre
 * active.
 */
class UssdAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var isConnected: Boolean = false; private set
        @Volatile var instance: UssdAccessibilityService? = null   // accès impératif pour le moteur App
        private val SEND_LABELS = listOf("send", "envoyer", "valider", "suivant", "next", "ok", "oui", "yes", "envoi", "confirmer")
        private val DISMISS_LABELS = listOf("annuler", "cancel", "fermer", "close", "dismiss", "no", "non", "retour")
        // Sélecteur de SIM (dual-SIM) — apparaît sur Transsion & co. quand le compte n'est pas imposé
        private val SIM_ROW_REGEX = Regex("""sim\s*0?([12])""", RegexOption.IGNORE_CASE)
        private val SIM_PICKER_HINTS = listOf(
            "appeler avec", "call with", "select sim", "select a sim", "choisir une", "choisissez",
            "sélectionner", "selectionner", "carte sim", "choose sim", "quelle sim", "which sim"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            notificationTimeout = 50
        }
        isConnected = true
        instance = this
        UssdLog.add("✅ Service d'accessibilité CONNECTÉ")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        isConnected = false
        instance = null
        UssdLog.add("⛔ Service d'accessibilité DÉCONNECTÉ")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    /** Paquet de l'application au premier plan (nom seulement, aucune lecture de son contenu). */
    fun foregroundPackage(): String = try { rootInActiveWindow?.packageName?.toString() ?: "" } catch (_: Exception) { "" }

    /** Repères lus sur l'écran de Wave (lecture seule). */
    data class WaveLayout(val row: android.graphics.Rect?, val blurBottom: Int?)

    /**
     * LECTURE SEULE de l'écran de Wave (aucun appui) :
     *  - cadre de la ligne d'historique qui porte ce numéro (8 derniers chiffres),
     *    date/heure de la ligne comprise ;
     *  - bas de la carte QR (texte « Scanner »), pour flouter solde + QR jusque-là.
     */
    fun readWaveLayout(tail8: String): WaveLayout {
        return try {
            val root = rootInActiveWindow ?: return WaveLayout(null, null)
            if (!(root.packageName?.toString() ?: "").contains("wave", ignoreCase = true)) return WaveLayout(null, null)
            val screenW = resources.displayMetrics.widthPixels
            data class N(val node: android.view.accessibility.AccessibilityNodeInfo, val txt: String, val r: android.graphics.Rect)
            val all = ArrayList<N>()
            val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty() && all.size < 3000) {
                val n = queue.removeFirst()
                val txt = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")).trim()
                val r = android.graphics.Rect(); n.getBoundsInScreen(r)
                all.add(N(n, txt, r))
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            // bas de la carte QR : libellé « Scanner »
            val scan = all.filter { it.txt.equals("Scanner", ignoreCase = true) || it.txt.startsWith("Scanner", ignoreCase = true) }.minByOrNull { it.r.top }
            val blurBottom = scan?.r?.bottom
            // ligne de la transaction : la plus haute qui porte le numéro
            var row: android.graphics.Rect? = null
            if (tail8.length >= 8) {
                val hit = all.filter { it.txt.filter { c -> c.isDigit() }.contains(tail8) && !it.r.isEmpty }.minByOrNull { it.r.top }
                if (hit != null) {
                    var node = hit.node
                    val r = android.graphics.Rect(hit.r)
                    var level = 0
                    while (r.width() < screenW * 0.7 && level < 4) {
                        val parent = node.parent ?: break
                        val pr = android.graphics.Rect(); parent.getBoundsInScreen(pr)
                        if (pr.height() > hit.r.height() * 4 && hit.r.height() > 0) break
                        node = parent; r.set(pr); level++
                    }
                    // date/heure juste sous la ligne (« 31 déc., 13:44 »)
                    val h = maxOf(1, hit.r.height())
                    val heure = Regex("\\d{1,2}:\\d{2}")
                    all.filter { heure.containsMatchIn(it.txt) && it.r.top >= hit.r.top && it.r.top <= hit.r.bottom + h * 3 / 2 && it.r.height() < h * 3 }
                        .forEach { r.union(it.r) }
                    // montant à droite (« -200F »)
                    all.filter { it.r.centerY() in hit.r.top..hit.r.bottom && Regex("^-?\\s*[\\d.\\s]+\\s*F$").matches(it.txt) }.forEach { r.union(it.r) }
                    if (r.width() < screenW * 0.7) { r.left = 0; r.right = screenW }
                    row = r
                }
            }
            WaveLayout(row, blurBottom)
        } catch (_: Exception) { WaveLayout(null, null) }
    }

    /** Un texte visible à l'écran, son cadre et son nœud (lecture seule). */
    data class ScreenText(val node: AccessibilityNodeInfo, val text: String, val rect: android.graphics.Rect)

    /**
     * LECTURE SEULE de la fenêtre au premier plan : tous les textes visibles et leur
     * cadre à l'écran. Aucun appui. Sert à la preuve SMS (Orange/MTN/Moov).
     */
    fun readScreenTexts(): List<ScreenText> {
        return try {
            val root = rootInActiveWindow ?: return emptyList()
            val out = ArrayList<ScreenText>()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 3000) {
                val n = queue.removeFirst(); seen++
                val txt = (n.text?.toString() ?: "").trim()
                if (txt.isNotEmpty()) {
                    val r = android.graphics.Rect(); n.getBoundsInScreen(r)
                    if (!r.isEmpty) out.add(ScreenText(n, txt, r))
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    /**
     * Cadre à l'écran des caractères [start, start+len) d'un texte (Android 8+, si
     * l'appli SMS le fournit). Null si l'information n'est pas disponible.
     */
    fun charRange(node: AccessibilityNodeInfo, start: Int, len: Int): android.graphics.Rect? {
        return try {
            val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, len)
            }
            if (!node.refreshWithExtraData(key, args)) return null
            @Suppress("DEPRECATION")
            val arr = node.extras.getParcelableArray(key) ?: return null
            var u: android.graphics.Rect? = null
            for (p in arr) {
                val rf = p as? android.graphics.RectF ?: continue
                if (rf.isEmpty) continue
                val r = android.graphics.Rect(); rf.roundOut(r)
                if (u == null) u = r else u.union(r)
            }
            u
        } catch (_: Exception) { null }
    }

    /** Rectangles écran de chaque caractère [start, start+len) — un par caractère visible. */
    fun charRects(node: AccessibilityNodeInfo, start: Int, len: Int): List<android.graphics.Rect> {
        return try {
            val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, len)
            }
            if (!node.refreshWithExtraData(key, args)) return emptyList()
            @Suppress("DEPRECATION")
            val arr = node.extras.getParcelableArray(key) ?: return emptyList()
            arr.mapNotNull { p -> (p as? android.graphics.RectF)?.takeIf { !it.isEmpty }?.let { rf -> android.graphics.Rect().also { rf.roundOut(it) } } }
        } catch (_: Exception) { emptyList() }
    }

    /** Vrai si la fenêtre au premier plan contient un champ de saisie (conversation SMS ouverte). */
    fun hasEditableField(): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val queue = ArrayDeque<AccessibilityNodeInfo>(); queue.add(root)
            var seen = 0
            while (queue.isNotEmpty() && seen < 3000) {
                val n = queue.removeFirst(); seen++
                if (n.isEditable) return true
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            false
        } catch (_: Exception) { false }
    }

    /** Appui sur un élément (ou son premier parent cliquable). Utilisé seulement dans l'appli SMS. */
    fun tapForProof(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var k = 0
        while (n != null && k < 6) {
            if (n.isClickable) return try { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
            n = n.parent; k++
        }
        return false
    }

    /** Retour à l'écran d'accueil (action système, comme le bouton du téléphone). */
    fun goHome() { try { performGlobalAction(GLOBAL_ACTION_HOME) } catch (_: Exception) {} }

    /**
     * Capture de l'écran entier (Android 11+), équivalente aux boutons de capture du
     * téléphone : n'interagit avec aucune application.
     */
    fun captureScreen(done: (android.graphics.Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { done(null); return }
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = try {
                        val hw = android.graphics.Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    } catch (_: Exception) { null } finally { try { result.hardwareBuffer.close() } catch (_: Exception) {} }
                    done(bmp)
                }
                override fun onFailure(errorCode: Int) { done(null) }
            })
        } catch (_: Exception) { done(null) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !UssdRunner.isBusy()) return

        // Sélecteur de SIM : priorité absolue, dès son apparition (avant tout délai/filtrage).
        if (!UssdRunner.simPickerDone && UssdRunner.desiredSimSlot >= 0) {
            try { for (root in collectCandidates()) if (tryProcessSimPicker(root)) return } catch (_: Exception) {}
        }

        val pkg = event.packageName?.toString() ?: ""
        if (isOwnOrLauncher(pkg)) return

        val sinceDial = System.currentTimeMillis() - UssdRunner.dialStartedAt
        if (UssdRunner.dialStartedAt > 0 && sinceDial < 800) return

        try {
            for ((idx, root) in collectCandidates().withIndex()) {
                if (tryProcess(root, idx)) return
            }
        } catch (e: Exception) {
            UssdLog.add("💥 Exception onEvent: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun isOwnOrLauncher(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (pkg == packageName) return true
        val low = pkg.lowercase()
        return low.contains("launcher") || low.contains("nova") || low.contains("googlequicksearchbox") ||
               low == "android" || low == "com.android.systemui"
    }

    private fun collectCandidates(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try { windows?.forEach { w -> w?.root?.let { out.add(it) } } } catch (_: Exception) {}
        }
        rootInActiveWindow?.let { if (!out.contains(it)) out.add(it) }
        return out
    }

    private fun tryProcess(root: AccessibilityNodeInfo, idx: Int): Boolean {
        val pkg = root.packageName?.toString() ?: ""
        if (isOwnOrLauncher(pkg)) return false

        val editable = findEditable(root)
        val buttons = ArrayList<AccessibilityNodeInfo>()
        collectButtons(root, buttons)
        val rootCls = root.className?.toString() ?: ""

        val pkgTel = pkg.contains("phone", true) || pkg.contains("dialer", true) ||
                     pkg.contains("telecom", true) || pkg.contains("ussd", true) || pkg.contains("mmitelephony", true)
        val btnMatch = buttons.any { labelMatches(it, SEND_LABELS) || labelMatches(it, DISMISS_LABELS) }
        val isDialogCls = rootCls.contains("Dialog", true) || rootCls.contains("Popup", true)
        if (!((editable != null && btnMatch) || pkgTel || isDialogCls)) return false

        val promptText = collectText(root, editable)
        val isLoadingShape = editable == null && buttons.isEmpty()
        if (isLoadingShape || isLoadingMessage(promptText)) {
            UssdLog.add("💤 Écran de chargement — attente du vrai menu")
            return false
        }

        UssdLog.add("✓ Dialogue USSD — '${promptText.take(100).replace('\n', ' ')}' input=${editable != null}")
        UssdRunner.simPickerDone = true // un vrai dialogue USSD est là : plus besoin de guetter le sélecteur SIM
        UssdRunner.onUssdDialog(promptText, editable != null) { input, submit, dismiss ->
            if (submit && input != null && editable != null) {
                setText(editable, input)
                if (!clickByLabels(buttons, SEND_LABELS) && buttons.isNotEmpty()) clickNode(buttons[0])
            } else if (dismiss) {
                if (!clickByLabels(buttons, DISMISS_LABELS)) performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
        return true
    }

    /**
     * Détecte le sélecteur de SIM (dual-SIM) et clique la ligne correspondant au
     * slot voulu. Indispensable quand le système ignore EXTRA_PHONE_ACCOUNT_HANDLE
     * et demande « Appeler avec quelle SIM ? » (fréquent sur Transsion).
     */
    private fun tryProcessSimPicker(root: AccessibilityNodeInfo): Boolean {
        val pkg = root.packageName?.toString() ?: ""
        if (pkg == packageName) return false
        val slot = UssdRunner.desiredSimSlot
        if (slot < 0) return false
        // Un dialogue avec champ de saisie = dialogue USSD, surtout pas un sélecteur SIM.
        if (findEditable(root) != null) return false

        val fullText = collectText(root, null).lowercase()
        if (fullText.isEmpty()) return false
        val telLike = pkg.contains("telecom", true) || pkg.contains("dialer", true) || pkg.contains("phone", true)
        val looksLikePicker = SIM_PICKER_HINTS.any { fullText.contains(it) } ||
                (fullText.contains("sim") && SIM_ROW_REGEX.containsMatchIn(fullText) &&
                 (fullText.contains("appel") || fullText.contains("call") || telLike))
        if (!looksLikePicker) return false

        val textNodes = ArrayList<AccessibilityNodeInfo>()
        gatherTextNodes(root, textNodes)
        if (textNodes.isEmpty()) return false

        val names = UssdRunner.simNameHints()
        var target: AccessibilityNodeInfo? = null

        // 1) Par nom d'opérateur / d'affichage de la SIM voulue.
        if (names.isNotEmpty()) {
            target = textNodes.firstOrNull { n ->
                val t = n.text?.toString()?.trim()?.lowercase() ?: return@firstOrNull false
                names.any { it.isNotEmpty() && t.contains(it) }
            }
        }
        // 2) Par libellé « SIM 1 / SIM 2 ».
        if (target == null) {
            target = textNodes.firstOrNull { n ->
                val m = SIM_ROW_REGEX.find(n.text?.toString() ?: "")
                (m?.groupValues?.getOrNull(1)?.toIntOrNull()?.minus(1)) == slot
            }
        }
        // 3) Repli : n-ième ligne « SIM … » dans l'ordre d'affichage.
        if (target == null) {
            val simRows = textNodes.filter { SIM_ROW_REGEX.containsMatchIn(it.text?.toString() ?: "") }
            target = simRows.getOrNull(slot)
        }
        if (target == null) {
            UssdLog.add("🔎 Sélecteur SIM détecté mais ligne du slot $slot introuvable")
            return false
        }

        UssdLog.add("📲 Sélecteur SIM → clic '${target.text}' (slot $slot)")
        clickNode(target)
        UssdRunner.simPickerDone = true
        return true
    }

    private fun gatherTextNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        if (!node.text.isNullOrBlank()) out.add(node)
        for (i in 0 until node.childCount) gatherTextNodes(node.getChild(i), out)
    }

    private fun collectText(node: AccessibilityNodeInfo?, editable: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val cls = n.className?.toString() ?: ""
            if (!cls.contains("Button", true) && !cls.contains("EditText", true) && !n.isEditable) {
                n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    if (sb.isNotEmpty()) sb.append(" "); sb.append(it)
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(node)
        return sb.toString().trim()
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable || (node.className?.toString() ?: "").contains("EditText", true)) return node
        for (i in 0 until node.childCount) findEditable(node.getChild(i))?.let { return it }
        return null
    }

    private fun collectButtons(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        val cls = node.className?.toString() ?: ""
        if (cls.contains("Button", true) || (node.isClickable && !node.text.isNullOrEmpty())) out.add(node)
        for (i in 0 until node.childCount) collectButtons(node.getChild(i), out)
    }

    private fun isLoadingMessage(text: String): Boolean {
        if (text.isEmpty()) return false
        val low = text.lowercase()
        return low.contains("exécution du code ussd") || low.contains("execution du code ussd") ||
               low.contains("running ussd") || low.contains("ussd code running") ||
               low.contains("veuillez patienter") || low.contains("please wait") ||
               low.contains("en cours d'envoi") || low.contains("connexion en cours")
    }

    private fun labelMatches(node: AccessibilityNodeInfo, labels: List<String>): Boolean {
        val t = node.text?.toString()?.trim()?.lowercase() ?: return false
        return labels.any { t == it || t.contains(it) }
    }

    private fun clickByLabels(buttons: List<AccessibilityNodeInfo>, labels: List<String>): Boolean {
        for (label in labels) for (b in buttons) {
            val t = b.text?.toString()?.trim()?.lowercase() ?: continue
            if (t == label) { clickNode(b); return true }
        }
        for (label in labels) for (b in buttons) {
            val t = b.text?.toString()?.trim()?.lowercase() ?: continue
            if (t.contains(label)) { clickNode(b); return true }
        }
        return false
    }

    private fun clickNode(node: AccessibilityNodeInfo) {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        (n ?: node).performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun setText(node: AccessibilityNodeInfo, text: String) {
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
    }

    // ════════════════════════════════════════════════════════════════════
    //  Primitives IMPÉRATIVES pour le moteur App (Wave Business / Orange Max it).
    //  Indépendantes du flux USSD événementiel ci-dessus. Appelées depuis un
    //  thread de fond par AppRunner. Tout passe par le TEXTE des nœuds.
    // ════════════════════════════════════════════════════════════════════

    private fun norm(s: String): String = s
        .replace('\u2019', '\'').replace('\u02BC', '\'').replace('\u0060', '\'').replace('\u00B4', '\'').trim()

    private fun nodeMatches(node: AccessibilityNodeInfo, needle: String, exact: Boolean): Boolean {
        val n = norm(needle)
        fun cmp(s: String?): Boolean {
            if (s == null) return false
            val v = norm(s)
            return if (exact) v.equals(n, true) else v.contains(n, true)
        }
        return cmp(node.text?.toString()) || cmp(node.contentDescription?.toString())
    }

    private fun searchText(node: AccessibilityNodeInfo, needle: String, exact: Boolean, acc: MutableList<AccessibilityNodeInfo>) {
        if (nodeMatches(node, needle, exact)) acc.add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { searchText(it, needle, exact, acc) }
    }

    fun findByText(needle: String, exact: Boolean = false): AccessibilityNodeInfo? {
        for (r in collectCandidates()) {
            val acc = ArrayList<AccessibilityNodeInfo>()
            searchText(r, needle, exact, acc)
            if (acc.isNotEmpty()) return acc.first()
        }
        return null
    }

    fun appWaitForText(needle: String, timeoutMs: Long = 12000, exact: Boolean = false): AccessibilityNodeInfo? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            findByText(needle, exact)?.let { return it }
            Thread.sleep(350)
        }
        UssdLog.add("⏱️ timeout en attendant: \"$needle\"")
        return null
    }

    fun appClickText(needle: String, exact: Boolean = false): Boolean {
        val n = findByText(needle, exact) ?: return false
        clickNode(n)
        UssdLog.add("👆 clic \"$needle\" -> true")
        return true
    }

    private fun firstEditable(): AccessibilityNodeInfo? {
        for (r in collectCandidates()) findEditable(r)?.let { return it }
        return null
    }

    fun appFocusAndSet(value: String): Boolean {
        val f = firstEditable() ?: return false
        clickNode(f); Thread.sleep(350)
        val n = firstEditable() ?: return false
        setText(n, value)
        UssdLog.add("⌨️ setText \"$value\"")
        return true
    }

    /** Montant via presse-papier : déclenche les watchers (calcul + activation bouton). */
    fun appEnterAmount(value: String): Boolean {
        val f = firstEditable() ?: return false
        clickNode(f); Thread.sleep(300)
        setText(f, ""); Thread.sleep(150)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        Handler(Looper.getMainLooper()).post { cm.setPrimaryClip(ClipData.newPlainText("amt", value)) }
        Thread.sleep(300)
        val n = firstEditable()
        if (n != null) {
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val ok = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            UssdLog.add("📋 paste montant \"$value\" -> $ok"); Thread.sleep(900)
            if (ok) return true
        }
        return appFocusAndSet(value)
    }

    private fun findDigitButton(digit: String): AccessibilityNodeInfo? {
        for (r in collectCandidates()) {
            val acc = ArrayList<AccessibilityNodeInfo>()
            searchText(r, digit, true, acc)
            acc.firstOrNull { it.isClickable || it.parent?.isClickable == true }?.let { return it }
            if (acc.isNotEmpty()) return acc.first()
        }
        return null
    }

    /** Tape une suite de chiffres en cliquant le bouton dont le texte vaut le chiffre (clavier mélangé Orange). */
    fun appTapDigits(digits: String, perDigitDelay: Long = 250): Boolean {
        for (ch in digits) {
            val t = findDigitButton(ch.toString())
            if (t == null) { UssdLog.add("❌ chiffre introuvable: $ch"); return false }
            clickNode(t); Thread.sleep(perDigitDelay)
        }
        return true
    }

    fun appClickWhenReady(needle: String, exact: Boolean = false, attempts: Int = 6, delay: Long = 800): Boolean {
        repeat(attempts) {
            if (appClickText(needle, exact)) return true
            Thread.sleep(delay)
        }
        return false
    }

    fun appReachHome(marker: String, attempts: Int = 4): Boolean {
        repeat(attempts) {
            if (findByText(marker) != null) return true
            Thread.sleep(1500)
            if (findByText(marker) != null) return true
            performGlobalAction(GLOBAL_ACTION_BACK); Thread.sleep(1200)
        }
        return findByText(marker) != null
    }

    fun appAllTexts(): List<String> {
        val out = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            n.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        for (r in collectCandidates()) walk(r)
        return out
    }

    fun appLaunch(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        UssdLog.add("🚀 lancement $pkg")
        return true
    }
}
