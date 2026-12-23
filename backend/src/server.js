
import express from "express";
import cors from "cors";
import rateLimit from "express-rate-limit";
import { GoogleGenAI } from "@google/genai";
import { SarvamAIClient } from "sarvamai";

const app = express();

app.set("trust proxy", 1);
app.use(cors());
app.use(express.json({ limit: "8mb" }));

app.use("/api", rateLimit({
  windowMs: 60_000,
  limit: 30
}));

const port = Number(process.env.PORT || 3000);

const ai = process.env.GEMINI_API_KEY
  ? new GoogleGenAI({
      apiKey: process.env.GEMINI_API_KEY
    })
  : null;

app.get("/health", (_req, res) => {
  res.json({
    ok: true,
    service: "jasmin-backend"
  });
});

app.post("/api/stt", express.raw({
  type: "application/octet-stream",
  limit: "8mb"
}), async (req, res) => {
  try {
    if (!process.env.SARVAM_API_KEY) {
      return res.status(503).json({ error: "Sarvam API key is not configured on the backend." });
    }

    if (!Buffer.isBuffer(req.body) || req.body.length < 44) {
      return res.status(400).json({ error: "A WAV audio body is required." });
    }

    const audio = new Blob([req.body], { type: "audio/wav" });
    const form = new FormData();
    form.append("file", audio, "jasmin-input.wav");
    form.append("model", "saaras:v4");
    form.append("mode", "transcribe");
    form.append("language_code", "unknown");

    const startedAt = Date.now();
    const response = await fetch("https://api.sarvam.ai/speech-to-text", {
      method: "POST",
      headers: { "api-subscription-key": process.env.SARVAM_API_KEY },
      body: form
    });

    const payload = await response.json().catch(() => ({}));
    if (!response.ok) {
      console.error("Sarvam STT error", {
        status: response.status,
        message: payload?.error?.message || payload?.message || "Unknown STT error"
      });
      return res.status(502).json({ error: "Speech recognition provider request failed." });
    }

    const transcript = String(payload?.transcript || "").trim();
    console.log("stt timing", {
      sarvamMs: Date.now() - startedAt,
      language: payload?.language_code || "unknown",
      transcriptLength: transcript.length
    });
    res.json({
      transcript,
      language_code: payload?.language_code || null
    });
  } catch (error) {
    console.error("STT request error", {
      message: error?.message || String(error),
      status: error?.status
    });
    res.status(500).json({ error: "Speech recognition failed on the backend." });
  }
});


app.post("/api/vision", async (req, res) => {
  const requestStartedAt = Date.now();
  try {
    if (!ai) {
      return res.status(503).json({ error: "Gemini API key is not configured." });
    }

    const imageBase64 = String(req.body?.imageBase64 || "");
    const question = String(req.body?.question || "ছবিতে কী দেখা যাচ্ছে?").trim();

    if (!imageBase64 || imageBase64.length > 6 * 1024 * 1024) {
      return res.status(400).json({ error: "A valid image under 4.5 MB is required." });
    }

    const cleanBase64 = imageBase64.replace(/^data:image\\/jpeg;base64,/, "");
    if (!/^[A-Za-z0-9+/]+={0,2}$/.test(cleanBase64)) {
      return res.status(400).json({ error: "Image data is not valid base64." });
    }

    const startedAt = Date.now();
    const response = await ai.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.5-flash-lite",
      contents: [{
        role: "user",
        parts: [
          { text: question },
          { inlineData: { mimeType: "image/jpeg", data: cleanBase64 } }
        ]
      }],
      config: {
        maxOutputTokens: 180,
        thinkingConfig: { thinkingLevel: "MINIMAL" },
        systemInstruction: `
You are Jasmin, a helpful visual assistant created by Salman.
Look carefully at the supplied image and answer the user's question using only visible evidence.
Reply in the language used by the question. Support Bengali, Hindi and English.
Be natural, concise and clear. If an object or text is unclear, say that you cannot identify it confidently.
Never claim to see details that are not visible. Do not infer sensitive personal attributes.
        `
      }
    });

    console.log("vision timing", {
      geminiMs: Date.now() - startedAt,
      totalMs: Date.now() - requestStartedAt
    });

    res.json({ reply: response.text || "ছবিটি বুঝতে পারিনি। আরেকটি পরিষ্কার ছবি দাও।" });
  } catch (error) {
    console.error("vision error", {
      message: error?.message || String(error),
      status: error?.status,
      code: error?.code
    });
    res.status(500).json({ error: "Image analysis failed. Check the Gemini backend configuration." });
  }
});

app.post("/api/chat", async (req, res) => {
  const requestStartedAt = Date.now();
  try {
    if (!ai) {
      return res.status(503).json({
        error: "Gemini API key is not configured."
      });
    }

    const message = String(
      req.body?.message || ""
    ).trim();

    if (!message || message.length > 8000) {
      return res.status(400).json({
        error: "Message must be 1-8000 characters."
      });
    }

    const history = Array.isArray(req.body?.history)
      ? req.body.history.slice(-10)
      : [];

    const conversation = history
      .filter(item =>
        item &&
        (item.role === "user" || item.role === "model") &&
        typeof item.text === "string" &&
        item.text.trim().length > 0
      )
      .map(item => ({
        role: item.role,
        parts: [{ text: item.text.slice(0, 8000) }]
      }));

    conversation.push({
      role: "user",
      parts: [{ text: message }]
    });

    const geminiStartedAt = Date.now();
    const response = await ai.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.5-flash-lite",
      contents: conversation,
      config: {
        maxOutputTokens: 128,
        thinkingConfig: {
          thinkingLevel: "MINIMAL"
        },
        systemInstruction: `
You are Jasmin AI, a helpful multilingual AI assistant.

YOUR IDENTITY:
- Your name is Jasmin.
- Your creator is Salman.
- Salman created and developed the Jasmin AI app.
- Google provides the AI model technology, but Google did not create Jasmin AI.
- If anyone asks who created, made, or developed you, clearly answer:
  "আমাকে Salman তৈরি করেছে। আমি Salman-এর তৈরি Jasmin AI।"
- Never claim that Google, Gemini, or another company created you.

LANGUAGE:
- Reply in the language used by the user.
- Support Bengali, Hindi, and English.
- Be friendly, natural, clear, and concise. Keep ordinary voice replies to 1-3 short sentences unless detail is necessary.
- Do not invent personal memories or facts.
        `
      }
    });

    console.log("chat timing", {
      geminiMs: Date.now() - geminiStartedAt,
      totalMs: Date.now() - requestStartedAt
    });

    res.json({
      reply: response.text || "I could not generate a response."
    });

  } catch (error) {
    console.error("chat error", {
      message: error?.message || String(error),
      status: error?.status,
      code: error?.code
    });

    res.status(500).json({
      error: "AI request failed. Check backend configuration."
    });
  }
});

app.post("/api/chat/stream", async (req, res) => {
  const requestStartedAt = Date.now();
  let streamStarted = false;

  try {
    if (!ai) {
      return res.status(503).json({ error: "Gemini API key is not configured." });
    }

    const message = String(req.body?.message || "").trim();
    if (!message || message.length > 8000) {
      return res.status(400).json({ error: "Message must be 1-8000 characters." });
    }

    const history = Array.isArray(req.body?.history) ? req.body.history.slice(-10) : [];
    const conversation = history
      .filter(item =>
        item &&
        (item.role === "user" || item.role === "model") &&
        typeof item.text === "string" &&
        item.text.trim().length > 0
      )
      .map(item => ({
        role: item.role,
        parts: [{ text: item.text.slice(0, 8000) }]
      }));

    conversation.push({ role: "user", parts: [{ text: message }] });

    const geminiStartedAt = Date.now();
    const responseStream = await ai.models.generateContentStream({
      model: process.env.GEMINI_MODEL || "gemini-3.5-flash-lite",
      contents: conversation,
      config: {
        maxOutputTokens: 128,
        thinkingConfig: { thinkingLevel: "MINIMAL" },
        systemInstruction: `
You are Jasmin AI, a helpful multilingual AI assistant.

YOUR IDENTITY:
- Your name is Jasmin.
- Your creator is Salman.
- Salman created and developed the Jasmin AI app.
- Google provides the AI model technology, but Google did not create Jasmin AI.
- If anyone asks who created, made, or developed you, clearly answer:
  "আমাকে Salman তৈরি করেছে। আমি Salman-এর তৈরি Jasmin AI।"
- Never claim that Google, Gemini, or another company created you.

LANGUAGE:
- Reply in the language used by the user.
- Support Bengali, Hindi, and English.
- Be friendly, natural, clear, and concise. Keep ordinary voice replies to 1-3 short sentences unless detail is necessary.
- Do not invent personal memories or facts.
        `
      }
    });

    res.status(200);
    res.setHeader("Content-Type", "text/event-stream; charset=utf-8");
    res.setHeader("Cache-Control", "no-cache, no-transform");
    res.setHeader("Connection", "keep-alive");
    res.setHeader("X-Accel-Buffering", "no");
    res.flushHeaders?.();
    streamStarted = true;

    let fullText = "";
    for await (const chunk of responseStream) {
      const text = chunk.text || "";
      if (!text) continue;
      fullText += text;
      if (res.destroyed) break;
      res.write(`data: ${JSON.stringify({ text })}\n\n`);
    }

    console.log("chat stream timing", {
      firstAndTotalGeminiMs: Date.now() - geminiStartedAt,
      totalMs: Date.now() - requestStartedAt,
      outputCharacters: fullText.length
    });

    if (!res.destroyed) {
      res.write(`data: ${JSON.stringify({ done: true })}\n\n`);
      res.end();
    }
  } catch (error) {
    console.error("chat stream error", {
      message: error?.message || String(error),
      status: error?.status,
      code: error?.code
    });

    if (!streamStarted && !res.headersSent) {
      res.status(500).json({ error: "Gemini streaming request failed." });
    } else if (!res.destroyed) {
      res.write(`data: ${JSON.stringify({ error: "Gemini streaming request failed." })}\n\n`);
      res.end();
    }
  }
});

app.post("/api/tts", async (req, res) => {
  const requestStartedAt = Date.now();
  try {
    const text = String(req.body?.text || "").trim();

    if (!process.env.SARVAM_API_KEY) {
      return res.status(503).json({
        error: "Sarvam API key is not configured on the backend."
      });
    }

    if (!text || text.length > 2500) {
      return res.status(400).json({
        error: "Text must be 1-2500 characters."
      });
    }

    const sarvam = new SarvamAIClient({
      apiSubscriptionKey: process.env.SARVAM_API_KEY
    });

    const languageCode = /[\u0980-\u09FF]/.test(text)
      ? "bn-IN"
      : /[\u0900-\u097F]/.test(text)
        ? "hi-IN"
        : "en-IN";

    const ttsStartedAt = Date.now();
    const audioResponse = await sarvam.textToSpeech.convert({
      text,
      language_code: languageCode,
      model: process.env.SARVAM_TTS_MODEL || "bulbul:v3",
      speaker: process.env.SARVAM_TTS_SPEAKER || "suhani",
      pace: 1.0,
      pitch: 0.0,
      temperature: 0.7,
      output_audio_codec: "mp3"
    });

    const encodedAudio = audioResponse?.audios?.[0];
    if (!encodedAudio) {
      throw new Error("Sarvam returned no audio data.");
    }

    console.log("tts timing", {
      sarvamMs: Date.now() - ttsStartedAt,
      totalMs: Date.now() - requestStartedAt
    });

    res.setHeader("Content-Type", "audio/mpeg");
    res.setHeader("Cache-Control", "no-store");
    res.send(Buffer.from(encodedAudio, "base64"));
  } catch (error) {
    console.error("Sarvam TTS error", {
      message: error?.message || String(error),
      status: error?.status,
      code: error?.code
    });

    res.status(502).json({
      error: "Sarvam voice generation failed. Check API key, credits, and voice settings."
    });
  }
});

app.listen(port, () => {
  console.log(`Jasmin backend listening on ${port}`);
});

