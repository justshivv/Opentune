package com.opentune.data.telegram

/** Where connecting Telegram is, as the sign-in page shows it. */
sealed interface TelegramState {
    /** This app has no Telegram client (the TV and watch apps), or this phone can't load it. */
    data object Unavailable : TelegramState
    /** No API ID and hash yet: the first step. */
    data object NeedsKeys : TelegramState
    /** Telegram is opening its database or reaching its servers. */
    data object Starting : TelegramState
    data object EnterPhone : TelegramState
    data class EnterCode(val viaTelegram: Boolean, val length: Int, val nextInSeconds: Int, val canResend: Boolean) : TelegramState
    data class EnterPassword(val hint: String) : TelegramState
    data class ScanQr(val link: String) : TelegramState
    /** The number has no Telegram account. */
    data object NoAccount : TelegramState
    /** Telegram wants a step only its own apps can take. */
    data object FinishInTelegram : TelegramState
    data class Ready(val name: String) : TelegramState
    data object SigningOut : TelegramState
}

/** Something that went wrong with the last step, in terms the page can say plainly. */
sealed interface TelegramProblem {
    data object WrongCode : TelegramProblem
    data object CodeExpired : TelegramProblem
    data object WrongPassword : TelegramProblem
    data object BadPhoneNumber : TelegramProblem
    /** The API ID and hash weren't accepted. */
    data object BadKeys : TelegramProblem
    /** Too many tries: Telegram asks to wait [seconds] before the next. */
    data class FloodWait(val seconds: Int) : TelegramProblem
    data object Network : TelegramProblem
    /** The keys couldn't be kept sealed on this phone, so they weren't kept at all. */
    data object CantStoreKeys : TelegramProblem
    data class Other(val message: String) : TelegramProblem
}

internal object TelegramAuth {
    /** The page's step for TDLib's. */
    fun stateOf(auth: TgAuth, name: String?): TelegramState = when (auth) {
        TgAuth.WaitParameters, TgAuth.Closed, TgAuth.Closing -> TelegramState.Starting
        TgAuth.WaitPhoneNumber -> TelegramState.EnterPhone
        is TgAuth.WaitCode -> TelegramState.EnterCode(auth.viaTelegram, auth.length, auth.nextInSeconds, auth.canResend)
        is TgAuth.WaitPassword -> TelegramState.EnterPassword(auth.hint)
        is TgAuth.WaitQr -> TelegramState.ScanQr(auth.link)
        TgAuth.WaitRegistration -> TelegramState.NoAccount
        TgAuth.WaitOther -> TelegramState.FinishInTelegram
        TgAuth.Ready -> TelegramState.Ready(name.orEmpty())
        TgAuth.LoggingOut -> TelegramState.SigningOut
    }

    /** FLOOD_WAIT_120, FLOOD_PREMIUM_WAIT_30, "Too Many Requests: retry after 120". */
    private val WAIT = Regex("""(?:WAIT_|retry after )(\d+)""")

    /** What [error] means for the listener. The message is matched by Telegram's own error names. */
    fun problemOf(error: Throwable): TelegramProblem {
        if (error is java.io.IOException) return TelegramProblem.Network
        if (error !is TgError) return TelegramProblem.Other(error.javaClass.simpleName)
        val m = error.message
        WAIT.find(m)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { error.code == 429 || "FLOOD" in m || "retry after" in m }
            ?.let { return TelegramProblem.FloodWait(it) }
        return when {
            error.code == 429 -> TelegramProblem.FloodWait(0)
            "PHONE_CODE_INVALID" in m || "PHONE_CODE_EMPTY" in m || "CODE_INVALID" in m -> TelegramProblem.WrongCode
            "PHONE_CODE_EXPIRED" in m || "CODE_EXPIRED" in m -> TelegramProblem.CodeExpired
            "PASSWORD_HASH_INVALID" in m || "PASSWORD_INVALID" in m -> TelegramProblem.WrongPassword
            "PHONE_NUMBER_INVALID" in m || "PHONE_NUMBER_BANNED" in m || "PHONE_NUMBER_FLOOD" in m -> TelegramProblem.BadPhoneNumber
            "API_ID_INVALID" in m || "API_ID_PUBLISHED_FLOOD" in m || "API_HASH" in m -> TelegramProblem.BadKeys
            // TDLib's own answers when a request can't reach Telegram.
            "Connection" in m || "network" in m.lowercase() || error.code == 500 && "Request aborted" in m -> TelegramProblem.Network
            else -> TelegramProblem.Other(m)
        }
    }

    /**
     * A phone number as Telegram takes it: digits with a leading +, spaces, dashes, dots and
     * brackets dropped. Null when it can't be one.
     */
    fun normalizePhone(text: String): String? {
        val trimmed = text.trim()
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length !in 7..15) return null
        if (trimmed.any { !it.isDigit() && it !in " +-(). " }) return null
        return "+$digits"
    }

    /** A login code: its digits, or null. */
    fun normalizeCode(text: String): String? = text.filter { it.isDigit() }.takeIf { it.length in 3..8 }
}
