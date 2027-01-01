package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneWindowLayer
import me.rerere.rikkahub.phoneuse.PhoneWindowSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneUsePolicyTest {
    @Test
    fun `read only actions are automatic`() {
        listOf("observe", "screenshot", "list_apps", "wait").forEach { action ->
            val result = classifyPhoneUseAction(args(action))
            assertEquals(action, PhoneUsePolicyTier.READ_ONLY, result.tier)
            assertFalse(result.needsHostApproval)
        }
    }

    @Test
    fun `ordinary actions require confirmation`() {
        listOf("tap", "swipe", "type", "press", "open_app", "click", "gesture").forEach { action ->
            assertEquals(PhoneUsePolicyTier.CONFIRMATION, classifyPhoneUseAction(args(action)).tier)
        }
    }

    @Test
    fun `unknown action and missing action fail closed`() {
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseAction(args("explode")).tier)
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseAction(buildJsonObject { }).tier)
        assertTrue(classifyPhoneUseAction(args("explode")).mustHandBack)
        assertFalse(classifyPhoneUseAction(args("explode")).needsHostApproval)
    }

    @Test
    fun `password fields always hand back`() {
        val screen = screen(
            element = PhoneElement(
                index = 0, className = "EditText", label = "Password", resourceId = "password_field",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true, password = true, inputType = "password",
            ),
        )
        assertEquals(
            PhoneUseSensitiveReason.PASSWORD,
            classifyPhoneUseRequest(args("type"), screen).reason,
        )
    }

    @Test
    fun `otp fields always hand back`() {
        val screen = screen(
            element = PhoneElement(
                index = 0, className = "EditText", label = "Verification code", resourceId = "otp_code",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true,
            ),
        )
        assertEquals(PhoneUseSensitiveReason.OTP, classifyPhoneUseScreen(screen).reason)
    }

    @Test
    fun `payment and system authorization screens hand back`() {
        val payment = screen(label = "Confirm payment")
        assertEquals(PhoneUseSensitiveReason.PAYMENT, classifyPhoneUseScreen(payment).reason)

        val system = screen(
            label = "Allow access",
            packageName = "com.android.permissioncontroller",
            windowType = PhoneLayerPolicy.TYPE_SYSTEM,
        )
        assertEquals(PhoneUseSensitiveReason.SYSTEM_AUTHORIZATION, classifyPhoneUseScreen(system).reason)
    }

    @Test
    fun `sensitive screen cannot be bypassed by a prior confirmation`() {
        val screen = screen(label = "Enter payment password")
        val decision = classifyPhoneUseRequest(args("tap"), screen)
        assertEquals(PhoneUsePolicyTier.HAND_BACK, decision.tier)
        assertTrue(decision.mustHandBack)
    }

    @Test
    fun `ordinary click labels are not payment or password false positives`() {
        val screen = screen(label = "Click to continue")
        val decision = classifyPhoneUseRequest(args("tap"), screen)
        assertEquals(PhoneUsePolicyTier.CONFIRMATION, decision.tier)
        assertEquals(null, decision.reason)
    }

    @Test
    fun `chrome and ordinary settings are not system authorization surfaces`() {
        listOf("com.android.chrome", "com.android.settings", "com.example.permissionmanager").forEach { packageName ->
            val decision =
                classifyPhoneUseScreen(screen(label = "Unlock article permission", packageName = packageName))
            assertEquals(PhoneUsePolicyTier.CONFIRMATION, decision.tier)
            assertEquals(null, decision.reason)
        }
    }

    @Test
    fun `known OEM authorization packages hand back even with application windows`() {
        val oemPackages = listOf("com.miui.securitycenter", "com.coloros.safecenter", "com.vivo.permissionmanager")
        oemPackages.forEach { packageName ->
            val decision = classifyPhoneUseScreen(
                screen(
                    label = "Allow access",
                    packageName = packageName,
                    windowType = PhoneLayerPolicy.TYPE_APPLICATION
                ),
            )
            assertEquals(PhoneUseSensitiveReason.SYSTEM_AUTHORIZATION, decision.reason)
            assertTrue(decision.mustHandBack)
        }
    }

    @Test
    fun `missing screen or identity fails closed except for a confirmed initial app launch`() {
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseRequest(args("tap"), null).tier)
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseRequest(args("observe"), null).tier)
        assertTrue(classifyPhoneUseRequest(args("open_app"), null).needsHostApproval)
        val missing = screen().copy(packageName = null, appLabel = null, packages = emptySet(), truncated = true)
        for (action in listOf("observe", "screenshot", "tap", "open_app")) {
            assertTrue(action, classifyPhoneUseRequest(args(action), missing).mustHandBack)
        }
    }

    @Test
    fun `only text observation can use partial evidence`() {
        for (partial in listOf(
            screen().copy(truncated = true),
            screen().copy(omittedCoveredCount = 1, keyboardVisible = true),
            screen().copy(truncated = true, omittedCoveredCount = 2),
        )) {
            assertTrue(classifyPhoneUseRequest(args("observe"), partial).isReadOnly)
            for (action in listOf("screenshot", "tap", "type", "swipe", "open_app", "press")) {
                val decision = classifyPhoneUseRequest(args(action), partial)
                assertEquals(action, PhoneUsePolicyTier.UNKNOWN, decision.tier)
                assertFalse(action, decision.needsHostApproval)
                assertTrue(action, decision.mustHandBack)
            }
        }
    }

    @Test
    fun `sensitive evidence takes precedence over truncation and occlusion`() {
        for (label in listOf("Password", "Verification code", "Confirm payment", "Lock screen")) {
            val screen = screen(label = label).copy(truncated = true, omittedCoveredCount = 2)
            assertTrue(classifyPhoneUseRequest(args("observe"), screen).isReadOnly)
            for (action in listOf("screenshot", "type", "tap", "open_app")) {
                val decision = classifyPhoneUseRequest(args(action), screen)
                assertEquals(action, PhoneUsePolicyTier.HAND_BACK, decision.tier)
                assertFalse(action, decision.needsHostApproval)
            }
        }
    }

    @Test
    fun `covered nodes still contribute sensitive evidence without blocking ordinary covered text`() {
        val ordinary = screen().elements.single().copy(covered = true)
        assertTrue(classifyPhoneUseRequest(args("screenshot"), screen(element = ordinary)).isReadOnly)
        for (node in listOf(ordinary.copy(password = true), ordinary.copy(label = "Verification code 123456"))) {
            val screen = screen(element = node)
            assertTrue(classifyPhoneUseRequest(args("observe"), screen).isReadOnly)
            for (action in listOf("screenshot", "tap", "open_app")) {
                assertEquals(action, PhoneUsePolicyTier.HAND_BACK, classifyPhoneUseRequest(args(action), screen).tier)
            }
        }
    }

    @Test
    fun `protected keys skip confirmation even on an ordinary screen`() {
        for (key in listOf("lock_screen", "POWER_DIALOG", "accessibility_shortcut")) {
            val input = buildJsonObject {
                put("action", "press")
                put("key", key)
            }
            val decision = classifyPhoneUseRequest(input, screen())
            assertFalse(key, decision.needsHostApproval)
            assertTrue(key, decision.mustHandBack)
        }
    }

    @Test
    fun `read only remains available for observing a sensitive screen`() {
        val screen = screen(label = "Enter verification code")
        assertEquals(PhoneUsePolicyTier.READ_ONLY, classifyPhoneUseRequest(args("observe"), screen).tier)
    }

    @Test
    fun `screenshot of every sensitive screen is handed back`() {
        val sensitiveScreens = listOf(
            screen(label = "Password"),
            screen(label = "Enter verification code"),
            screen(label = "Confirm payment"),
            screen(
                label = "Allow access",
                packageName = "com.android.permissioncontroller",
                windowType = PhoneLayerPolicy.TYPE_SYSTEM,
            ),
            screen(label = "Unlock", packageName = "com.android.systemui"),
        )

        sensitiveScreens.forEach { sensitiveScreen ->
            val decision = classifyPhoneUseRequest(args("screenshot"), sensitiveScreen)
            assertEquals(PhoneUsePolicyTier.HAND_BACK, decision.tier)
            assertTrue(decision.mustHandBack)
        }

        val unknown = classifyPhoneUseRequest(
            args("screenshot"),
            screen().copy(packageName = null, appLabel = null, packages = emptySet()),
        )
        assertEquals(PhoneUsePolicyTier.UNKNOWN, unknown.tier)
        assertTrue(unknown.mustHandBack)
    }

    @Test
    fun `ordinary screenshot remains read only`() {
        val decision = classifyPhoneUseRequest(args("screenshot"), screen(label = "News"))
        assertEquals(PhoneUsePolicyTier.READ_ONLY, decision.tier)
        assertFalse(decision.mustHandBack)
    }

    @Test
    fun `screenshot with unknown screen evidence is handed back`() {
        val decision = classifyPhoneUseRequest(args("screenshot"), null)
        assertEquals(PhoneUsePolicyTier.UNKNOWN, decision.tier)
        assertEquals(PhoneUseSensitiveReason.UNKNOWN_SCREEN, decision.reason)
        assertTrue(decision.mustHandBack)
    }

    @Test
    fun `approval summary redacts typed text`() {
        val summary = phoneUseApprovalSummary(
            "{\"action\":\"type\",\"text\":\"secret-otp-123456\",\"element\":2}",
        )
        assertTrue(summary.contains("text redacted"))
        assertTrue(summary.contains("element #2"))
        assertFalse(summary.contains("secret-otp-123456"))
    }

    @Test
    fun `approval summary preserves labels and submit behavior`() {
        val summary = phoneUseApprovalSummary(
            "{\"action\":\"type\",\"text\":\"秘密\",\"element\":2,\"label\":\"搜索\",\"app\":\"浏览器\",\"submit\":true}",
        )
        assertTrue(summary.contains("搜索"))
        assertTrue(summary.contains("浏览器"))
        assertTrue(summary.contains("submit=true"))
        assertFalse(summary.contains("秘密"))
    }

    @Test
    fun `approval summary excludes echoed input and unexpected output fields`() {
        val summary = phoneUseApprovalSummary(
            """{"action":"type","element":1,"label":"包含秘密","text":"秘密","submit":true,"output":"raw OCR"}""",
        )
        assertTrue(summary.contains("element #1"))
        assertTrue(summary.contains("submit=true"))
        assertFalse(summary.contains("秘密"))
        assertFalse(summary.contains("raw OCR"))
    }

    @Test
    fun `approval summary fails closed for unknown actions`() {
        assertEquals(
            "phone_use action requires confirmation",
            phoneUseApprovalSummary("{\"action\":\"explode\",\"text\":\"secret\"}"),
        )
    }

    private fun args(action: String) = buildJsonObject { put("action", action) }

    private fun screen(
        label: String = "Continue",
        packageName: String = "com.example.app",
        element: PhoneElement = PhoneElement(
            index = 0, className = "Button", label = label, resourceId = null,
            left = 0, top = 0, right = 100, bottom = 100, clickable = true, editable = false,
            scrollable = false, checked = null, focused = false,
        ),
        windowType: Int? = null,
    ) = PhoneScreen(
        packageName = packageName,
        appLabel = "Example",
        packages = setOf(packageName),
        width = 1080,
        height = 2400,
        keyboardVisible = false,
        elements = listOf(element),
        truncated = false,
        windows = windowType?.let {
            listOf(
                PhoneWindowLayer(
                    PhoneWindowSnapshot(
                        id = 1,
                        type = it,
                        layer = 1,
                        packageName = packageName,
                        title = label,
                        focused = true,
                        active = true,
                        bounds = PhoneBounds(0, 0, 1080, 2400),
                    ),
                    z = 0,
                    covered = false,
                ),
            )
        }.orEmpty(),
    )
}
