package dev.ghostroute.app.core

/**
 * Recognises the block walls Meta shows when an account, IP or device gets flagged.
 * Kept pure so it can be unit tested without Android.
 */
object BanDetector {

    private val loginWallPaths = listOf(
        "/checkpoint/",
        "/checkpoint?",
        "checkpoint.blocked",
        "/recover/initiate",
        "/recover/",
        "/login/device-based/",
        "/two_step_verification",
        "/login/identify",
        "/accounts/login/device/",
        "/privacy/center/review_blocked",
        "/blocked",
        "/restricted"
    )

    private val rateLimitMarkers = listOf(
        "temporarily blocked",
        "you're temporarily blocked",
        "you’re temporarily blocked",
        "please try again later",
        "try again in a few minutes",
        "too many requests",
        "rate limit",
        "please wait a few minutes before you try again"
    )

    private val challengeMarkers = listOf(
        "confirm your identity",
        "confirm you're human",
        "security check",
        "help us confirm",
        "we need to verify",
        "enter the characters you see",
        "enter your password to continue",
        "suspicious activity",
        "unusual activity",
        "we detected unusual",
        "two-factor authentication required"
    )

    private val accountBlockMarkers = listOf(
        "your account has been locked",
        "your account has been suspended",
        "your account has been disabled",
        "we've suspended your account",
        "we suspended your account",
        "your account has been restricted",
        "you can't use this feature right now",
        "your access has been restricted",
        "account is disabled",
        "account has been deactivated",
        "we restricted your account",
        "permanently disabled"
    )

    private val networkBlockMarkers = listOf(
        "check your connection",
        "this content isn't available",
        "we can't load this page",
        "cannot be reached",
        "network error",
        "err_connection",
        "access denied"
    )

    /** Inspect a navigation URL: checkpoint/recover walls are a hard signal. */
    fun fromUrl(url: String, status: Int = 0): BanSignal {
        val lower = url.lowercase()
        if (status == 429) {
            return BanSignal(SignalKind.RATE_LIMIT, "HTTP 429 from $url")
        }
        val hit = loginWallPaths.firstOrNull { lower.contains(it) }
        if (hit != null && !lower.contains("/login/?next")) {
            return when {
                lower.contains("recover") -> BanSignal(
                    SignalKind.ACCOUNT_BLOCK,
                    "Account recovery wall: $hit",
                    requiresIdentitySwap = true
                )
                lower.contains("checkpoint") || lower.contains("verification") || lower.contains("identify") ->
                    BanSignal(SignalKind.CHALLENGE, "Checkpoint wall: $hit")
                else -> BanSignal(SignalKind.NETWORK_BLOCK, "Blocked path: $hit")
            }
        }
        return BanSignal(SignalKind.NONE, "")
    }

    /** Inspect visible page text. */
    fun fromText(text: String): BanSignal {
        val lower = text.lowercase().replace('\u2019', '\'')
        accountBlockMarkers.firstOrNull { lower.contains(it) }?.let {
            return BanSignal(
                SignalKind.ACCOUNT_BLOCK,
                "Account block text: \"$it\"",
                requiresIdentitySwap = true
            )
        }
        rateLimitMarkers.firstOrNull { lower.contains(it) }?.let {
            // A short cooldown is exit-IP territory, not an account death sentence.
            return BanSignal(SignalKind.RATE_LIMIT, "Rate limit text: \"$it\"", fatalForExit = true)
        }
        challengeMarkers.firstOrNull { lower.contains(it) }?.let {
            return BanSignal(SignalKind.CHALLENGE, "Challenge text: \"$it\"", fatalForExit = true)
        }
        networkBlockMarkers.firstOrNull { lower.contains(it) }?.let {
            return BanSignal(SignalKind.NETWORK_BLOCK, "Network block text: \"$it\"", fatalForExit = true)
        }
        return BanSignal(SignalKind.NONE, "")
    }

    /** Combine a URL check and a text check, keeping the most severe finding. */
    fun combine(url: String, text: String, status: Int = 0): BanSignal {
        val a = fromUrl(url, status)
        val b = fromText(text)
        val rank = mapOf(
            SignalKind.NONE to 0,
            SignalKind.NETWORK_BLOCK to 1,
            SignalKind.RATE_LIMIT to 2,
            SignalKind.CHALLENGE to 3,
            SignalKind.ACCOUNT_BLOCK to 4
        )
        return if (rank.getOrDefault(a.kind, 0) >= rank.getOrDefault(b.kind, 0)) a else b
    }

    /** Is this host one of the two targets we actively watch for block walls? */
    fun isWatchedHost(host: String): Boolean {
        val h = host.lowercase()
        return h.endsWith("facebook.com") || h.endsWith("fb.com") ||
            h.endsWith("instagram.com") || h.endsWith("cdninstagram.com") ||
            h.endsWith("meta.com")
    }
}
