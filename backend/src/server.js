
import express from "express";
import cors from "cors";
import rateLimit from "express-rate-limit";
import { GoogleGenAI } from "@google/genai";

const app = express();

app.set("trust proxy", 1);
app.use(cors());
app.use(express.json({ limit: "1mb" }));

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

app.post("/api/chat", async (req, res) => {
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

    const response = await ai.models.generateContent({
      model: process.env.GEMINI_MODEL || "gemini-3.5-flash-lite",
      contents: message,
      config: {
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
- Be friendly, natural, clear, and concise.
- Do not invent personal memories or facts.
        `
      }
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

app.post("/api/tts", async (req, res) => {
  try {
    const text = String(req.body?.text || "").trim();

    const voiceId = String(
      req.body?.voiceId ||
      process.env.ELEVENLABS_VOICE_ID ||
      ""
    ).trim();

    if (!process.env.ELEVENLABS_API_KEY || !voiceId) {
      return res.status(503).json({
        error: "ElevenLabs API key or Voice ID is not configured."
      });
    }

    if (!text || text.length > 5000) {
      return res.status(400).json({
        error: "Text must be 1-5000 characters."
      });
    }

    const upstream = await fetch(
      `https://api.elevenlabs.io/v1/text-to-speech/${encodeURIComponent(voiceId)}`,
      {
        method: "POST",
        headers: {
          "xi-api-key": process.env.ELEVENLABS_API_KEY,
          "Content-Type": "application/json",
          "Accept": "audio/mpeg"
        },
        body: JSON.stringify({
          text,
          model_id: "eleven_multilingual_v2",
          voice_settings: {
            stability: 0.55,
            similarity_boost: 0.8,
            style: 0.25,
            use_speaker_boost: true
          }
        })
      }
    );

    if (!upstream.ok) {
      const detail = await upstream.text();
      console.error("ElevenLabs error", upstream.status, detail.slice(0, 500));

      return res.status(502).json({
        error: "ElevenLabs voice request failed. Check configuration."
      });
    }

    res.setHeader("Content-Type", "audio/mpeg");
    res.setHeader("Cache-Control", "no-store");

    const audio = Buffer.from(await upstream.arrayBuffer());
    res.send(audio);

  } catch (error) {
    console.error("tts error", error?.message || error);

    res.status(500).json({
      error: "Voice generation failed."
    });
  }
});

app.listen(port, () => {
  console.log(`Jasmin backend listening on ${port}`);
});

