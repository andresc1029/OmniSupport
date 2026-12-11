import "dotenv/config";
import { timingSafeEqual } from "node:crypto";
import express, { type Request, type Response } from "express";
import { Inngest } from "inngest";
import { serve } from "inngest/express";

type InboundPayload = {
  organizationId: string;
  channel: string;
  externalId: string;
  contactName?: string;
  content: string;
};

type KnowledgeDocument = {
  title: string;
  content: string;
};

const port = Number(process.env.PORT ?? 3001);
const backendUrl = (process.env.CORE_API_URL ?? "http://localhost:8080").replace(/\/$/, "");
const workerApiKey = process.env.WORKER_API_KEY ?? "";
const webhookSecret = process.env.WEBHOOK_SECRET ?? "";
const inngestDevServerUrl = process.env.INNGEST_DEV_SERVER_URL;

const inngest = new Inngest({
  id: "omnisupport-ai-worker",
  isDev: process.env.INNGEST_DEV === "1" || Boolean(inngestDevServerUrl),
  ...(inngestDevServerUrl ? { baseUrl: inngestDevServerUrl } : {})
});
async function backendRequest<T>(path: string, body: unknown): Promise<T> {
  if (!workerApiKey) {
    throw new Error("WORKER_API_KEY is required to call the core API.");
  }

  const response = await fetch(`${backendUrl}${path}`, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "x-worker-key": workerApiKey
    },
    body: JSON.stringify(body)
  });
  if (!response.ok) {
    throw new Error(`Core API returned ${response.status} for ${path}.`);
  }
  return response.json() as Promise<T>;
}

function hasSecret(supplied: string | undefined, expected: string): boolean {
  if (!expected || !supplied) return false;
  const suppliedBuffer = Buffer.from(supplied);
  const expectedBuffer = Buffer.from(expected);
  return suppliedBuffer.length === expectedBuffer.length
    && timingSafeEqual(suppliedBuffer, expectedBuffer);
}

async function generateReply(query: string, documents: KnowledgeDocument[]): Promise<string> {
  const apiKey = process.env.LLM_API_KEY;
  if (!apiKey) throw new Error("LLM_API_KEY is required to generate replies.");

  const baseUrl = (process.env.LLM_BASE_URL ?? "https://api.openai.com/v1").replace(/\/$/, "");
  const model = process.env.LLM_MODEL;
  if (!model) throw new Error("LLM_MODEL is required to generate replies.");

  const context = documents.map(({ title, content }) => `## ${title}\n${content}`).join("\n\n");
  const response = await fetch(`${baseUrl}/chat/completions`, {
    method: "POST",
    headers: {
      authorization: `Bearer ${apiKey}`,
      "content-type": "application/json"
    },
    body: JSON.stringify({
      model,
      messages: [
        {
          role: "system",
          content: "Responde en el idioma del cliente. Usa solo el contexto de la empresa; si no alcanza, dilo con claridad y ofrece escalar a una persona."
        },
        { role: "user", content: `Contexto:\n${context || "(Sin documentos coincidentes)"}\n\nConsulta:\n${query}` }
      ],
      temperature: 0.2
    })
  });
  if (!response.ok) {
    throw new Error(`LLM provider returned ${response.status}.`);
  }

  const result = await response.json() as {
    choices?: Array<{ message?: { content?: string } }>;
  };
  const reply = result.choices?.[0]?.message?.content?.trim();
  if (!reply) throw new Error("LLM provider returned an empty reply.");
  return reply;
}

const processInbound = inngest.createFunction(
  {
    id: "answer-inbound-message",
    retries: 2,
    triggers: [{ event: "omnisupport/message.received" }]
  },
  async ({ event, step }) => {
    const data = event.data as InboundPayload & { conversationId: string };
    const documents = await step.run("search-company-knowledge", () =>
      backendRequest<KnowledgeDocument[]>("/api/internal/knowledge/search", {
        organizationId: data.organizationId,
        query: data.content
      })
    );
    const reply = await step.run("generate-ai-reply", () => generateReply(data.content, documents));
    await step.run("save-ai-reply", () =>
      backendRequest(`/api/internal/conversations/${data.conversationId}/reply`, { content: reply })
    );
    return { conversationId: data.conversationId, reply };
  }
);

const app = express();
app.use(express.json({ limit: "256kb" }));
app.use("/api/inngest", serve({ client: inngest, functions: [processInbound] }));

app.get("/health", (_request: Request, response: Response) => {
  response.json({ status: "ok" });
});

app.post("/webhooks/inbound", async (request: Request, response: Response) => {
  if (!hasSecret(request.header("x-webhook-secret"), webhookSecret)) {
    response.status(401).json({ error: "Invalid webhook credentials." });
    return;
  }

  const payload = request.body as Partial<InboundPayload>;
  if (!payload.organizationId || !payload.channel || !payload.externalId || !payload.content?.trim()) {
    response.status(400).json({ error: "organizationId, channel, externalId, and content are required." });
    return;
  }

  try {
    const saved = await backendRequest<{ conversationId: string }>("/api/internal/inbound", {
      ...payload,
      content: payload.content.trim()
    });
    await inngest.send({
      name: "omnisupport/message.received",
      data: { ...payload, conversationId: saved.conversationId }
    });
    response.status(202).json({ accepted: true, conversationId: saved.conversationId });
  } catch (error) {
    const message = error instanceof Error ? error.message : "Inbound message could not be processed.";
    response.status(502).json({ error: message });
  }
});

app.listen(port, () => {
  console.log(`OmniSupport worker listening on port ${port}.`);
});
