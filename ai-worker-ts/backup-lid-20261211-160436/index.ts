
import "dotenv/config";
import { timingSafeEqual } from "node:crypto";
import express, { type Request, type Response } from "express";
import { Inngest } from "inngest";
import { serve } from "inngest/express";
import {
  loadEvolutionInstances,
  isEvolutionWebhookAuthorized,
  normalizeChatNumber,
  normalizeEvolutionWebhook,
  requiresEvolution,
  sendEvolutionText,
  type EvolutionInstanceConfig
} from "./evolution.js";
import { drainOutbox } from "./outbox.js";

type InboundPayload = {
  organizationId: string;
  channel: string;
  externalId: string;
  contactName?: string;
  content: string;
  externalMessageId?: string;
  instanceName?: string;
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

  const context = documents
    .map(({ title, content }) => `## ${title}\n${content}`)
    .join("\n\n");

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
        {
          role: "user",
          content: `Contexto:\n${context || "(Sin documentos coincidentes)"}\n\nConsulta:\n${query}`
        }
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

async function backendGet<T>(path: string): Promise<T> {
  if (!workerApiKey) {
    throw new Error("WORKER_API_KEY is required to call the core API.");
  }

  const response = await fetch(`${backendUrl}${path}`, {
    headers: { "x-worker-key": workerApiKey }
  });

  if (!response.ok) {
    throw new Error(`Core API returned ${response.status} for ${path}.`);
  }

  return response.json() as Promise<T>;
}

const processInbound = inngest.createFunction(
  {
    id: "answer-inbound-message",
    retries: 2,
    triggers: [{ event: "omnisupport/message.received" }]
  },
  async ({ event, step }) => {
    const data = event.data as InboundPayload & {
      conversationId: string;
      externalMessageId?: string;
      instanceName?: string;
    };

    const firstControl = await step.run("check-human-takeover-before-ai", () =>
      backendGet<{ humanTakeover: boolean }>(
        `/api/internal/conversations/${data.conversationId}/control`
      )
    );

    if (firstControl.humanTakeover) {
      return { conversationId: data.conversationId, skipped: "human_takeover" };
    }

    const documents = await step.run("search-company-knowledge", () =>
      backendRequest<KnowledgeDocument[]>("/api/internal/knowledge/search", {
        organizationId: data.organizationId,
        query: data.content
      })
    );

    const reply = await step.run("generate-ai-reply", () =>
      generateReply(data.content, documents)
    );

    const secondControl = await step.run("check-human-takeover-before-save", () =>
      backendGet<{ humanTakeover: boolean }>(
        `/api/internal/conversations/${data.conversationId}/control`
      )
    );

    if (secondControl.humanTakeover) {
      return { conversationId: data.conversationId, skipped: "human_takeover" };
    }

    const isWhatsApp = requiresEvolution(data.channel);

    const evolutionConfig = isWhatsApp
      ? loadEvolutionInstances().find((item) =>
          item.organizationId === data.organizationId
          && (!data.instanceName || item.instanceName === data.instanceName)
        )
      : undefined;

    if (isWhatsApp && !evolutionConfig) {
      throw new Error("No Evolution instance is configured for this organization.");
    }

    const deliveryKey = data.externalMessageId
      ? `ai:${data.organizationId}:${data.channel}:${data.instanceName ?? ""}:${data.externalMessageId}`
      : undefined;

    const destinationNumber = evolutionConfig
      ? normalizeChatNumber(data.externalId)
      : "";

    const saved = await step.run("save-ai-reply-and-outbox", () =>
      backendRequest<{ id: string; outboxId?: string; status?: string }>(
        `/api/internal/conversations/${data.conversationId}/reply`,
        {
          content: reply,
          deliveryKey,
          ...(evolutionConfig && destinationNumber ? {
            destinationInstance: evolutionConfig.instanceName,
            destinationNumber
          } : {})
        }
      )
    );

    return {
      conversationId: data.conversationId,
      reply,
      deliveryQueued: Boolean(saved.outboxId)
    };
  }
);

const processEvolutionOutbox = inngest.createFunction(
  {
    id: "process-evolution-outbox",
    retries: 0,
    triggers: [{ cron: "* * * * *" }]
  },
  async ({ step }) => {
    return drainOutbox({
      claim: async (index) => {
        const result = await step.run(`claim-outbox-${index}`, () =>
          backendRequest<{
            claimed: boolean;
            id: string;
            destination_instance: string;
            destination_number: string;
            payload_text: string;
            lease_token: string;
          }>("/api/internal/outbox/claim", {})
        );

        return result.claimed ? result : null;
      },

      authorize: async (delivery, index) => {
        const result = await step.run(`authorize-outbox-${index}`, () =>
          backendRequest<{ authorized: boolean }>(
            `/api/internal/outbox/${delivery.id}/begin-dispatch`,
            { leaseToken: delivery.lease_token }
          )
        );

        return result.authorized;
      },

      send: async (delivery, index) => {
        let instances: EvolutionInstanceConfig[];

        try {
          instances = loadEvolutionInstances();
        } catch {
          return { ok: false, error: "Evolution configuration is invalid." };
        }

        const config = instances.find(
          (item) => item.instanceName === delivery.destination_instance
        );

        if (!config) {
          return { ok: false, error: "Evolution instance is not configured." };
        }

        return step.run(`send-outbox-${index}`, () =>
          sendEvolutionText(
            config,
            delivery.destination_number,
            delivery.payload_text
          )
        );
      },

      confirm: async (delivery, index) => {
        await step.run(`confirm-outbox-${index}`, () =>
          backendRequest(`/api/internal/outbox/${delivery.id}/delivered`, {
            leaseToken: delivery.lease_token
          })
        );
      },

      fail: async (delivery, error, index) => {
        await step.run(`fail-outbox-${index}`, () =>
          backendRequest(`/api/internal/outbox/${delivery.id}/failed`, {
            leaseToken: delivery.lease_token,
            error
          })
        );
      }
    });
  }
);

const app = express();

app.use(express.json({ limit: "256kb" }));

app.use(
  "/api/inngest",
  serve({ client: inngest, functions: [processInbound, processEvolutionOutbox] })
);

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
    response.status(400).json({
      error: "organizationId, channel, externalId, and content are required."
    });
    return;
  }

  try {
    const saved = await backendRequest<{
      conversationId: string;
      duplicate: boolean;
      humanTakeover: boolean;
    }>("/api/internal/inbound", {
      ...payload,
      content: payload.content.trim()
    });

    if (!saved.duplicate && !saved.humanTakeover) {
      await inngest.send({
        name: "omnisupport/message.received",
        data: { ...payload, conversationId: saved.conversationId }
      });
    }

    response.status(202).json({
      accepted: true,
      conversationId: saved.conversationId
    });
  } catch {
    response.status(502).json({
      error: "Inbound message could not be processed."
    });
  }
});

app.post("/webhooks/evolution", async (request: Request, response: Response) => {
  // Diagnóstico temporal: inspecciona los identificadores sin exponer números completos.
  const rawData = request.body?.data;

  if (rawData && typeof rawData === "object") {
    const data = rawData as Record<string, unknown>;
    const rawKey = data.key;

    const diagnostics: Record<string, string> = {};

    const inspect = (field: string, value: unknown) => {
      if (typeof value !== "string") return;

      const [local, domain] = value.split("@");

      diagnostics[field] = domain
        ? `${local.replace(/\d(?=\d{3})/g, "*")}@${domain}`
        : "sin dominio";
    };

    if (rawKey && typeof rawKey === "object") {
      const key = rawKey as Record<string, unknown>;

      inspect("remoteJid", key.remoteJid);
      inspect("remoteJidAlt", key.remoteJidAlt);
      inspect("participant", key.participant);
      inspect("participantAlt", key.participantAlt);
    }

    inspect("sender", request.body?.sender);
    inspect("senderPn", data.senderPn);
    inspect("senderLid", data.senderLid);

    console.log("Evolution address diagnostics:", diagnostics);
  }

  const webhookSecret = process.env.EVOLUTION_WEBHOOK_SECRET?.trim() ?? "";
  const suppliedSecret = request.header("x-omnisupport-secret");

  if (!isEvolutionWebhookAuthorized(suppliedSecret, webhookSecret)) {
    response.status(401).json({ error: "Invalid webhook credentials." });
    return;
  }

  let evolutionInstances: EvolutionInstanceConfig[];

  try {
    evolutionInstances = loadEvolutionInstances();
  } catch {
    response.status(500).json({ error: "Evolution webhook is not configured." });
    return;
  }

  const normalized = normalizeEvolutionWebhook(request.body);

  if (!normalized) {
    response.status(202).json({ accepted: false, ignored: true });
    return;
  }

  const config = evolutionInstances.find(
    (item) => item.instanceName === normalized.instanceName
  );

  if (!config) {
    response.status(202).json({ accepted: false, ignored: true });
    return;
  }

  normalized.organizationId = config.organizationId;

  try {
    const saved = await backendRequest<{
      conversationId: string;
      duplicate: boolean;
      humanTakeover: boolean;
    }>("/api/internal/inbound", {
      organizationId: normalized.organizationId,
      channel: "whatsapp",
      externalId: normalized.externalId,
      contactName: normalized.contactName,
      content: normalized.content,
      externalMessageId: normalized.externalMessageId,
      sourceInstance: normalized.instanceName
    });

    if (!saved.duplicate && !saved.humanTakeover) {
      await inngest.send({
        name: "omnisupport/message.received",
        data: {
          organizationId: normalized.organizationId,
          channel: "whatsapp",
          externalId: normalized.externalId,
          contactName: normalized.contactName,
          content: normalized.content,
          externalMessageId: normalized.externalMessageId,
          instanceName: normalized.instanceName,
          conversationId: saved.conversationId
        }
      });
    }

    response.status(202).json({
      accepted: !saved.duplicate,
      duplicate: saved.duplicate,
      conversationId: saved.conversationId
    });
  } catch {
    response.status(502).json({
      error: "Evolution webhook could not be processed."
    });
  }
});

app.listen(port, () => {
  console.log(`OmniSupport worker listening on port ${port}.`);
});
