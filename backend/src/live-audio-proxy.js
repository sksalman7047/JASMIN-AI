import { WebSocket, WebSocketServer } from "ws";
import { createAssistantRequest } from "./assistant-core.js";

const liveProxyServer = new WebSocketServer({ noServer: true });
const GOOGLE_LIVE_URL =
  "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

function sendJson(client, value) {
  if (client?.readyState === WebSocket.OPEN) client.send(JSON.stringify(value));
}

function isQuotaError(error) {
  const text = JSON.stringify(error || {}).toLowerCase();
  return text.includes("resource_exhausted") ||
    text.includes("quota") ||
    text.includes("rate limit") ||
    text.includes('"code":429') ||
    text.includes('"code": 429') ||
    text.includes("429") ||
    text.includes("too many requests");
}

export function handleGeminiLiveUpgrade(request, socket, head) {
  const apiKey = String(request.headers["x-gemini-api-key"] || "").trim();
  if (!apiKey) {
    socket.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }

  const url = new URL(GOOGLE_LIVE_URL);
  url.searchParams.set("key", apiKey);
  const upstream = new WebSocket(url.toString());
  let client = null;
  let closed = false;
  let upstreamOpen = false;
  let setupSent = false;
  let setupReady = false;
  let initialContext = null;
  let initialHistorySent = false;

  const shutdown = (code = 1000, reason = "session ended") => {
    if (closed) return;
    closed = true;
    try {
      if (upstream.readyState === WebSocket.OPEN || upstream.readyState === WebSocket.CONNECTING) {
        upstream.close(code, reason);
      }
    } catch {}
    try { if (client?.readyState === WebSocket.OPEN) client.close(code, reason); } catch {}
  };

  const maybeStartSetup = () => {
    if (closed || setupSent || !upstreamOpen || !initialContext) return;
    setupSent = true;
    const history = Array.isArray(initialContext.history) ? initialContext.history : [];
    const context = createAssistantRequest({
      history,
      message: "",
      memory: initialContext.memory,
      mode: "live-voice"
    });
    const systemInstruction = context.systemInstruction +
      "\nLIVE VOICE RULES: Reply in the same language the user speaks: Bengali, Hindi, or English. " +
      "Use natural spoken Bengali script for Bengali. Keep normal answers concise. " +
      "You are Jasmin, created by Salman. Never claim to be another assistant.";
    upstream.send(JSON.stringify({
      setup: {
        model: "models/gemini-4-live",
        generationConfig: {
          responseModalities: ["AUDIO"],
          thinkingConfig: { thinkingLevel: "MINIMAL" },
          speechConfig: {
            voiceConfig: {
              prebuiltVoiceConfig: { voiceName: "Fola" }
            }
          }
        },
        inputAudioTranscription: {},
        outputAudioTranscription: {},
        systemInstruction: { parts: [{ text: systemInstruction }] },
        historyConfig: { initialHistoryInClientContent: true },
        realtimeInputConfig: {
          automaticActivityDetection: {
            disabled: false,
            silenceDurationMs: 600
          }
        }
      }
    }));
  };

  upstream.on("open", () => {
    upstreamOpen = true;
    maybeStartSetup();
  });

  upstream.on("message", (data, isBinary) => {
    if (closed || isBinary) return;
    let message;
    try { message = JSON.parse(data.toString()); }
    catch { return; }

    if (message.setupComplete) {
      setupReady = true;
      if (!initialHistorySent && initialContext) {
        initialHistorySent = true;
        const turns = (Array.isArray(initialContext.history) ? initialContext.history : [])
          .filter(item => item && ["user", "model"].includes(item.role) &&
            typeof item.text === "string" && item.text.trim())
          .slice(-12)
          .map(item => ({ role: item.role, parts: [{ text: item.text.slice(0, 8000) }] }));
        upstream.send(JSON.stringify({
          clientContent: { turns, turnComplete: true }
        }));
      }
      sendJson(client, { event: "ready" });
      return;
    }

    if (message.error) {
      const quota = isQuotaError(message.error);
      sendJson(client, {
        event: quota ? "quota" : "error",
        message: quota
          ? "Gemini Free Tier limit শেষ হয়েছে। Quota reset হলে আবার কথা বলতে পারবে।"
          : String(message.error.message || "Gemini Live connection failed.")
      });
      shutdown(1011, quota ? "quota exceeded" : "upstream error");
      return;
    }

    const content = message.serverContent;
    if (content) {
      if (content.inputTranscription?.text) {
        sendJson(client, { event: "input_transcript", text: content.inputTranscription.text });
      }
      if (content.outputTranscription?.text) {
        sendJson(client, { event: "output_transcript", text: content.outputTranscription.text });
      }
      if (content.interrupted) sendJson(client, { event: "interrupted" });

      for (const part of content.modelTurn?.parts || []) {
        const encoded = part?.inlineData?.data;
        if (encoded) {
          const pcm = Buffer.from(encoded, "base64");
          if (pcm.length && client?.readyState === WebSocket.OPEN) {
            client.send(pcm, { binary: true });
          }
        }
      }
      if (content.turnComplete) sendJson(client, { event: "turn_complete" });
    }
    if (message.goAway) sendJson(client, { event: "warning", message: "Live session is about to close." });
  });

  upstream.on("error", error => {
    if (!closed) {
      const quota = isQuotaError({ message: error?.message });
      sendJson(client, {
        event: quota ? "quota" : "error",
        message: quota
          ? "Gemini Free Tier limit শেষ হয়েছে। Quota reset হলে আবার কথা বলতে পারবে।"
          : "Gemini Live server connection failed."
      });
    }
    shutdown(1011, "upstream connection error");
  });

  upstream.on("close", (code, reason) => {
    if (!closed && client?.readyState === WebSocket.OPEN) {
      sendJson(client, { event: "closed", code, reason: reason.toString() });
      shutdown(code || 1000, "upstream closed");
    }
  });

  liveProxyServer.handleUpgrade(request, socket, head, ws => {
    client = ws;
    ws.on("message", (data, isBinary) => {
      if (closed) return;
      if (isBinary) {
        if (!setupReady || upstream.readyState !== WebSocket.OPEN) return;
        const pcm = Buffer.from(data);
        if (!pcm.length || pcm.length > 8192 || upstream.bufferedAmount > 512 * 1024) return;
        upstream.send(JSON.stringify({
          realtimeInput: {
            audio: {
              mimeType: "audio/pcm;rate=16000",
              data: pcm.toString("base64")
            }
          }
        }));
        return;
      }

      try {
        const event = JSON.parse(data.toString());
        if (event.event === "start") {
          initialContext = {
            history: Array.isArray(event.history) ? event.history : [],
            memory: String(event.memory || "")
          };
          maybeStartSetup();
        } else if (event.event === "text" && setupReady && typeof event.text === "string") {
          upstream.send(JSON.stringify({
            realtimeInput: { text: event.text.slice(0, 4000) }
          }));
        } else if (event.event === "stop") {
          shutdown(1000, "user stopped");
        }
      } catch {
        sendJson(client, { event: "error", message: "Invalid live audio control message." });
      }
    });
    ws.on("close", () => shutdown(1000, "android disconnected"));
    ws.on("error", () => shutdown(1011, "android websocket error"));
  });
}
