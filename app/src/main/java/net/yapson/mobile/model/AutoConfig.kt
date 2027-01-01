package net.yapson.mobile.model

/** Réglages d'auto-dépôt renvoyés par GET /api/android/auto-config. */
data class AutoConfig(
    val enabled: Boolean = false,
    val simSlot: Int = 0,
    val destination: String = "",
    val intervalSec: Int = 60,
    val minAmount: Int = 10,
    val maxAmount: Int = 0,
    val probeAmount: Int = 200,
    val ntfyTopic: String = "",
    val smsSender: String = "+454",
    // "transfert" (historique) ou "retrait" : un agent lance le retrait, cet
    // appareil ne fait que le valider (#120# + code secret).
    val mode: String = "transfert",
    val retraitMin: Int = 50000,
    val retraitFeePct: Double = 1.0,
    val retraitDelaySec: Int = 15,
    val retraitSpacingSec: Int = 180
)
