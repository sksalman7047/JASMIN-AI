
import express from "express";
import { createServer } from "node:http";
import { WebSocket, WebSocketServer } from "ws";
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

function getRequestGeminiClient(req) {
  const key = String(req.get("x-gemini-api-key") || "").trim();
  return key ? new GoogleGenAI({ apiKey: key }) : null;
}

app.post("/api/validate-gemini-key", async (req, res) => {
  const apiKey = String(req.body?.apiKey || "").trim();
  if (!apiKey || apiKey.length > 256) return res.status(400).json({ valid: false, error: "Google Gemini API Key ফাঁকা বা ভুল format-এর।" });
  try {
    const client = new GoogleGenAI({ apiKey });
    await client.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
      contents: "Reply with OK.",
      config: { maxOutputTokens: 2, thinkingConfig: { thinkingLevel: "MINIMAL" } }
    });
    return res.json({ valid: true });
  } catch (error) {
    const status = Number(error?.status || error?.code || 0);
    const invalid = status === 400 || status === 401 || status === 403;
    return res.status(invalid ? 401 : 502).json({
      valid: false,
      error: invalid ? "Google API Key গ্রহণ করেনি। AI Studio থেকে সঠিক Gemini API Key বসাও।" : "Google API Key যাচাই করার সময় Google-এর সঙ্গে সংযোগ হয়নি। পরে আবার চেষ্টা করো।"
    });
  }
});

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
    const requestAi = getRequestGeminiClient(req);
    if (!requestAi) {
      return res.status(503).json({ error: "Gemini API key is not configured." });
    }

    const imageBase64 = String(req.body?.imageBase64 || "");
    const question = String(req.body?.question || "ছবিতে কী দেখা যাচ্ছে?").trim();

    if (!imageBase64 || imageBase64.length > 6 * 1024 * 1024) {
      return res.status(400).json({ error: "A valid image under 4.5 MB is required." });
    }

    const cleanBase64 = imageBase64;
    if (!/^[A-Za-z0-9+/]+={0,2}$/.test(cleanBase64)) {
      return res.status(400).json({ error: "Image data is not valid base64." });
    }

    const startedAt = Date.now();
    const response = await requestAi.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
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
    const requestAi = getRequestGeminiClient(req);
    if (!requestAi) {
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
    const response = await requestAi.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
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
    const requestAi = getRequestGeminiClient(req);
    if (!requestAi) return res.status(401).json({ error: "Google Gemini API Key is required." });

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
    const responseStream = await requestAi.models.generateContentStream({
      model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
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
      pace: 1.15,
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

const httpServer = createServer(app);
const realtimeSttServer = new WebSocketServer({ noServer: true });
const voiceStreamServer = new WebSocketServer({ noServer: true });
const voiceStreamAttempts = new Map();

httpServer.on("upgrade", (request, socket, head) => {
  let pathname = "";
  try { pathname = new URL(request.url || "/", "http://localhost").pathname; }
  catch { socket.destroy(); return; }
  if (pathname === "/api/voice-stream") {
    const clientIp = String(request.headers["x-forwarded-for"] || request.socket.remoteAddress || "unknown").split(",")[0].trim();
    const now = Date.now();
    const recentAttempts = (voiceStreamAttempts.get(clientIp) || []).filter(timestamp => now - timestamp < 60000);
    if (recentAttempts.length >= 10) {
      socket.write("HTTP/1.1 429 Too Many Requests\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    recentAttempts.push(now);
    voiceStreamAttempts.set(clientIp, recentAttempts);
    if (voiceStreamAttempts.size > 1000) {
      for (const [ip, attempts] of voiceStreamAttempts) {
        if (!attempts.some(timestamp => now - timestamp < 60000)) voiceStreamAttempts.delete(ip);
      }
    }
    const geminiKey = String(request.headers["x-gemini-api-key"] || "").trim();
    if (!process.env.SARVAM_API_KEY || !geminiKey) {
      socket.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    const voiceAi = new GoogleGenAI({ apiKey: geminiKey });
    voiceStreamServer.handleUpgrade(request, socket, head, (client) => {
      let closed = false;
      let started = false;
      let fullText = "";
      let pendingText = "";
      let firstGeminiTokenMs = null;
      let firstTtsAudioMs = null;
      let audioChunkCount = 0;
      let totalAudioBytes = 0;
      let ttsConfigSentAt = null;
      let ttsSocket;
      let finalResolve;
      let finalError = null;
      let flushesSent = 0;
      let flushesReceived = 0;
      let generationFinished = false;
      const finalEvent = new Promise(resolve => { finalResolve = resolve; });
      const maybeFinishTts = () => {
        if (generationFinished && flushesReceived >= flushesSent) finalResolve();
      };
      const flushTts = () => {
        if (ttsSocket?.readyState === WebSocket.OPEN) {
          flushesSent += 1;
          ttsSocket.send(JSON.stringify({ type: "flush" }));
        }
      };
      const sendJson = value => {
        if (!closed && client.readyState === WebSocket.OPEN) client.send(JSON.stringify(value));
      };
      const sendTtsText = text => {
        const clean = text.trim();
        if (clean && ttsSocket?.readyState === WebSocket.OPEN) {
          ttsSocket.send(JSON.stringify({ type: "text", data: { text: clean } }));
        }
      };
      const runVoice = async payload => {
        try {
          const message = String(payload?.message || "").trim();
          if (!message || message.length > 8000) throw new Error("Message must be 1-8000 characters.");
          const history = Array.isArray(payload?.history) ? payload.history.slice(-6) : [];
          const conversation = history
            .filter(item => item && (item.role === "user" || item.role === "model") && typeof item.text === "string" && item.text.trim())
            .map(item => ({ role: item.role, parts: [{ text: item.text.slice(0, 8000) }] }));
          conversation.push({ role: "user", parts: [{ text: message }] });

          const startedAt = Date.now();
          // Start Gemini generation while Sarvam TTS is connecting to reduce startup wait.
          const responseStreamPromise = voiceAi.models.generateContentStream({
            model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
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
          const ttsModel = process.env.SARVAM_TTS_MODEL || "bulbul:v3";
          const ttsUrl = "wss://api.sarvam.ai/text-to-speech/ws?model=" + encodeURIComponent(ttsModel) + "&send_completion_event=true";
          ttsSocket = new WebSocket(ttsUrl, { headers: { "api-subscription-key": process.env.SARVAM_API_KEY } });
          const ttsOpenPromise = new Promise((resolve, reject) => {
            const timer = setTimeout(() => reject(new Error("Sarvam TTS connection timed out.")), 12000);
            ttsSocket.once("open", () => { clearTimeout(timer); resolve(); });
            ttsSocket.once("error", error => { clearTimeout(timer); reject(error); });
          });
          const [responseStream] = await Promise.all([responseStreamPromise, ttsOpenPromise]);
          ttsSocket.on("error", error => {
            finalError = error;
            finalResolve();
          });
          ttsSocket.on("message", data => {
            try {
              const packet = JSON.parse(data.toString());
              if (packet.type === "audio" && packet.data?.audio) {
                if (firstTtsAudioMs === null) {
                  firstTtsAudioMs = Date.now() - startedAt;
                  console.log("voice first audio timing", { firstGeminiTokenMs, ttsConfigMs: ttsConfigSentAt === null ? null : Date.now() - ttsConfigSentAt, firstTtsAudioMs });
                }
                const audioBuffer = Buffer.from(packet.data.audio, "base64");
                if (audioBuffer.length > 0) {
                  audioChunkCount += 1;
                  totalAudioBytes += audioBuffer.length;
                  if (!closed && client.readyState === WebSocket.OPEN) client.send(audioBuffer, { binary: true });
                }
              } else if (packet.type === "event" && packet.data?.event_type === "final") {
                flushesReceived += 1;
                maybeFinishTts();
              } else if (packet.type === "error") {
                finalError = new Error(packet.data?.message || "Sarvam TTS stream failed.");
                finalResolve();
              }
            } catch (error) { console.error("TTS packet error:", error.message); }
          });
          const detectedLanguage = /[\u0980-\u09FF]/.test(message) ? "bn-IN" : /[\u0900-\u097F]/.test(message) ? "hi-IN" : "en-IN";
          const language = ["bn-IN", "hi-IN", "en-IN"].includes(payload?.languageCode) ? payload.languageCode : detectedLanguage;
          ttsConfigSentAt = Date.now();
          ttsSocket.send(JSON.stringify({
            type: "config",
            data: {
              language_code: language,
              speaker: process.env.SARVAM_TTS_SPEAKER || "suhani",
              pace: 1.15,
              pitch: 0.0,
              temperature: 0.7,
              output_audio_codec: "linear16",
              speech_sample_rate: 22050,
              min_buffer_size: 30,
              max_chunk_length: 100
            }
          }));



          for await (const chunk of responseStream) {
            if (closed) break;
            const text = chunk.text || "";
            if (!text) continue;
            if (firstGeminiTokenMs === null) {
              firstGeminiTokenMs = Date.now() - startedAt;
              console.log("voice first Gemini text timing", { firstGeminiTokenMs });
            }
            fullText += text;
            pendingText += text;
            sendJson({ event: "text", text });
            const boundary = /[.!?।!?]+(?:[”"'’)]*)|\n+/g;
            let match;
            while ((match = boundary.exec(pendingText)) !== null) {
              const end = match.index + match[0].length;
              sendTtsText(pendingText.slice(0, end));
              flushTts();
              pendingText = pendingText.slice(end);
              boundary.lastIndex = 0;
            }
            if (pendingText.length >= 50) {
              sendTtsText(pendingText);
              flushTts();
              pendingText = "";
            }
          }
          if (closed) return;
          if (pendingText.trim()) {
            sendTtsText(pendingText);
            flushTts();
          }
          generationFinished = true;
          maybeFinishTts();
          await Promise.race([
            finalEvent,
            new Promise((_, reject) => setTimeout(() => reject(new Error("Sarvam TTS stream timed out.")), 45000))
          ]);
          if (finalError) throw finalError;
          if (audioChunkCount === 0 || totalAudioBytes === 0) {
            console.error("voice stream produced no TTS audio", {
              outputCharacters: fullText.length,
              flushesSent,
              flushesReceived,
              firstGeminiTokenMs,
              firstTtsAudioMs
            });
            throw new Error("Sarvam finished the voice stream without producing audio.");
          }
          console.log("voice stream timing", {
            totalMs: Date.now() - startedAt,
            firstGeminiTokenMs,
            firstTtsAudioMs,
            audioChunkCount,
            totalAudioBytes,
            flushesSent,
            flushesReceived,
            outputCharacters: fullText.length
          });
          sendJson({ event: "done", text: fullText });
          try { ttsSocket.close(1000, "complete"); } catch {}
          if (client.readyState === WebSocket.OPEN) client.close(1000, "complete");
        } catch (error) {
          sendJson({ event: "error", message: error?.message || "Voice stream failed." });
          try { ttsSocket?.close(1011, "error"); } catch {}
          if (client.readyState === WebSocket.OPEN) client.close(1011, "error");
        }
      };
      client.on("message", (data, isBinary) => {
        if (isBinary || closed) return;
        try {
          const payload = JSON.parse(data.toString());
          if (payload.event === "start" && !started) {
            started = true;
            runVoice(payload);
          } else if (payload.event === "cancel") {
            closed = true;
            try { ttsSocket?.close(1000, "interrupted"); } catch {}
            try { client.close(1000, "interrupted"); } catch {}
          }
        } catch { sendJson({ event: "error", message: "Invalid voice stream request." }); }
      });
      client.on("close", () => { closed = true; try { ttsSocket?.close(1000, "client disconnected"); } catch {} });
      client.on("error", () => { closed = true; try { ttsSocket?.close(1011, "client error"); } catch {} });
    });
    return;
  }

  if (pathname !== "/api/stt-realtime") { socket.destroy(); return; }
  if (!process.env.SARVAM_API_KEY) {
    socket.write("HTTP/1.1 503 Service Unavailable\r\n\r\n");
    socket.destroy();
    return;
  }
  realtimeSttServer.handleUpgrade(request, socket, head, (client) => {
    const query = new URLSearchParams({
      language_code: "auto", model: "saaras:v4", stream_type: "fast",
      endpointing: "vad", encoding: "linear16", sample_rate: "16000",
      silence_duration_ms: "400", min_speech_duration_ms: "200", prefix_padding_ms: "250"
    });
    const upstream = new WebSocket(
      "wss://api.sarvam.ai/speech-to-text-realtime/ws?" + query.toString(),
      { headers: { "api-subscription-key": process.env.SARVAM_API_KEY } }
    );
    const closeBoth = (code = 1000, reason = "closed") => {
      try { if (upstream.readyState === WebSocket.OPEN) upstream.close(code, reason); } catch {}
      try { if (client.readyState === WebSocket.OPEN) client.close(code, reason); } catch {}
    };
    let sessionBegun = false;
    let firstUpstreamMessage = true;
    let sessionBeginTimer = null;
    upstream.on("upgrade", (response) => {
      console.log("Sarvam realtime STT handshake", {
        statusCode: response.statusCode,
        server: response.headers.server || null,
        requestId: response.headers["x-request-id"] || response.headers["x-sarvam-request-id"] || null
      });
    });
    upstream.on("open", () => {
      console.log("Sarvam realtime STT transport connected; waiting for session.begin");
      sessionBeginTimer = setTimeout(() => {
        if (sessionBegun || client.readyState !== WebSocket.OPEN) return;
        console.error("Sarvam realtime STT session.begin timeout", {
          upstreamReadyState: upstream.readyState,
          query: query.toString()
        });
        client.send(JSON.stringify({
          event: "error",
          code: "session_begin_timeout",
          is_fatal: true,
          message: "Speech recognition session did not initialize. Please retry."
        }));
        closeBoth(1011, "session.begin timeout");
      }, 8000);
    });
    let lastAudioInputAt = null;
    let lastVadSpeechStartAt = null;
    let audioPacketsSinceFinal = 0;
    upstream.on("message", (data, isBinary) => {
      if (firstUpstreamMessage) {
        firstUpstreamMessage = false;
        console.log("Sarvam realtime STT first message", {
          binary: isBinary,
          payload: isBinary ? "binary" : data.toString().slice(0, 500)
        });
      }
      if (client.readyState !== WebSocket.OPEN) return;
      if (!isBinary) {
        try {
          const event = JSON.parse(data.toString());
          if (event.event === "session.begin") {
            sessionBegun = true;
            if (sessionBeginTimer) clearTimeout(sessionBeginTimer);
            console.log("Sarvam realtime STT session begun", {
              requestId: event.request_id || null,
              model: event.model || null
            });
            client.send(JSON.stringify({ event: "proxy.ready" }));
          } else if (event.event === "error") {
            console.error("Sarvam realtime STT provider error", {
              code: event.code || null,
              isFatal: event.is_fatal ?? null,
              message: event.message || null
            });
          } else if (event.event === "vad.speech_start") {
            lastVadSpeechStartAt = Date.now();
            audioPacketsSinceFinal = 0;
          } else if (event.event === "transcript.final") {
            const now = Date.now();
            console.log("realtime STT final timing", {
              vadToFinalMs: lastVadSpeechStartAt === null ? null : now - lastVadSpeechStartAt,
              audioTailToFinalMs: lastAudioInputAt === null ? null : now - lastAudioInputAt,
              audioPacketsSinceFinal,
              transcriptLength: String(event.text || "").trim().length
            });
            lastVadSpeechStartAt = null;
            audioPacketsSinceFinal = 0;
          }
        } catch (error) {
          console.error("Could not parse Sarvam realtime STT message", error.message);
        }
      }
      client.send(data, { binary: isBinary });
    });
    upstream.on("error", (error) => {
      console.error("Sarvam realtime STT socket error:", error.message, {
        statusCode: error.statusCode || null,
        cause: error.cause?.message || null
      });
      if (sessionBeginTimer) clearTimeout(sessionBeginTimer);
      if (client.readyState === WebSocket.OPEN) client.send(JSON.stringify({ event: "error", code: "upstream_error", is_fatal: true, message: "Speech recognition provider connection failed." }));
      closeBoth(1011, "upstream error");
    });
    upstream.on("close", (code, reason) => {
      if (sessionBeginTimer) clearTimeout(sessionBeginTimer);
      console.warn("Sarvam realtime STT socket closed", {
        code,
        reason: reason.toString().slice(0, 200),
        sessionBegun
      });
      if (client.readyState === WebSocket.OPEN) client.close(code === 1000 ? 1000 : 1011, reason.toString().slice(0, 120));
    });
    client.on("message", (data, isBinary) => {
      if (upstream.readyState !== WebSocket.OPEN) return;
      if (isBinary) upstream.send(data, { binary: true });
      else {
        try {
          const message = JSON.parse(data.toString());
          if (message.event === "audio_input") {
            lastAudioInputAt = Date.now();
            audioPacketsSinceFinal += 1;
          }
          if (["audio_input", "end", "ping", "config.update"].includes(message.event)) upstream.send(JSON.stringify(message));
        } catch {
          client.send(JSON.stringify({ event: "error", code: "invalid_client_message", is_fatal: false, message: "Invalid realtime audio message." }));
        }
      }
    });
    client.on("close", () => closeBoth(1000, "client disconnected"));
    client.on("error", () => closeBoth(1011, "client socket error"));
  });
});

httpServer.listen(port, () => {
  console.log(`Jasmin backend listening on ${port}`);
});

