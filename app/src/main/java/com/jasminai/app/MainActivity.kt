

fun sendMessage(rawMessage: String) {
    val message = rawMessage.trim()
    if (message.isEmpty() || busy) return

    lines.add(ChatLine(true, message))
    input = ""
    busy = true
    speaking = false
    listening = false
    jasminState = JasminState.THINKING
    status = "JASMIN IS THINKING"
    voiceError = ""
    speechRecognizerError = ""
    selectedTab = "Chat"

    scope.launch {
        try {
            val normalized = message.lowercase()
            val service = JasminAccessibilityService.instance

            val tapMatch = Regex(
                """(?:tap|ট্যাপ)\s+(\d{1,4})\s*[, ]\s*(\d{1,4})""",
                RegexOption.IGNORE_CASE
            ).find(message)

            val downCommands = listOf(
                "নিচে স্ক্রল করো",
                "নিচে স্ক্রল কর",
                "স্ক্রল নিচে",
                "নিচে নামাও",
                "scroll down"
            )

            val upCommands = listOf(
                "উপরে স্ক্রল করো",
                "উপরে স্ক্রল কর",
                "স্ক্রল উপরে",
                "উপরে ওঠাও",
                "scroll up"
            )

            val controlReply: String? = when {
                tapMatch != null -> {
                    if (service == null) {
                        "Jasmin Accessibility চালু নেই। Settings থেকে চালু করো।"
                    } else {
                        val x = tapMatch.groupValues[1].toFloat()
                        val y = tapMatch.groupValues[2].toFloat()

                        if (service.tapScreen(x, y)) {
                            "Tap নির্দেশ পাঠানো হয়েছে।"
                        } else {
                            "Tap নির্দেশ পাঠানো যায়নি।"
                        }
                    }
                }

                downCommands.any { normalized.contains(it) } -> {
                    if (service == null) {
                        "Jasmin Accessibility চালু নেই। Settings থেকে চালু করো।"
                    } else if (service.scrollDown()) {
                        "স্ক্রিন নিচে স্ক্রল করার নির্দেশ পাঠানো হয়েছে।"
                    } else {
                        "নিচে স্ক্রল করার নির্দেশ পাঠানো যায়নি।"
                    }
                }

                upCommands.any { normalized.contains(it) } -> {
                    if (service == null) {
                        "Jasmin Accessibility চালু নেই। Settings থেকে চালু করো।"
                    } else if (service.scrollUp()) {
                        "স্ক্রিন উপরে স্ক্রল করার নির্দেশ পাঠানো হয়েছে।"
                    } else {
                        "উপরে স্ক্রল করার নির্দেশ পাঠানো যায়নি।"
                    }
                }

                else -> null
            }

            val answer = if (controlReply != null) {
                controlReply
            } else {
                val requestMessage = if (isScreenQuestion(message)) {

                    val screenText = try {
                        JasminAccessibilityService.instance
                            ?.readScreen()
                            .orEmpty()
                            .take(12000)
                    } catch (_: Exception) {
                        ""
                    }

                    if (screenText.isNotBlank()) {
                        """
                        The user is asking about their phone screen.

                        SCREEN CONTENT:
                        $screenText

                        USER QUESTION:
                        $message

                        Answer the user's question using the screen content.
                        Do not read the screen content aloud.
                        Do not repeat all screen text unnecessarily.
                        If the information is unavailable, say so honestly.
                        """.trimIndent()
                    } else {
                        """
                        The user is asking about their phone screen,
                        but no screen text is available.

                        Tell the user that Jasmin could not access the
                        screen text. Ask them to enable Jasmin AI
                        Accessibility permission and open the target
                        app or page again.

                        USER QUESTION:
                        $message
                        """.trimIndent()
                    }
                } else {
                    message
                }

                chatRequest(requestMessage)
            }

            lines.add(ChatLine(false, answer))

            if (answer.startsWith("Connection error")) {
                status = "BACKEND CONNECTION ERROR"
                jasminState = JasminState.ERROR
            } else if (voiceEnabled) {
                status = "JASMIN IS SPEAKING"
                jasminState = JasminState.SPEAKING
                speaking = true

                val error = speakRequest(context, answer)

                speaking = false

                if (error == null) {
                    status = "VOICE COMPLETED"
                    jasminState = JasminState.IDLE
                    voiceError = ""
                } else {
                    status = "VOICE ERROR"
                    jasminState = JasminState.ERROR
                    voiceError = error
                }
            } else {
                status = "RESPONSE RECEIVED"
                jasminState = JasminState.IDLE
            }
        } catch (e: Exception) {
            status = "RESPONSE ERROR"
            jasminState = JasminState.ERROR
        } finally {
            speaking = false
            busy = false

            if (latestContinuousMode.value) {
                delay(800)
                if (latestContinuousMode.value) {
                    startListeningRef.value?.invoke()
                }
            }
        }
    }
}
