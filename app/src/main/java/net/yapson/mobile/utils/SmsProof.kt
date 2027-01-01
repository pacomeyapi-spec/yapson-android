package net.yapson.mobile.utils

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.yapson.mobile.api.ApiClient
import net.yapson.mobile.model.Operation
import net.yapson.mobile.service.UssdAccessibilityService
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * VRAIE capture du SMS de confirmation d'un envoi Orange / MTN / Moov, demandée par
 * le bot quand le retrait exige un justificatif (operation.proofRequired).
 *
 *  1. retrouve dans la boîte de réception le SMS de confirmation de CET envoi
 *     (numéro du client + message de réussite, reçu après le début de l'opération) ;
 *  2. ouvre cette conversation dans l'appli SMS du téléphone ;
 *  3. capture l'écran (Android 11+), comme les boutons de capture du téléphone ;
 *  4. floute le « Nouveau Solde » et les AUTRES messages de la conversation
 *     (d'autres clients), encadre le message de confirmation ;
 *  5. envoie l'image à Yapless (même chemin que la preuve Wave), puis revient à
 *     l'écran d'avant.
 *
 * Wave n'est jamais concerné (WaveProof s'en charge, inchangé).
 * En cas d'impossibilité, la RAISON est envoyée : le bot n'envoie alors aucun
 * reçu fabriqué et prévient l'administrateur.
 */
object SmsProof {

    private const val SMS_WAIT_MS = 45_000L      // attente max du SMS de confirmation
    private const val SCREEN_WAIT_MS = 8_000L    // attente de l'affichage de la conversation
    private val SOLDE = Regex("(nouveau\\s+)?solde", RegexOption.IGNORE_CASE)

    fun shouldCapture(op: Operation, ussdOk: Boolean): Boolean {
        if (!op.proofRequired || !ussdOk) return false
        if (!op.type.equals("DEPOT", ignoreCase = true)) return false
        if (!op.channel.equals("USSD", ignoreCase = true)) return false
        val o = op.operator.uppercase()
        return !o.startsWith("WAVE")
    }

    private data class Found(val body: String, val address: String, val threadId: Long, val date: Long)

    private fun tail8(phone: String) = phone.filter { it.isDigit() }.takeLast(8)

    private fun norm(t: String) = java.text.Normalizer.normalize(t.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").replace(Regex("\\s+"), " ")

    private val ECHEC = Regex("(echec|echoue|insuffisant|n'?a pas ete|pas ete accepte|refuse|impossible|annule|invalide|incorrect|non abouti|plafond|montant maximum)")

    /**
     * Confirmation d'un envoi, pour la capture : formats Orange (« reussi », « succes »,
     * « transfert de … vers ») et MTN / Moov (« Vous avez envoye 43000 FCFA au … »).
     * Propre à la capture : la détection du moteur USSD (SmsReader.isSuccess) n'est pas modifiée.
     */
    private fun isConfirmation(body: String): Boolean {
        if (SmsReader.isSuccess(body)) return true
        val b = norm(body)
        if (ECHEC.containsMatchIn(b)) return false
        return Regex("vous avez (envoye|transfere)\\s+[\\d\\s.,]+\\s*f").containsMatchIn(b)
    }

    /** SMS complet (avec ID de transaction ou référence) : MTN envoie aussi un doublon court sans ID. */
    private fun hasRef(body: String) = Regex("(id transaction|ref\\s*:|reference|no de transaction)").containsMatchIn(norm(body))

    /** « Nouveau solde … 247075 FCFA » : uniquement cette phrase (l'ID qui suit reste lisible). */
    private val SOLDE_PHRASE = Regex("(nouveau\\s+)?solde[^\\d]{0,40}[\\d][\\d\\s\\u00A0.,]*(\\s*f\\s?cfa|\\s*f\\b)?", RegexOption.IGNORE_CASE)

    /** SMS de confirmation de cet envoi : numéro du client + réussite, reçu après [since]. */
    private fun findConfirmation(ctx: Context, op: Operation, since: Long): Found? {
        val tail = tail8(op.phoneNumber)
        if (tail.length < 8) return null
        val amount = op.amount.toLong().toString()
        try {
            val cols = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.THREAD_ID)
            ctx.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI, cols, Telephony.Sms.DATE + " > ?", arrayOf(since.toString()), Telephony.Sms.DATE + " DESC"
            )?.use { c ->
                val iA = c.getColumnIndex(Telephony.Sms.ADDRESS); val iB = c.getColumnIndex(Telephony.Sms.BODY)
                val iD = c.getColumnIndex(Telephony.Sms.DATE); val iT = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                var best: Found? = null
                while (c.moveToNext()) {
                    val body = c.getString(iB) ?: continue
                    val digits = body.filter { it.isDigit() }
                    if (!digits.contains(tail)) continue
                    if (SmsReader.isIncomingTransfer(body) || !isConfirmation(body)) continue
                    // montant présent (100000 / 100 000 / 100000.00) : renforce la correspondance
                    if (!body.replace(Regex("[\\s\\u00A0.,]"), "").contains(amount)) continue
                    val f = Found(body, c.getString(iA) ?: "", c.getLong(iT), c.getLong(iD))
                    if (hasRef(body)) return f          // le SMS complet, avec l'ID de transaction
                    if (best == null) best = f
                }
                if (best != null) return best
            }
        } catch (_: Exception) {}
        return null
    }

    private const val GOOGLE_MESSAGES = "com.google.android.apps.messaging"

    private fun installed(ctx: Context, pkg: String): Boolean =
        try { ctx.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }

    /** YapMessage : l'appli Yapson dont le nom est « YapMessage » (paquet lu sur le téléphone). */
    private fun isYapMessage(ctx: Context, pkg: String): Boolean = try {
        val low = pkg.lowercase()
        val label = ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString().lowercase()
        low.contains("yap") && (label.contains("yapmessage") || label.contains("yap message") || low.contains("message"))
    } catch (_: Exception) { false }

    private fun findYapMessage(ctx: Context): String? = try {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        ctx.packageManager.queryIntentActivities(main, 0).map { it.activityInfo.packageName }.distinct()
            .firstOrNull { isYapMessage(ctx, it) }
    } catch (_: Exception) { null }

    /**
     * Appli SMS à utiliser : Google Messages ou YapMessage UNIQUEMENT (jamais Samsung
     * Messages ni une autre). L'appli par défaut d'abord si c'est l'une des deux,
     * sinon Google Messages, sinon YapMessage. Null : aucune des deux installée.
     */
    fun chooseSmsApp(ctx: Context): String? {
        val def = try { Telephony.Sms.getDefaultSmsPackage(ctx) } catch (_: Exception) { null }
        if (def != null && (def == GOOGLE_MESSAGES || isYapMessage(ctx, def))) return def
        if (installed(ctx, GOOGLE_MESSAGES)) return GOOGLE_MESSAGES
        return findYapMessage(ctx)
    }

    /** Ouvre la conversation de l'expéditeur dans l'appli choisie (jamais une autre). */
    private fun openConversation(ctx: Context, f: Found, pkg: String): Boolean {
        val intents = listOf(
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + f.address)),
            Intent(Intent.ACTION_VIEW, Uri.parse("sms:" + f.address)),
            Intent(Intent.ACTION_VIEW, Uri.parse("content://mms-sms/conversations/${f.threadId}"))
        )
        for (base in intents) {
            try {
                ctx.startActivity(Intent(base).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                return true
            } catch (_: Exception) {}
        }
        return false
    }

    /** Remet l'appli qui était au premier plan (ex. Wave sur un téléphone mixte). */
    private fun restore(ctx: Context, svc: UssdAccessibilityService?, prevPkg: String) {
        try {
            val low = prevPkg.lowercase()
            val intent = if (prevPkg.isNotEmpty() && !low.contains("launcher") && prevPkg != ctx.packageName)
                ctx.packageManager.getLaunchIntentForPackage(prevPkg) else null
            if (intent != null) ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) else svc?.goHome()
        } catch (_: Exception) { svc?.goHome() }
    }

    private suspend fun send(op: Operation, img: String?, fg: String, err: String?): Boolean {
        // Le serveur n'accepte l'image qu'une fois l'opération RÉUSSIE (SMS traité) : on réessaie.
        repeat(4) { k ->
            if (withContext(Dispatchers.IO) { ApiClient.sendProof(op.id, img, fg, err, null, 0L, img != null) }) return true
            if (img == null) return false
            delay(5_000L * (k + 1))
        }
        return false
    }

    /** Capture et envoie la preuve (ou la raison de son absence). Ne lève jamais. */
    suspend fun captureAndSend(ctx: Context, op: Operation, startedAt: Long, log: (String) -> Unit) {
        val svc = UssdAccessibilityService.instance
        val prevPkg = svc?.foregroundPackage() ?: ""
        var opened = false
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { send(op, null, "", "Capture impossible : Android 11 minimum"); return }
            if (svc == null) { send(op, null, "", "Service d'accessibilité Yapson inactif"); return }

            // 1) le SMS de confirmation de CET envoi
            var f: Found? = null
            val until = System.currentTimeMillis() + SMS_WAIT_MS
            while (System.currentTimeMillis() < until) {
                f = withContext(Dispatchers.IO) { findConfirmation(ctx, op, startedAt - 60_000L) }
                if (f != null) break
                delay(1_500)
            }
            if (f == null) { log("📷 SMS de confirmation introuvable"); send(op, null, prevPkg, "SMS de confirmation introuvable dans le téléphone"); return }

            // 2) la conversation à l'écran
            val app = chooseSmsApp(ctx)
            if (app == null) { send(op, null, prevPkg, "Ni Google Messages ni YapMessage installée sur le téléphone"); return }
            opened = withContext(Dispatchers.Main) { openConversation(ctx, f, app) }
            if (!opened) { send(op, null, prevPkg, "Impossible d'ouvrir la conversation dans $app"); return }
            val tail = tail8(op.phoneNumber)
            val key = f.body.trim().take(32)
            val amountTxt = op.amount.toLong().toString()
            val screenH = ctx.resources.displayMetrics.heightPixels
            var target: UssdAccessibilityService.ScreenText? = null
            var texts: List<UssdAccessibilityService.ScreenText> = emptyList()
            var clicked = false
            val until2 = System.currentTimeMillis() + SCREEN_WAIT_MS
            while (System.currentTimeMillis() < until2) {
                delay(700)
                if (svc.foregroundPackage() != app) continue
                texts = svc.readScreenTexts()
                val cands = texts.filter { it.text.contains(key) || (it.text.filter { c -> c.isDigit() }.contains(tail) && isConfirmation(it.text)) }
                val hit = (cands.filter { it.text.trim() == f.body.trim() }.takeIf { it.isNotEmpty() }
                    ?: cands.filter { !hasRef(f.body) || hasRef(it.text) }.takeIf { it.isNotEmpty() }
                    ?: cands).maxByOrNull { it.rect.bottom }   // le plus récent est en bas
                // Conversation réellement ouverte : champ de saisie présent. Sinon c'est la
                // LISTE des conversations (aperçu tronqué) : on ouvre la conversation.
                if (!svc.hasEditableField()) {
                    if (hit != null && !clicked) { clicked = svc.tapForProof(hit.node); if (clicked) log("📷 Liste des conversations : ouverture de la conversation") }
                    continue
                }
                // Message affiché EN ENTIER : plusieurs lignes, montant présent dans le texte.
                if (hit != null && hit.rect.height() >= screenH * 0.045f &&
                    hit.text.replace(Regex("[\\s\\u00A0.,]"), "").contains(amountTxt)) { target = hit; break }
            }
            val fg = svc.foregroundPackage()
            if (target == null) { log("📷 Conversation non affichée correctement ($fg)"); send(op, null, fg, "La conversation du SMS de confirmation ne s'est pas affichée correctement ($fg) — aucune capture envoyée"); return }
            delay(500)

            // 3) capture
            val shot = suspendCancellableCoroutine<Bitmap?> { cont -> svc.captureScreen { b -> if (cont.isActive) cont.resume(b) } }
            if (shot == null) { send(op, null, fg, "Capture d'écran refusée par le téléphone"); return }

            // 4) floutage : solde + autres messages ; cadre autour du message
            val bmp = shot.copy(Bitmap.Config.ARGB_8888, true)
            val tr = Rect(target.rect)
            val sm = SOLDE_PHRASE.find(target.text)
            var soldeOk = sm == null
            if (sm != null) {
                val st = sm.range.first; val len = sm.range.last - st + 1
                val rects = svc.charRects(target.node, st, len)
                if (rects.isNotEmpty()) {
                    // Une bande par ligne, couvrant seulement les caractères du solde.
                    val lines = mutableListOf<Rect>()
                    for (r in rects.sortedBy { it.top }) {
                        val cy = r.centerY()
                        val ln = lines.firstOrNull { cy in it.top..it.bottom }
                        if (ln != null) ln.union(r) else lines.add(Rect(r))
                    }
                    lines.forEach { u -> pixelate(bmp, Rect(u.left - 6, u.top - 4, u.right + 6, u.bottom + 4)) }
                } else {
                    // Repli : lignes estimées (≈ 36 caractères par ligne) de la phrase du solde.
                    val lines = maxOf(1, Math.round(target.text.length / 36f))
                    val lineH = tr.height() / lines.toFloat()
                    val l1 = minOf(lines - 1, (st / 36f).toInt()); val l2 = minOf(lines - 1, ((st + len) / 36f).toInt())
                    pixelate(bmp, Rect(tr.left, (tr.top + l1 * lineH).toInt(), tr.right, (tr.top + (l2 + 1) * lineH).toInt()))
                }
                soldeOk = true
            }
            for (t in texts) {
                if (t.node == target.node) continue
                if (t.text.length < 20) continue                      // heures, libellés courts : gardés
                if (Rect.intersects(t.rect, tr)) continue
                pixelate(bmp, t.rect)                                  // autres messages (autres clients)
            }
            frame(bmp, tr)
            val ok = send(op, jpeg(bmp), fg, null)
            log(if (ok) "📷 Vraie capture du SMS envoyée${if (soldeOk) "" else " (solde non repéré)"}" else "📷 Échec d'envoi de la capture SMS")
        } catch (e: Exception) {
            try { send(op, null, "", "Erreur capture SMS : ${e.message}") } catch (_: Exception) {}
        } finally {
            // Ne jamais laisser l'appli SMS au premier plan : le prochain USSD ne doit
            // lire que sa propre fenêtre.
            if (opened) { delay(300); withContext(Dispatchers.Main) { restore(ctx, svc, prevPkg) } }
        }
    }

    private fun pixelate(bmp: Bitmap, r0: Rect) {
        val r = Rect(r0); if (!r.intersect(0, 0, bmp.width, bmp.height) || r.width() < 2 || r.height() < 2) return
        val band = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
        val tiny = Bitmap.createScaledBitmap(band, maxOf(1, r.width() / 28), maxOf(1, r.height() / 28), true)
        val big = Bitmap.createScaledBitmap(tiny, r.width(), r.height(), true)
        Canvas(bmp).drawBitmap(big, null, r, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    private fun frame(bmp: Bitmap, row: Rect) {
        val stroke = maxOf(4f, bmp.width * 0.005f)
        val m = bmp.width * 0.018f + stroke
        val r = RectF(maxOf(stroke, row.left - m), maxOf(stroke, row.top - m), minOf(bmp.width - stroke, row.right + m), minOf(bmp.height - stroke, row.bottom + m))
        Canvas(bmp).drawRoundRect(r, 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = Color.rgb(255, 120, 0) })
    }

    private fun jpeg(bmp: Bitmap): String {
        val w = 720
        val out = if (bmp.width > w) Bitmap.createScaledBitmap(bmp, w, (bmp.height * w.toFloat() / bmp.width).toInt(), true) else bmp
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 85, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
