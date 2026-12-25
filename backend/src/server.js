
import express from "express";
import { createServer } from "node:http";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { WebSocket, WebSocketServer } from "ws";
import cors from "cors";
import rateLimit from "express-rate-limit";
import { GoogleGenAI } from "@google/genai";
import { createAssistantRequest, createVoiceState } from "./assistant-core.js";
import { handleGeminiLiveUpgrade } from "./live-audio-proxy.js";

const app = express();

app.set("trust proxy", 1);
app.use(cors());
app.use(express.json({ limit: "8mb" }));

app.use("/api", rateLimit({
  windowMs: 60_000,
  limit: 30
}));

const port = Number(process.env.PORT || 3000);
const fishTtsSessions = new Map();

function getRequestGeminiClient(req) {
  const key = String(req.get("x-gemini-api-key") || "").trim();
  return key ? new GoogleGenAI({ apiKey: key, httpOptions: { apiVersion: "v1beta" } }) : null;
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
    service: "jasmin-backend",
    assistantCore: "conversation-memory-v1",
    voice: createVoiceState()
  });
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
    const requestContext = createAssistantRequest({ history: [], message: question, memory: req.body?.memory, mode: "vision" });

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
        systemInstruction: requestContext.systemInstruction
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

    const requestContext = createAssistantRequest({
      history: req.body?.history,
      message,
      memory: req.body?.memory,
      mode: "chat"
    });
    const conversation = requestContext.contents;

    const geminiStartedAt = Date.now();
    const response = await requestAi.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
      contents: conversation,
      config: {
        maxOutputTokens: 128,
        thinkingConfig: {
          thinkingLevel: "MINIMAL"
        },
        systemInstruction: requestContext.systemInstruction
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

    const requestContext = createAssistantRequest({
      history: req.body?.history,
      message,
      memory: req.body?.memory,
      mode: "chat-stream"
    });
    const conversation = requestContext.contents;

    const geminiStartedAt = Date.now();
    const responseStream = await requestAi.models.generateContentStream({
      model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
      contents: conversation,
      config: {
        maxOutputTokens: 128,
        thinkingConfig: { thinkingLevel: "MINIMAL" },
        systemInstruction: requestContext.systemInstruction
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

app.post("/api/tts/session", (req, res) => {
  const text = String(req.body?.text || "").trim();
  if (!text || text.length > 2500) return res.status(400).json({ error: "Text must be 1-2500 characters." });
  const fishKey = String(process.env.FISH_AUDIO_API_KEY || "").trim();
  if (!fishKey) return res.status(503).json({ error: "Fish Audio API key is not configured." });

  const now = Date.now();
  for (const [id, session] of fishTtsSessions) {
    if (session.expiresAt <= now) fishTtsSessions.delete(id);
  }
  if (fishTtsSessions.size > 100) return res.status(429).json({ error: "Too many pending voice sessions. Try again shortly." });

  const sessionId = crypto.randomUUID();
  fishTtsSessions.set(sessionId, { text, expiresAt: now + 90_000 });
  res.json({ sessionId });
});

app.get("/api/tts/stream/:sessionId", async (req, res) => {
  const session = fishTtsSessions.get(req.params.sessionId);
  fishTtsSessions.delete(req.params.sessionId);
  if (!session || session.expiresAt <= Date.now()) {
    return res.status(404).json({ error: "Voice session expired. Please try again." });
  }

  const fishKey = String(process.env.FISH_AUDIO_API_KEY || "").trim();
  if (!fishKey) return res.status(503).json({ error: "Fish Audio API key is not configured." });

  const startedAt = Date.now();
  const controller = new AbortController();
  let audioBytes = 0;
  const abortUpstream = () => controller.abort();
  req.on("aborted", abortUpstream);
  res.on("close", () => {
    if (!res.writableEnded) abortUpstream();
  });

  try {
    const response = await fetch("https://api.fish.audio/v1/tts", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${fishKey}`,
        "Content-Type": "application/json",
        "model": "s3-pro-free"
      },
      body: JSON.stringify({
        text: session.text,
        reference_id: "933563129e564b19a115bedd57b7406a",
        format: "mp3",
        latency: "balanced"
      }),
      signal: controller.signal
    });

    if (!response.ok || !response.body) {
      const detail = await response.text().catch(() => "");
      console.error("Fish Audio stream error", {
        status: response.status,
        detail: detail.slice(0, 300),
        elapsedMs: Date.now() - startedAt
      });
      if (!res.headersSent) res.status(response.status === 429 ? 429 : 502).json({
        error: "Fish Audio Sarah stream could not start."
      });
      return;
    }

    res.status(200);
    res.setHeader("Content-Type", "audio/mpeg");
    res.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
    res.setHeader("X-Content-Type-Options", "nosniff");

    const audioStream = Readable.fromWeb(response.body);
    audioStream.on("data", chunk => { audioBytes += chunk.length; });
    await pipeline(audioStream, res);
    console.log("Fish Audio stream timing", {
      firstHeadersMs: Date.now() - startedAt,
      totalMs: Date.now() - startedAt,
      audioBytes
    });
  } catch (error) {
    if (error?.name !== "AbortError") {
      console.error("Fish Audio stream failed", {
        message: error?.message || String(error),
        elapsedMs: Date.now() - startedAt,
        audioBytes
      });
      if (!res.headersSent) res.status(502).json({ error: "Fish Audio stream failed." });
      else if (!res.destroyed) res.destroy(error);
    }
  } finally {
    req.off("aborted", abortUpstream);
  }
});

app.post("/api/tts", async (req, res) => {
  try {
    const text = String(req.body?.text || "").trim();
    if (!text || text.length > 2500) return res.status(400).json({ error: "Text must be 1-2500 characters." });
    const fishKey = String(process.env.FISH_AUDIO_API_KEY || "").trim();
    if (!fishKey) return res.status(503).json({ error: "Fish Audio API key is not configured." });

    const response = await fetch("https://api.fish.audio/v1/tts", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${fishKey}`,
        "Content-Type": "application/json",
        "model": "s3-pro-free"
      },
      body: JSON.stringify({
        text,
        reference_id: "933563129e564b19a115bedd57b7406a",
        format: "mp3"
      })
    });

    if (!response.ok) {
      const detail = await response.text();
      console.error("Fish Audio TTS error", { status: response.status, detail: detail.slice(0, 500) });
      return res.status(response.status === 429 ? 429 : 502).json({ error: "Fish Audio voice generation failed. Check API key, voice ID, and free-tier limits." });
    }

    const audio = Buffer.from(await response.arrayBuffer());
    if (!audio.length) return res.status(502).json({ error: "Fish Audio returned empty audio." });
    res.setHeader("Content-Type", "audio/mpeg");
    res.setHeader("Cache-Control", "no-store");
    res.send(audio);
  } catch (error) {
    console.error("Fish Audio TTS error", { message: error?.message || String(error) });
    res.status(502).json({ error: "Fish Audio voice generation failed." });
  }
});

const httpServer = createServer(app);
const voiceStreamServer = new WebSocketServer({ noServer: true });
const voiceStreamAttempts = new Map();

httpServer.on("upgrade", (request, socket, head) => {
  let pathname = "";
  try { pathname = new URL(request.url || "/", "http://localhost").pathname; }
  catch { socket.destroy(); return; }
  if (pathname === "/api/live-audio") { handleGeminiLiveUpgrade(request, socket, head); return; }
  if (pathname !== "/api/voice-stream") { socket.destroy(); return; }

  const clientIp = String(request.headers["x-forwarded-for"] || request.socket.remoteAddress || "unknown").split(",")[0].trim();
  const now = Date.now();
  const recentAttempts = (voiceStreamAttempts.get(clientIp) || []).filter(timestamp => now - timestamp < 60000);
  if (recentAttempts.length >= 10) {
    socket.write("HTTP/1.1 429 Too Many Requests\\r\\nConnection: close\\r\\n\\r\\n");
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
  if (!geminiKey) {
    socket.write("HTTP/1.1 401 Unauthorized\\r\\nConnection: close\\r\\n\\r\\n");
    socket.destroy();
    return;
  }

  const voiceAi = new GoogleGenAI({ apiKey: geminiKey, httpOptions: { apiVersion: "v1beta" } });
  voiceStreamServer.handleUpgrade(request, socket, head, client => {
    let closed = false;
    let started = false;
    let fullText = "";
    let pendingText = "";
    let firstGeminiTokenMs = null;
    let firstTtsAudioMs = null;
    let audioChunkCount = 0;
    let totalAudioBytes = 0;
    let ttsRequestCount = 0;
    const startedAt = Date.now();

    const sendJson = value => {
      if (!closed && client.readyState === WebSocket.OPEN) client.send(JSON.stringify(value));
    };

    const synthesizeSegment = async segment => {
      const clean = String(segment || "").trim();
      if (!clean || closed) return;
      const fishKey = String(process.env.FISH_AUDIO_API_KEY || "").trim();
      if (!fishKey) throw new Error("Fish Audio API key is not configured.");

      ttsRequestCount += 1;
      const response = await fetch("https://api.fish.audio/v1/tts", {
        method: "POST",
        headers: {
          "Authorization": `Bearer ${fishKey}`,
          "Content-Type": "application/json",
          "model": "s3-pro-free"
        },
        body: JSON.stringify({
          text: clean,
          reference_id: "933563129e564b19a115bedd57b7406a",
          format: "pcm",
          sample_rate: 24000,
          latency: "low"
        })
      });

      if (!response.ok) {
        const detail = await response.text();
        throw new Error(`Fish Audio TTS failed (${response.status}): ${detail.slice(0, 300)}`);
      }

      if (closed) return;
      const reader = response.body.getReader();
      let segmentBytes = 0;
      // Forward PCM as soon as Fish Audio produces it; never wait for the
      // entire sentence to finish generating before Android can play it.
      while (!closed) {
        const { done, value } = await reader.read();
        if (done) break;
        if (!value || value.byteLength === 0) continue;
        const pcm = Buffer.from(value);
        segmentBytes += pcm.length;
        if (firstTtsAudioMs === null) {
          firstTtsAudioMs = Date.now() - startedAt;
          console.log("Fish Audio first audio timing", { firstGeminiTokenMs, firstTtsAudioMs, ttsRequestCount });
        }
        audioChunkCount += 1;
        totalAudioBytes += pcm.length;
        const frameBytes = 8192;
        for (let offset = 0; offset < pcm.length && !closed; offset += frameBytes) {
          if (client.readyState !== WebSocket.OPEN) break;
          client.send(pcm.subarray(offset, Math.min(offset + frameBytes, pcm.length)));
        }
      }
      if (segmentBytes === 0 && !closed) throw new Error("Fish Audio returned empty audio.");
    };

    const runVoice = async payload => {
      try {
        const message = String(payload?.message || "").trim();
        if (!message || message.length > 8000) throw new Error("Message must be 1-8000 characters.");
        const requestContext = createAssistantRequest({
          history: payload?.history,
          message,
          memory: payload?.memory,
          mode: "voice"
        });
        // The Android client detects the user's speech language and sends
        // its BCP-47 code. Enforce that language explicitly for spoken replies.
        const voiceLanguage = String(payload?.languageCode || "bn-IN");
        const voiceLanguageInstruction = voiceLanguage.startsWith("bn")
          ? "VOICE OUTPUT LANGUAGE: Bengali only. Reply in natural conversational Bengali using Bengali script. Do not switch to Hindi or English, except unavoidable names or technical terms."
          : voiceLanguage.startsWith("hi")
            ? "VOICE OUTPUT LANGUAGE: Hindi only. Reply in natural conversational Hindi using Devanagari script. Do not switch to Bengali or English, except unavoidable names or technical terms."
            : "VOICE OUTPUT LANGUAGE: English only. Reply in natural conversational English.";
        const voiceSystemInstruction = requestContext.systemInstruction + "\n" + voiceLanguageInstruction;
        const responseStream = await voiceAi.models.generateContentStream({
          model: process.env.GEMINI_MODEL || "gemini-3.1-flash-lite",
          contents: requestContext.contents,
          config: {
            maxOutputTokens: 128,
            thinkingConfig: { thinkingLevel: "MINIMAL" },
            systemInstruction: voiceSystemInstruction
          }
        });

        let ttsQueue = Promise.resolve();
        const queueSpeech = segment => {
          const clean = String(segment || "").trim();
          if (!clean) return;
          ttsQueue = ttsQueue.then(() => synthesizeSegment(clean));
        };

        for await (const chunk of responseStream) {
          if (closed) return;
          const text = chunk.text || "";
          if (!text) continue;
          if (firstGeminiTokenMs === null) {
            firstGeminiTokenMs = Date.now() - startedAt;
            console.log("voice first Gemini text timing", { firstGeminiTokenMs });
          }
          fullText += text;
          pendingText += text;
          sendJson({ event: "text", text });

          const boundary = /[.!?।!?]+(?:[”"'’)]*)|\\n+/g;
          let match;
          while ((match = boundary.exec(pendingText)) !== null) {
            const end = match.index + match[0].length;
            queueSpeech(pendingText.slice(0, end));
            pendingText = pendingText.slice(end);
            boundary.lastIndex = 0;
          }
          if (pendingText.length >= 90) {
            queueSpeech(pendingText);
            pendingText = "";
          }
        }

        if (closed) return;
        if (pendingText.trim()) queueSpeech(pendingText);
        await ttsQueue;
        if (closed) return;
        if (audioChunkCount === 0 || totalAudioBytes === 0) throw new Error("Gemini TTS completed without audio output.");
        console.log("Jasmin voice stream timing", {
          totalMs: Date.now() - startedAt,
          firstGeminiTokenMs,
          firstTtsAudioMs,
          audioChunkCount,
          totalAudioBytes,
          ttsRequestCount,
          outputCharacters: fullText.length
        });
        sendJson({ event: "done", text: fullText });
        if (client.readyState === WebSocket.OPEN) client.close(1000, "complete");
      } catch (error) {
        console.error("Jasmin voice stream error", { message: error?.message || String(error), status: error?.status, code: error?.code });
        sendJson({ event: "error", message: error?.message || "Gemini voice stream failed." });
        if (client.readyState === WebSocket.OPEN) client.close(1011, "voice stream error");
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
          try { client.close(1000, "interrupted"); } catch {}
        }
      } catch {
        sendJson({ event: "error", message: "Invalid voice stream request." });
      }
    });
    client.on("close", () => { closed = true; });
    client.on("error", () => { closed = true; });
  });
});

httpServer.listen(port, () => {
  console.log(`Jasmin backend listening on ${port}`);
});

