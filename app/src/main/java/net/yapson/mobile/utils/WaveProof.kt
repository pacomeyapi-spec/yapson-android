package net.yapson.mobile.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import net.yapson.mobile.api.ApiClient
import net.yapson.mobile.model.Operation
import net.yapson.mobile.service.UssdAccessibilityService
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Preuve d'un transfert Wave fait par USSD : vraie capture de l'écran de Wave Perso,
 * laissé ouvert sur le téléphone. AUCUNE action n'est faite dans Wave (ni appui, ni
 * lecture de ses éléments) : on photographie l'écran tel qu'il est, comme avec les
 * boutons de capture du téléphone.
 *
 * Avant l'envoi au serveur, deux zones sont floutées : le SOLDE et le QR CODE
 * (bande horizontale réglée sur l'accueil de Wave Perso). Le reste de l'image est
 * d'origine : nouvelle ligne « À <nom> <numéro> −<montant>F », date et heure.
 */
object WaveProof {

    // Bande à flouter, en fraction de la hauteur d'écran (accueil Wave Perso,
    // relevé sur Samsung A15 1080×2340 : solde ≈ 0,09–0,14 ; carte QR ≈ 0,155–0,36).
    private const val BAND_TOP = 0.085f
    private const val BAND_BOTTOM = 0.365f
    // Attente après le succès : Wave met sa liste à jour et la bannière se replie.
    private const val WAIT_MS = 8_000L

    private val WAVE_OK = Regex("envoy[ée]\\s*!?.{0,80}?recevra", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** Transfert Wave confirmé par l'écran « Envoyé! … recevra … F » ? */
    fun shouldCapture(op: Operation, finalText: String): Boolean =
        op.operator.equals("WAVE", ignoreCase = true) && WAVE_OK.containsMatchIn(finalText)

    /** Capture, floute et envoie la preuve (ou la raison de son absence). Ne lève jamais. */
    suspend fun captureAndSend(op: Operation, log: (String) -> Unit) {
        try {
            delay(WAIT_MS)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                ApiClient.sendProof(op.id, null, "", "Capture impossible : Android 11 minimum"); return
            }
            val svc = UssdAccessibilityService.instance
            if (svc == null) { ApiClient.sendProof(op.id, null, "", "Service d'accessibilité Yapson inactif"); return }
            val fg = svc.foregroundPackage()
            if (!fg.contains("wave", ignoreCase = true)) {
                log("📷 Preuve non prise : Wave n'est pas à l'écran ($fg)")
                ApiClient.sendProof(op.id, null, fg, "Wave Perso n'était pas ouvert à l'écran"); return
            }
            val shot = suspendCancellableCoroutine<Bitmap?> { cont -> svc.captureScreen { b -> if (cont.isActive) cont.resume(b) } }
            if (shot == null) { ApiClient.sendProof(op.id, null, fg, "Capture d'écran refusée par le téléphone"); return }
            val img = redact(shot)
            val b64 = toJpegBase64(img)
            val ok = ApiClient.sendProof(op.id, b64, fg, null)
            log(if (ok) "📷 Preuve envoyée" else "📷 Échec d'envoi de la preuve")
        } catch (e: Exception) {
            try { ApiClient.sendProof(op.id, null, "", "Erreur capture : ${e.message}") } catch (_: Exception) {}
        }
    }

    /** Floute la bande solde + QR (pixellisation forte), le reste reste intact. */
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
        out.compress(Bitmap.CompressFormat.JPEG, 78, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
