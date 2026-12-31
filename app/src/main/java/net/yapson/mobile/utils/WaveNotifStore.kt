package net.yapson.mobile.utils

/** Dernières notifications Wave reçues (texte complet), pour la preuve des transferts. */
object WaveNotifStore {
    data class Notif(val title: String, val text: String, val at: Long)
    private val items = ArrayDeque<Notif>()

    @Synchronized fun add(title: String, text: String, at: Long) {
        items.addLast(Notif(title, text, if (at > 0) at else System.currentTimeMillis()))
        while (items.size > 20) items.removeFirst()
    }

    /** Notification « envoyé » la plus récente, postée après [since], qui porte ces 8 chiffres. */
    @Synchronized fun find(tail8: String, since: Long): Notif? =
        items.lastOrNull { it.at >= since && (it.title + " " + it.text).filter { c -> c.isDigit() }.contains(tail8) && !Regex("re[çc]u", RegexOption.IGNORE_CASE).containsMatchIn(it.title + " " + it.text.take(40)) }
}
