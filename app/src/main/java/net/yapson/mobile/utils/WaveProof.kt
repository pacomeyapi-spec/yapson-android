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
import kotlin.coroutines.resume

/**
 * Preuve d'un transfert Wave fait par USSD. AUCUN appui dans Wave : on lit seulement
 * l'écran et on fait une capture, comme les boutons de capture du téléphone.
 *
 * Image envoyée :
 *  1. l'écran ENTIER de Wave Perso, solde et QR floutés, la transaction (« À <nom>
 *     <numéro> −<montant>F » + sa date) ENCADRÉE d'un trait (ligne d'origine, sans fond) ;
 *  2. dessous, le texte de la notification Wave tel quel (sans la ligne du solde) :
 *     montant, nom, numéro, date, frais, référence Wave.
 * Ligne introuvable : capture floutée sans cadre. Wave pas à l'écran : le texte seul.
 * Rien : la raison de l'absence (alerte côté serveur).
 */
object WaveProof {

    // Ancienne capture (secours) : bande solde + QR à flouter (fractions de hauteur).
    private const val BAND_TOP = 0.085f
    private const val BAND_BOTTOM = 0.365f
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
            // 2) repères de l'écran (lecture seule) puis la capture
            val lay = svc.readWaveLayout(tail)
            val shot = suspendCancellableCoroutine<Bitmap?> { cont -> svc.captureScreen { b -> if (cont.isActive) cont.resume(b) } }
            if (shot == null) {
                sendBoxOnly(op, notif, notifText, fg, log) ?: ApiClient.sendProof(op.id, null, fg, "Capture d'écran refusée par le téléphone", notifText, notifAt)
                return
            }
            val row = lay.row
            val blurTo = lay.blurBottom?.takeIf { it > shot.height * 0.15f && it < shot.height * 0.6f }
            val rowOk = row != null && row.bottom <= shot.height && row.top > (blurTo ?: (shot.height * BAND_BOTTOM).toInt())
            val screen = redact(shot, blurTo)
            if (rowOk) frame(screen, row!!)
            val parts = mutableListOf(screen)
            if (notif != null) parts.add(notifBox(notifText ?: "", screen.width))
            val img = stack(parts)
            val ok = ApiClient.sendProof(op.id, toJpegBase64(img), fg, null, notifText, notifAt, rowOk)
            log(if (ok) "📷 Preuve envoyée${if (rowOk) "" else " (ligne non trouvée)"}${if (notif != null) "" else " (sans notification)"}" else "📷 Échec d'envoi de la preuve")
        } catch (e: Exception) {
            try { ApiClient.sendProof(op.id, null, "", "Erreur capture : ${e.message}") } catch (_: Exception) {}
        }
    }

    /** Sans capture possible : l'encadré de la notification seul, s'il existe. */
    private fun sendBoxOnly(op: Operation, notif: WaveNotifStore.Notif?, notifText: String?, fg: String, log: (String) -> Unit): Boolean? {
        if (notif == null) return null
        val ok = ApiClient.sendProof(op.id, toJpegBase64(notifBox(notifText ?: "", 1080)), fg, null, notifText, notif.at, false)
        log(if (ok) "📷 Preuve envoyée (notification seule)" else "📷 Échec d'envoi de la preuve")
        return ok
    }

    /** Encadre la transaction d'un trait orange (sans fond : la ligne reste d'origine). */
    private fun frame(bmp: Bitmap, row: Rect) {
        // Le cadre passe AUTOUR du texte (marges), jamais dessus : nom, numéro, montant et date restent lisibles.
        val stroke = maxOf(4f, bmp.width * 0.005f)
        val mx = bmp.width * 0.022f + stroke
        val my = bmp.height * 0.010f + stroke
        val r = RectF(
            maxOf(stroke, row.left - mx), maxOf(stroke, row.top - my),
            minOf(bmp.width - stroke, row.right + mx), minOf(bmp.height - stroke, row.bottom + my)
        )
        Canvas(bmp).drawRoundRect(r, 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = Color.rgb(255, 120, 0) })
    }

    /** Texte de la notification Wave, tel quel (sans la ligne du solde). */
    private fun notifBox(text: String, width: Int): Bitmap {
        val w = width.coerceIn(600, 1440)
        val pad = (w * 0.045f).toInt()
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 24, 31); textSize = w * 0.038f }
        val inner = w - pad * 3
        val bl = StaticLayout.Builder.obtain(text, 0, text.length, body, inner).setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.15f).build()
        val hgt = pad + bl.height + pad
        val bmp = Bitmap.createBitmap(w, hgt, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(242, 246, 250))
        c.drawRect(0f, 0f, (pad / 3).toFloat(), hgt.toFloat(), Paint().apply { color = Color.rgb(29, 200, 238) })
        c.save(); c.translate((pad * 2).toFloat(), pad.toFloat()); bl.draw(c); c.restore()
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

    /** Floute solde + QR (pixellisation forte), le reste intact. */
    private fun redact(src: Bitmap, blurBottom: Int? = null): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        val w = bmp.width; val h = bmp.height
        // du dessous de la barre d'état jusqu'au bas de la carte QR (lu à l'écran), sinon bande fixe
        val top = (h * (if (blurBottom != null) 0.045f else BAND_TOP)).toInt()
        val bottom = if (blurBottom != null) minOf(h, blurBottom + (h * 0.012f).toInt()) else (h * BAND_BOTTOM).toInt()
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
