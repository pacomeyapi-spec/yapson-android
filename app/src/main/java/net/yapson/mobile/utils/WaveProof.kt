package net.yapson.mobile.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import net.yapson.mobile.api.ApiClient
import net.yapson.mobile.model.Operation
import net.yapson.mobile.service.UssdAccessibilityService
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Preuve d'un transfert Wave fait par USSD. AUCUN appui dans Wave : on lit seulement
 * l'écran et on fait une capture, comme les boutons de capture du téléphone.
 *
 * Image envoyée :
 *  1. la LIGNE de la transaction dans l'historique de Wave Perso (« À <nom> <numéro>
 *     −<montant>F »), retrouvée par le numéro, surlignée, avec 2 lignes de contexte ;
 *     le solde et le QR ne sont jamais dans le recadrage ;
 *  2. dessous, un encadré « Notification Wave reçue sur le téléphone » avec le texte
 *     complet de la notification (sans la ligne du solde) : montant, nom, numéro,
 *     date, frais, référence Wave.
 * Si la ligne est introuvable : l'encadré seul. Si rien : ancienne capture floutée,
 * ou la raison de l'absence (alerte côté serveur).
 */
object WaveProof {

    // Ancienne capture (secours) : bande solde + QR à flouter (fractions de hauteur).
    private const val BAND_TOP = 0.085f
    private const val BAND_BOTTOM = 0.365f
    // Le recadrage ne remonte jamais au-dessus de cette hauteur (solde et QR exclus).
    private const val MIN_CROP_TOP = 0.40f
    private const val NOTIF_WAIT_MS = 10_000L   // attente max de la notification Wave
    private const val AFTER_NOTIF_MS = 1_500L   // Wave met sa liste à jour
    private const val NO_NOTIF_EXTRA_MS = 0L

    private val WAVE_OK = Regex("envoy[ée]\\s*!?.{0,80}?recevra", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SOLDE_LINE = Regex("solde", RegexOption.IGNORE_CASE)

    /** Transfert Wave confirmé par l'écran « Envoyé! … recevra … F » ? */
    fun shouldCapture(op: Operation, finalText: String): Boolean =
        op.operator.equals("WAVE", ignoreCase = true) && WAVE_OK.containsMatchIn(finalText)

    private fun tail8(phone: String): String = phone.filter { it.isDigit() }.takeLast(8)

    /** Texte de la notification sans la ligne du solde. */
    fun cleanNotif(n: WaveNotifStore.Notif): String {
        val lines = (n.title + "\n" + n.text).lines().map { it.trim() }.filter { it.isNotEmpty() && !SOLDE_LINE.containsMatchIn(it) }
        return lines.distinct().joinToString("\n")
    }

    /** Capture et envoie la preuve (ou la raison de son absence). Ne lève jamais. */
    suspend fun captureAndSend(op: Operation, log: (String) -> Unit) {
        try {
            val t0 = System.currentTimeMillis() - 60_000L
            val tail = tail8(op.phoneNumber)
            // 1) la notification Wave de CE transfert (texte complet)
            var notif: WaveNotifStore.Notif? = null
            val until = System.currentTimeMillis() + NOTIF_WAIT_MS
            while (System.currentTimeMillis() < until) {
                notif = WaveNotifStore.find(tail, t0)
                if (notif != null) break
                delay(300)
            }
            delay(if (notif != null) AFTER_NOTIF_MS else NO_NOTIF_EXTRA_MS)
            val notifText = notif?.let { cleanNotif(it) }
            val notifAt = notif?.at ?: 0L

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                sendBoxOnly(op, notif, notifText, "", log) ?: ApiClient.sendProof(op.id, null, "", "Capture impossible : Android 11 minimum", notifText, notifAt)
                return
            }
            val svc = UssdAccessibilityService.instance
            if (svc == null) {
                sendBoxOnly(op, notif, notifText, "", log) ?: ApiClient.sendProof(op.id, null, "", "Service d'accessibilité Yapson inactif", notifText, notifAt)
                return
            }
            val fg = svc.foregroundPackage()
            if (!fg.contains("wave", ignoreCase = true)) {
                log("📷 Wave n'est pas à l'écran ($fg)")
                sendBoxOnly(op, notif, notifText, fg, log) ?: ApiClient.sendProof(op.id, null, fg, "Wave Perso n'était pas ouvert à l'écran", notifText, notifAt)
                return
            }
            // 2) la ligne de l'historique (lecture seule) puis la capture
            val row = svc.findRowBounds(tail)
            val shot = suspendCancellableCoroutine<Bitmap?> { cont -> svc.captureScreen { b -> if (cont.isActive) cont.resume(b) } }
            if (shot == null) {
                sendBoxOnly(op, notif, notifText, fg, log) ?: ApiClient.sendProof(op.id, null, fg, "Capture d'écran refusée par le téléphone", notifText, notifAt)
                return
            }
            val parts = mutableListOf<Bitmap>()
            val rowOk = row != null && row.bottom <= shot.height && row.top >= (shot.height * MIN_CROP_TOP).toInt() - row.height()
            if (rowOk) parts.add(cropRow(shot, row!!))
            if (notif != null) parts.add(notifBox(notif, notifText ?: "", if (parts.isNotEmpty()) parts[0].width else shot.width))
            val img = when {
                parts.isNotEmpty() -> stack(parts)
                else -> redact(shot) // secours : ancienne capture floutée
            }
            val ok = ApiClient.sendProof(op.id, toJpegBase64(img), fg, null, notifText, notifAt, rowOk)
            log(if (ok) "📷 Preuve envoyée${if (rowOk) "" else " (ligne non trouvée)"}${if (notif != null) "" else " (sans notification)"}" else "📷 Échec d'envoi de la preuve")
        } catch (e: Exception) {
            try { ApiClient.sendProof(op.id, null, "", "Erreur capture : ${e.message}") } catch (_: Exception) {}
        }
    }

    /** Sans capture possible : l'encadré de la notification seul, s'il existe. */
    private fun sendBoxOnly(op: Operation, notif: WaveNotifStore.Notif?, notifText: String?, fg: String, log: (String) -> Unit): Boolean? {
        if (notif == null) return null
        val ok = ApiClient.sendProof(op.id, toJpegBase64(notifBox(notif, notifText ?: "", 1080)), fg, null, notifText, notif.at, false)
        log(if (ok) "📷 Preuve envoyée (notification seule)" else "📷 Échec d'envoi de la preuve")
        return ok
    }

    /** Recadre sur la ligne (+2 lignes au-dessus en contexte), surligne la ligne. */
    private fun cropRow(shot: Bitmap, row: Rect): Bitmap {
        val h = shot.height; val w = shot.width
        val rh = maxOf(row.height(), (h * 0.03f).toInt())
        val minTop = (h * MIN_CROP_TOP).toInt()
        val top = maxOf(minTop, row.top - rh * 2).coerceAtMost(maxOf(0, row.top))
        val bottom = minOf(h, row.bottom + rh / 2)
        val out = Bitmap.createBitmap(shot, 0, top, w, maxOf(1, bottom - top)).copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val r = RectF(6f, (row.top - top).toFloat() - 4f, (w - 6).toFloat(), (row.bottom - top).toFloat() + 4f)
        c.drawRoundRect(r, 18f, 18f, Paint().apply { color = Color.argb(60, 255, 196, 0) })
        c.drawRoundRect(r, 18f, 18f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.rgb(255, 150, 0) })
        return out
    }

    /** Encadré lisible avec le texte de la notification Wave reçue. */
    private fun notifBox(n: WaveNotifStore.Notif, text: String, width: Int): Bitmap {
        val w = width.coerceIn(600, 1440)
        val pad = (w * 0.045f).toInt()
        val head = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(90, 100, 115); textSize = w * 0.030f }
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 24, 31); textSize = w * 0.038f }
        val quand = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.FRANCE).format(Date(n.at))
        val inner = w - pad * 3
        val hl = StaticLayout.Builder.obtain("Notification Wave reçue sur le téléphone · $quand", 0, ("Notification Wave reçue sur le téléphone · $quand").length, head, inner).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
        val bl = StaticLayout.Builder.obtain(text, 0, text.length, body, inner).setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.15f).build()
        val hgt = pad + hl.height + pad / 2 + bl.height + pad
        val bmp = Bitmap.createBitmap(w, hgt, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(242, 246, 250))
        c.drawRect(0f, 0f, (pad / 3).toFloat(), hgt.toFloat(), Paint().apply { color = Color.rgb(29, 200, 238) }) // liseré Wave
        c.save(); c.translate((pad * 2).toFloat(), pad.toFloat()); hl.draw(c); c.restore()
        c.save(); c.translate((pad * 2).toFloat(), (pad + hl.height + pad / 2).toFloat()); bl.draw(c); c.restore()
        return bmp
    }

    private fun stack(parts: List<Bitmap>): Bitmap {
        val w = parts.maxOf { it.width }
        val gap = 12
        val h = parts.sumOf { it.height } + gap * (parts.size - 1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out); c.drawColor(Color.WHITE)
        var y = 0
        for (p in parts) {
            val src = if (p.width == w) p else Bitmap.createScaledBitmap(p, w, (p.height * w.toFloat() / p.width).toInt(), true)
            c.drawBitmap(src, 0f, y.toFloat(), null); y += src.height + gap
        }
        return out
    }

    /** Secours : floute la bande solde + QR (pixellisation forte), le reste intact. */
    private fun redact(src: Bitmap): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        val w = bmp.width; val h = bmp.height
        val top = (h * BAND_TOP).toInt(); val bottom = (h * BAND_BOTTOM).toInt()
        if (bottom > top) {
            val band = Bitmap.createBitmap(bmp, 0, top, w, bottom - top)
            val tiny = Bitmap.createScaledBitmap(band, maxOf(1, w / 48), maxOf(1, (bottom - top) / 48), true)
            val blurred = Bitmap.createScaledBitmap(tiny, w, bottom - top, true)
            Canvas(bmp).drawBitmap(blurred, null, Rect(0, top, w, bottom), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return bmp
    }

    private fun toJpegBase64(bmp: Bitmap): String {
        val targetW = 720
        val out = if (bmp.width > targetW) Bitmap.createScaledBitmap(bmp, targetW, (bmp.height * targetW.toFloat() / bmp.width).toInt(), true) else bmp
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 82, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
