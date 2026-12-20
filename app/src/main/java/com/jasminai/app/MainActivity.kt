

private suspend fun speakRequest(
    context: Context,
    text: String
): String? = withContext(Dispatchers.IO) {

    var audioFile: java.io.File? = null
    var connection: HttpURLConnection? = null

    try {
        val url = URL(
            "${BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')}/api/tts"
        )

        connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20000
            readTimeout = 90000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "audio/mpeg")
        }

        val escaped = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

        connection.outputStream.use { output ->
            output.write(
                "{\"text\":\"$escaped\"}".toByteArray(Charsets.UTF_8)
            )
        }

        val code = connection.responseCode

        if (code !in 200..299) {
            val error = connection.errorStream
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: "HTTP $code"

            return@withContext "Voice server error: $error"
        }

        val file = java.io.File.createTempFile(
            "jasmin_voice_",
            ".mp3",
            context.cacheDir
        )

        audioFile = file

        connection.inputStream.use { input ->
            file.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        connection.disconnect()
        connection = null

        withContext(Dispatchers.Main) {
            val player = MediaPlayer.create(
                context,
                Uri.fromFile(file)
            )

            if (player == null) {
                throw Exception("Could not load voice audio")
            }

            player.setOnCompletionListener {
                it.release()
                file.delete()
            }

            player.setOnErrorListener { mp, _, _ ->
                mp.release()
                file.delete()
                true
            }

            player.start()
        }

        null

    } catch (e: Exception) {
        "Voice error: ${e.message ?: "Voice playback failed"}"
    } finally {
        connection?.disconnect()
        audioFile?.let { file ->
            if (file.exists() && file.length() == 0L) {
                file.delete()
            }
        }
    }
}
