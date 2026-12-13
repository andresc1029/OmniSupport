import { timingSafeEqual } from "node:crypto";

import { performance } from "node:perf_hooks";

export type EvolutionInstanceConfig = {
  organizationId: string;
  instanceName: string;
  baseUrl: string;
  apiKey: string;
};

export type EvolutionMessage = {
  event: "messages.upsert";
  instanceName: string;
  organizationId: string;
  externalId: string;
  recipientId: string;
  externalMessageId: string;
  contactName: string;
  content: string;
  fromMe: boolean;
};

export type AiReplyPersistenceRequest = {
  content: string;
  deliveryKey?: string;
  destinationInstance?: string;
  destinationNumber?: string;
};

export function requiresEvolution(channel: string): boolean {
  return channel.trim().toLowerCase() === "whatsapp";
}

export function resolveEvolutionRecipient(remoteJid: string, remoteJidAlt?: string): string | null {
  const phoneNumber = normalizePhoneJid(remoteJid);
  if (phoneNumber) return phoneNumber;
  const alternatePhoneNumber = remoteJidAlt ? normalizePhoneJid(remoteJidAlt) : "";
  if (alternatePhoneNumber) return alternatePhoneNumber;
  return isLidJid(remoteJid) ? remoteJid : null;
}

export function normalizeEvolutionRecipient(recipientId: string): string | null {
  const phoneNumber = normalizeChatNumber(recipientId);
  if (phoneNumber) return phoneNumber;
  return isLidJid(recipientId) ? recipientId : null;
}

export function buildAiReplyPersistenceRequest(input: {
  reply: string;
  channel: string;
  externalId: string;
  recipientId?: string;
  instanceName?: string;
  deliveryKey?: string;
}): AiReplyPersistenceRequest {
  const request: AiReplyPersistenceRequest = { content: input.reply };
  if (input.deliveryKey) request.deliveryKey = input.deliveryKey;

  if (requiresEvolution(input.channel)) {
    request.destinationInstance = input.instanceName ?? "";
    const recipientId = input.recipientId
      ? normalizeEvolutionRecipient(input.recipientId)
      : null;
    const recipient = recipientId ?? resolveEvolutionRecipient(input.externalId);
    if (recipient) request.destinationNumber = recipient;
  }

  return request;
}

export function loadEvolutionInstances(env: NodeJS.ProcessEnv = process.env): EvolutionInstanceConfig[] {
  const raw = env.EVOLUTION_INSTANCES?.trim();
  if (raw) {
    const parsed = JSON.parse(raw) as unknown;
    if (!Array.isArray(parsed)) throw new Error("EVOLUTION_INSTANCES must be a JSON array.");
    const instances = parsed.map((item) => {
      if (!item || typeof item !== "object") throw new Error("Invalid Evolution instance configuration.");
      const value = item as Record<string, unknown>;
      const organizationId = requiredString(value.organizationId, "organizationId");
      const instanceName = requiredString(value.instanceName, "instanceName");
      const baseUrl = requiredString(value.baseUrl, "baseUrl").replace(/\/$/, "");
      const apiKey = requiredString(value.apiKey, "apiKey");
      if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(organizationId)) {
        throw new Error("Evolution instance organizationId must be a UUID.");
      }
      return { organizationId, instanceName, baseUrl, apiKey };
    });
    const names = instances.map((item) => item.instanceName);
    if (new Set(names).size !== names.length) throw new Error("Evolution instance names must be unique.");
    return instances;
  }

  const organizationId = env.EVOLUTION_ORGANIZATION_ID?.trim();
  const instanceName = env.EVOLUTION_INSTANCE_NAME?.trim();
  const baseUrl = env.EVOLUTION_BASE_URL?.trim();
  const apiKey = env.EVOLUTION_API_KEY?.trim();
  if (organizationId && instanceName && baseUrl && apiKey) {
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(organizationId)) {
      throw new Error("Evolution instance organizationId must be a UUID.");
    }
    return [{ organizationId, instanceName, baseUrl: baseUrl.replace(/\/$/, ""), apiKey }];
  }
  return [];
}

function requiredString(value: unknown, name: string): string {
  if (typeof value !== "string" || !value.trim()) throw new Error(`Evolution instance ${name} is required.`);
  return value.trim();
}

export function normalizeEvolutionWebhook(body: unknown): EvolutionMessage | null {
  if (!body || typeof body !== "object") return null;

  const payload = body as Record<string, unknown>;
  if (payload.event !== "messages.upsert") return null;

  const data = payload.data;
  if (!data || typeof data !== "object") return null;

  const message = data as Record<string, unknown>;
  const key = message.key;

  if (!key || typeof key !== "object") return null;

  const keyValue = key as Record<string, unknown>;

  if (keyValue.fromMe === true) return null;

  const remoteJid = typeof keyValue.remoteJid === "string"
    ? keyValue.remoteJid.trim()
    : "";

  const remoteJidAlt =
    typeof keyValue.remoteJidAlt === "string"
      ? keyValue.remoteJidAlt.trim()
      : "";

  if (
    !remoteJid ||
    remoteJid.endsWith("@g.us") ||
    remoteJid === "status@broadcast" ||
    (!normalizePhoneJid(remoteJid) && !isLidJid(remoteJid))
  ) return null;

  const recipientId = resolveEvolutionRecipient(remoteJid, remoteJidAlt);
  if (!recipientId) return null;

  const externalMessageId =
    typeof keyValue.id === "string" ? keyValue.id : "";

  if (!externalMessageId) return null;

  const messageType =
    typeof message.messageType === "string"
      ? message.messageType
      : "";

  const messageBody = message.message;
  let content = "";

  if (typeof messageBody === "object" && messageBody !== null) {
    const bodyValue = messageBody as Record<string, unknown>;

    if (typeof bodyValue.conversation === "string") {
      content = bodyValue.conversation;
    }

    if (
      !content &&
      typeof bodyValue.extendedTextMessage === "object" &&
      bodyValue.extendedTextMessage !== null
    ) {
      const extended =
        bodyValue.extendedTextMessage as Record<string, unknown>;

      if (typeof extended.text === "string") {
        content = extended.text;
      }
    }
  }

  content = content.replace(/\r\n/g, "\n").trim();

  if (!content) return null;

  if (
    messageType &&
    !["conversation", "extendedTextMessage", "text", "extendedText"]
      .includes(messageType)
  ) return null;

  const instanceName =
    typeof payload.instance === "string" ? payload.instance : "";

  if (!instanceName) return null;

  const pushName =
    typeof message.pushName === "string"
      ? message.pushName.trim()
      : "";

  const contactName = pushName || remoteJid.split("@")[0];

  return {
    event: "messages.upsert",
    instanceName,
    organizationId: "",
    externalId: remoteJid,
    recipientId,
    externalMessageId,
    contactName,
    content,
    fromMe: false
  };
}
export function isEvolutionWebhookAuthorized(supplied: string | undefined, expected: string): boolean {
  if (!expected || !supplied) return false;
  const suppliedBuffer = Buffer.from(supplied);
  const expectedBuffer = Buffer.from(expected);
  return suppliedBuffer.length === expectedBuffer.length
    && timingSafeEqual(suppliedBuffer, expectedBuffer);
}

export function normalizeChatNumber(externalId: string): string {
  if (!externalId || typeof externalId !== "string") return "";

  const value = externalId.trim();
  let local = value;

  if (value.includes("@")) {
    const parts = value.split("@");
    if (parts.length !== 2) return "";

    const [jid, domain] = parts;
    if (domain !== "s.whatsapp.net" && domain !== "c.us") return "";

    local = jid.split(":")[0];
  }

  if (!/^\+?[\d\s().-]+$/.test(local)) return "";

  const digits = local.replace(/\D/g, "");
  return /^\d{8,15}$/.test(digits) ? digits : "";
}

function normalizePhoneJid(value: string): string {
  return /@(s\.whatsapp\.net|c\.us)$/.test(value)
    ? normalizeChatNumber(value)
    : "";
}

function isLidJid(value: string): boolean {
  return /^\d+@lid$/.test(value);
}

export async function sendEvolutionText(
  config: EvolutionInstanceConfig,
  recipientId: string,
  text: string,
  outboxId?: string
): Promise<{ ok: true } | { ok: false; error: string }> {
  const recipient = normalizeEvolutionRecipient(recipientId);
  const startedAt = new Date().toISOString();
  const startedMonotonicAt = performance.now();
  if (!recipient) {
    if (outboxId) {
      console.info(JSON.stringify({
        event: "outbox.evolution_response",
        outboxId,
        startedAt,
        completedAt: new Date().toISOString(),
        durationMs: Math.round(performance.now() - startedMonotonicAt),
        httpStatus: null,
        ok: false
      }));
    }
    return { ok: false, error: "Evolution recipient identifier is invalid." };
  }

  if (outboxId) {
    console.info(JSON.stringify({
      event: "outbox.evolution_request_started",
      outboxId,
      startedAt
    }));
  }

  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 10_000);
  try {
    const response = await fetch(
      `${config.baseUrl}/message/sendText/${encodeURIComponent(config.instanceName)}`,
      {
        method: "POST",
        headers: {
          apikey: config.apiKey,
          "content-type": "application/json"
        },
        body: JSON.stringify({ number: recipient, text }),
        signal: controller.signal
      }
    );
    if (!response.ok) {
      const errorBody = await response.text();
      if (outboxId) {
        console.info(JSON.stringify({
          event: "outbox.evolution_response",
          outboxId,
          startedAt,
          completedAt: new Date().toISOString(),
          durationMs: Math.round(performance.now() - startedMonotonicAt),
          httpStatus: response.status,
          ok: false
        }));
      }
      return {
        ok: false,
        error: `Evolution returned HTTP ${response.status}: ${errorBody.slice(0, 1000)}`
      };
    }
    if (outboxId) {
      console.info(JSON.stringify({
        event: "outbox.evolution_response",
        outboxId,
        startedAt,
        completedAt: new Date().toISOString(),
        durationMs: Math.round(performance.now() - startedMonotonicAt),
        httpStatus: response.status,
        ok: true
      }));
    }
    return { ok: true };
  } catch {
    if (outboxId) {
      console.info(JSON.stringify({
        event: "outbox.evolution_response",
        outboxId,
        startedAt,
        completedAt: new Date().toISOString(),
        durationMs: Math.round(performance.now() - startedMonotonicAt),
        httpStatus: null,
        ok: false
      }));
    }
    return { ok: false, error: "Evolution connection failed or timed out." };
  } finally {
    clearTimeout(timeout);
  }
}

