package com.voicechat.assistant.realtime.tools

/**
 * True only when a user turn explicitly confirms the pending phone action.
 * "Call Parents" is answered with a prompt ending in "confirm call", so the
 * reply must carry that phrase: filler words around it ("yes, confirm the
 * call please") are tolerated, a bare "yes" is not.
 */
internal fun isPhoneConfirmation(input: String, whatsapp: Boolean): Boolean {
    val phrase = if (whatsapp) "open whatsapp draft" else "confirm call"
    val reply = input.trim().lowercase()
        .trimEnd('.', '!', '?')
        .removePrefix("yes, ").removePrefix("yes ")
        .removePrefix("yeah, ").removePrefix("yeah ")
        .removePrefix("ok, ").removePrefix("okay, ")
        .replace(" the ", " ")
        .removeSuffix(" please")
    return reply == phrase
}
