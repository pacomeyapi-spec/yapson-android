package net.yapson.mobile.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.yapson.mobile.api.ApiClient
import net.yapson.mobile.utils.Prefs

class NotificationListenerService : NotificationListenerService() {

    private val TAG = "WaveListener"
    private val scope = CoroutineScope(Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return

        // Vérifier si c'est un package Wave surveillé
        val wavePackages = Prefs.wavePackages.split(",").map { it.trim() }
        // Toute application Wave (Wave Perso Côte d'Ivoire compris), en plus de la liste réglée.
        if (!wavePackages.contains(pkg) && !pkg.contains("wave", ignoreCase = true)) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString() ?: ""
        // Texte COMPLET : la notification « Transfert réussi! » tient sur plusieurs lignes
        // (montant, destinataire et numéro, frais, référence) ; android.text n'a que la 1re.
        val big = extras.getCharSequence("android.bigText")?.toString()
        val lines = extras.getCharSequenceArray("android.textLines")?.joinToString("\n") { it.toString() }
        val short = extras.getCharSequence("android.text")?.toString()
        val text = listOf(big, lines, short).firstOrNull { !it.isNullOrBlank() } ?: ""

        if (text.isBlank()) return

        Log.d(TAG, "Notification Wave: [$pkg] $title | $text")
        // Mémorisé pour la preuve d'un transfert Wave (texte complet, même si la notification est effacée ensuite).
        net.yapson.mobile.utils.WaveNotifStore.add(title, text, sbn.postTime)

        // Envoyer au backend
        scope.launch {
            val opId = Prefs.currentOperationId.ifBlank { null }
            val success = ApiClient.sendNotification(opId, pkg, title, text)
            Log.d(TAG, "Notif envoyée: $success")
        }
    }
}
