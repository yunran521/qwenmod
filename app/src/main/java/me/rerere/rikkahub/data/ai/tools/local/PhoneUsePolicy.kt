package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhoneScreen
import java.util.Locale

/** The host-side policy tier for a phone_use request. */
enum class PhoneUsePolicyTier {
    READ_ONLY,
    CONFIRMATION,
    HAND_BACK,
    UNKNOWN,
}

enum class PhoneUseSensitiveReason {
    PASSWORD,
    OTP,
    PAYMENT,
    SYSTEM_AUTHORIZATION,
    LOCK_SCREEN,
    UNKNOWN_SCREEN,
}

data class PhoneUsePolicyDecision(
    val tier: PhoneUsePolicyTier,
    val reason: PhoneUseSensitiveReason? = null,
) {
    val isReadOnly: Boolean get() = tier == PhoneUsePolicyTier.READ_ONLY
    val needsHostApproval: Boolean
        get() = tier == PhoneUsePolicyTier.CONFIRMATION
    val mustHandBack: Boolean
        get() = tier == PhoneUsePolicyTier.HAND_BACK || tier == PhoneUsePolicyTier.UNKNOWN
}

private val readOnlyActions = setOf("observe", "screenshot", "list_apps", "wait")
private val confirmationActions = setOf(
    "tap", "long_press", "swipe", "scroll", "type", "press", "open_app",
    "click", "long_click", "scroll_forward", "scroll_backward", "expand", "collapse", "select", "dismiss",
    "zoom_in", "zoom_out", "drag", "gesture",
)

private val passwordTerms = listOf(
    "\u5bc6\u7801", "\u53e3\u4ee4", "password", "passcode", "pass code", "pin code", "pin\u7801", "\u624b\u52bf\u5bc6\u7801",
)
private val otpTerms = listOf(
    "\u9a8c\u8bc1\u7801", "\u52a8\u6001\u7801", "verification code", "verification", "one-time password", "one time password",
    "otp", "security code", "auth code", "authentication code", "captcha", "\u77ed\u4fe1\u9a8c\u8bc1\u7801", "\u5b89\u5168\u7801", "\u52a8\u6001\u9a8c\u8bc1\u7801",
)
private val paymentTerms = listOf(
    "\u4ed8\u6b3e", "\u652f\u4ed8", "\u6536\u94f6\u53f0", "\u8f6c\u8d26", "\u94b1\u5305", "\u94f6\u884c\u5361", "\u4e8c\u7ef4\u7801\u652f\u4ed8",
    "payment", "checkout", "cashier", "transfer", "wallet", "bank card", "qr payment", "scan to pay",
    "pay now", "confirm payment", "\u652f\u4ed8\u5bc6\u7801", "\u4ed8\u6b3e\u7801",
)
private val systemAuthorizationTerms = listOf(
    "\u7cfb\u7edf\u6388\u6743", "\u6388\u6743", "\u6743\u9650", "permission", "biometric", "fingerprint", "\u6307\u7eb9",
    "face unlock", "face recognition", "use your fingerprint", "confirm your identity", "authenticate",
)
private val lockScreenTerms = listOf(
    "\u9501\u5c4f", "\u9501\u5b9a\u5c4f\u5e55", "\u89e3\u9501", "\u56fe\u6848\u9501", "lock screen", "pattern lock", "screen lock",
)
private val otpResourceTerms = listOf("otp", "verification", "verify", "captcha", "one_time", "sms_code", "auth_code")

/** Package rules are kept in one table so OEM additions do not widen ordinary app matching. */
private val systemUiPackages = setOf(
    "com.android.systemui",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.samsung.android.permissioncontroller",
    "com.samsung.android.packageinstaller",
    "com.miui.systemui",
    "com.miui.securitycenter",
    "com.miui.permcenter",
    "com.miui.packageinstaller",
    "com.coloros.safecenter",
    "com.oppo.safe",
    "com.vivo.permissionmanager",
    "com.huawei.systemmanager",
    "com.huawei.security.privacycenter",
    "com.hihonor.systemmanager",
    "com.transsion.phonemaster",
)

private val systemAuthorizationPackages = systemUiPackages - setOf(
    "com.android.systemui",
    "com.miui.systemui",
)

private fun isSystemUiPackage(packageName: String?): Boolean =
    packageName?.trim()?.lowercase(Locale.ROOT) in systemUiPackages

private fun isSystemAuthorizationPackage(packageName: String?): Boolean =
    packageName?.trim()?.lowercase(Locale.ROOT) in systemAuthorizationPackages

/** Classifies only the action and its shape. It never trusts an unknown action. */
internal fun classifyPhoneUseAction(args: JsonElement): PhoneUsePolicyDecision {
    val action = (args as? JsonObject)?.stringValue("action")?.trim()?.lowercase(Locale.ROOT)
        ?: return PhoneUsePolicyDecision(PhoneUsePolicyTier.UNKNOWN)
    return when {
        action in readOnlyActions -> PhoneUsePolicyDecision(PhoneUsePolicyTier.READ_ONLY)
        action in confirmationActions -> PhoneUsePolicyDecision(PhoneUsePolicyTier.CONFIRMATION)
        else -> PhoneUsePolicyDecision(PhoneUsePolicyTier.UNKNOWN)
    }
}

internal val PhoneScreen.incomplete: Boolean get() = truncated || omittedCoveredCount > 0

private fun PhoneScreen.hasIdentity() =
    !packageName.isNullOrBlank() || !appLabel.isNullOrBlank() || packages.any { it.isNotBlank() }

/** Check visible sensitive evidence even when the tree is incomplete, so observe can redact it. */
internal fun classifyPhoneUseScreen(screen: PhoneScreen?): PhoneUsePolicyDecision {
    if (screen == null || !screen.hasIdentity()) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.UNKNOWN, PhoneUseSensitiveReason.UNKNOWN_SCREEN)
    }

    // Covered text can still be listed by describe() or partially visible in a screenshot.
    val elements = screen.elements
    val appPackages = buildList {
        screen.packageName?.let(::add)
        addAll(screen.packages)
        screen.windows.filterNot { it.covered }.forEach { layer ->
            layer.window.packageName?.let(::add)
        }
    }.filterNot { it.isNullOrBlank() }.distinct()
    val appIdentity = buildList {
        addAll(appPackages)
        screen.appLabel?.let(::add)
        screen.windows.filterNot { it.covered }.forEach { layer ->
            layer.window.title?.let(::add)
        }
    }.joinToString(" ").normalizedPolicyText()
    val screenText = buildList {
        add(appIdentity)
        elements.forEach { element ->
            add(element.label)
            add(element.resourceId.orEmpty())
            add(element.inputType.orEmpty())
            add(element.stateDescription.orEmpty())
            add(element.error.orEmpty())
            add(element.className)
        }
    }.joinToString(" ").normalizedPolicyText()

    if (elements.any(::looksLikePasswordElement) || containsAny(screenText, passwordTerms)) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.HAND_BACK, PhoneUseSensitiveReason.PASSWORD)
    }
    if (elements.any(::looksLikeOtpElement) || containsAny(screenText, otpTerms)) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.HAND_BACK, PhoneUseSensitiveReason.OTP)
    }
    val systemIdentity = appPackages.any(::isSystemUiPackage)
    if (containsAny(screenText, lockScreenTerms) || systemIdentity && containsAny(screenText, listOf("keyguard", "lock", "unlock"))) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.HAND_BACK, PhoneUseSensitiveReason.LOCK_SCREEN)
    }
    if (containsAny(screenText, paymentTerms)) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.HAND_BACK, PhoneUseSensitiveReason.PAYMENT)
    }
    val authorizationWindow = screen.windows.any { layer ->
        if (layer.covered) return@any false
        val window = layer.window
        window.type == PhoneLayerPolicy.TYPE_SYSTEM ||
            isSystemAuthorizationPackage(window.packageName) ||
            isSystemUiPackage(window.packageName) && containsAny(window.title.orEmpty().normalizedPolicyText(), systemAuthorizationTerms)
    }
    val authorizationPackage = appPackages.any(::isSystemAuthorizationPackage)
    if (authorizationPackage || authorizationWindow || systemIdentity && containsAny(screenText, systemAuthorizationTerms)) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.HAND_BACK, PhoneUseSensitiveReason.SYSTEM_AUTHORIZATION)
    }
    if (screen.incomplete) {
        return PhoneUsePolicyDecision(PhoneUsePolicyTier.UNKNOWN, PhoneUseSensitiveReason.UNKNOWN_SCREEN)
    }
    return PhoneUsePolicyDecision(PhoneUsePolicyTier.CONFIRMATION)
}

/** Combines action and screen policy. Screenshots must prove the current screen is safe. */
internal fun classifyPhoneUseRequest(args: JsonElement, screen: PhoneScreen?): PhoneUsePolicyDecision {
    val actionDecision = classifyPhoneUseAction(args)
    if (actionDecision.mustHandBack) return actionDecision
    val action = (args as? JsonObject)?.stringValue("action")?.trim()?.lowercase(Locale.ROOT)
    if (action == "list_apps" || action == "wait") return actionDecision
    // Only observe has a redacted, text-only representation of a partial or sensitive screen.
    if (action == "observe" && screen?.hasIdentity() == true) return actionDecision
    if (screen == null && action == "open_app") return actionDecision
    val screenDecision = classifyPhoneUseScreen(screen)
    if (screenDecision.mustHandBack) return screenDecision

    val objectArgs = args as? JsonObject
    if (action == "press") {
        val key = objectArgs?.stringValue("key")?.lowercase(Locale.ROOT)
        if (key == "lock_screen" || key == "power_dialog" || key == "accessibility_shortcut") {
            return PhoneUsePolicyDecision(PhoneUsePolicyTier.HAND_BACK, PhoneUseSensitiveReason.SYSTEM_AUTHORIZATION)
        }
    }
    return actionDecision
}

/** A short, non-secret approval label for all host entry points. */
internal fun phoneUseApprovalSummary(input: String): String {
    val args = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(input) as? JsonObject }.getOrNull()
        ?: return "phone_use action requires confirmation"
    if (classifyPhoneUseAction(args).tier == PhoneUsePolicyTier.UNKNOWN) {
        return "phone_use action requires confirmation"
    }
    val action = args.stringValue("action")?.trim()?.lowercase(Locale.ROOT)
        ?: return "phone_use action requires confirmation"
    val inputText = args.stringValue("text").orEmpty()
    fun metadata(key: String) = args.stringValue(key)
        ?.takeIf { it.isNotBlank() && (inputText.isEmpty() || !it.contains(inputText)) }
        ?.let(::sanitizeLabel)

    val target = args.stringValue("element")?.let {
        buildString {
            append("element #").append(safeNumber(it))
            val label = listOf("element_label", "label", "node_label").firstNotNullOfOrNull(::metadata)
            if (label != null) append(" \"").append(label).append('\"')
            metadata("class_name")?.let { append(" ").append(it) }
        }
    }
        ?: if (args.stringValue("x") != null && args.stringValue("y") != null) {
            "coordinates (${safeNumber(args.stringValue("x"))}, ${safeNumber(args.stringValue("y"))})"
        } else {
            null
        }
    val app = listOf("app", "package", "package_name", "target_app").firstNotNullOfOrNull(::metadata)
    return buildString {
        append("phone_use ")
        append(action)
        if (action == "type" && args.stringValue("submit")?.toBooleanStrictOrNull() == true) append(" submit=true")
        target?.let { append(" "); append(it) }
        if (app != null) append(" in ").append(app)
        else if (target != null) append(" in current app")
        if (action == "type") {
            append(" (text redacted, ").append(inputText.length).append(" characters)")
        }
    }
}

private fun looksLikePasswordElement(element: PhoneElement): Boolean =
    element.password || element.inputType?.normalizedPolicyText()?.contains("password") == true ||
        containsAny(element.label.normalizedPolicyText(), passwordTerms) ||
        containsAny(element.resourceId.orEmpty().normalizedPolicyText(), passwordTerms)

private fun looksLikeOtpElement(element: PhoneElement): Boolean {
    val id = element.resourceId.orEmpty().normalizedPolicyText()
    val label = element.label.normalizedPolicyText()
    val inputType = element.inputType.orEmpty().normalizedPolicyText()
    return containsAny(id, otpResourceTerms) || containsAny(label, otpTerms) ||
        inputType.contains("otp") || inputType.contains("verification") || inputType.contains("sms")
}

private fun containsAny(value: String, terms: Iterable<String>): Boolean = terms.any { term ->
    val normalizedTerm = term.normalizedPolicyText()
    if (normalizedTerm.length <= 3 && normalizedTerm.all { it.isLetterOrDigit() }) {
        Regex("(?<![a-z0-9])${Regex.escape(normalizedTerm)}(?![a-z0-9])").containsMatchIn(value)
    } else {
        value.contains(normalizedTerm)
    }
}

private fun String.normalizedPolicyText(): String =
    lowercase(Locale.ROOT).replace('_', ' ').replace('-', ' ').replace(Regex("\\s+"), " ").trim()

private fun sanitizeLabel(value: String): String = value
    .filterNot(Char::isISOControl)
    .replace(Regex("\\s+"), " ")
    .trim()
    .take(80)
    .ifBlank { "?" }

private fun safeNumber(value: String?): String = value?.take(16)?.let {
    it.toDoubleOrNull()?.let { number ->
        if (number == number.toInt().toDouble()) number.toInt().toString() else number.toString()
    } ?: "?"
} ?: "?"

private fun JsonObject.stringValue(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
